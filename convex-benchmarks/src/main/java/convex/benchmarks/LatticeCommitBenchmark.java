package convex.benchmarks;

import static convex.lattice.cursor.Transactions.at;

import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AVector;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.ALatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ForkedCursor;
import convex.lattice.cursor.Root;
import convex.lattice.cursor.Transactions;

/** Uncontended in-memory commits. Each invocation changes the same resident data back and forth. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations=3,time=1)
@Measurement(iterations=5,time=1)
@Fork(2)
public class LatticeCommitBenchmark {
	private static final Keyword A=Keyword.intern("a"), B=Keyword.intern("b");
	private static final AVector<ACell> PATH_A=Vectors.of(A), PATH_B=Vectors.of(B);

	private static CVMLong flip(CVMLong value) {
		return value==CVMLong.ZERO ? CVMLong.ONE : CVMLong.ZERO;
	}

	private static void toggle(AForkableCursor<CVMLong> cursor) {
		cursor.set(flip(cursor.get()));
	}

	private static final class Counter extends ALatticeComponent<CVMLong>
			implements TransactionalComponent<CVMLong,Counter> {
		Counter(AForkableCursor<CVMLong> cursor) { super(cursor); }
		@Override public Counter rebind(AForkableCursor<CVMLong> cursor) { return new Counter(cursor); }
		void edit() { storage.updateAndGet(LatticeCommitBenchmark::flip); }
	}

	private final Counter counter=new Counter(Root.create(CVMLong.ZERO));

	@Benchmark public CVMLong component() {
		counter.execute(Counter::edit);
		return counter.value();
	}

	@Benchmark public CVMLong exclusive() {
		counter.exclusive().execute(Counter::edit);
		return counter.value();
	}

	private static AHashMap<ACell,ACell> initial() {
		AHashMap<ACell,ACell> map=Maps.of(A,CVMLong.ZERO,B,CVMLong.ZERO,Keyword.intern("c"),CVMLong.ONE);
		for (int i=0;i<32;i++) map=map.assoc(CVMLong.create(i),CVMLong.create(i));
		return map;
	}

	private final Root<AHashMap<ACell,ACell>> root=Root.create(initial());
	private final ForkedCursor<AHashMap<ACell,ACell>> fork=root.fork();

	@Benchmark public ACell blankCommit() {
		Transactions.execute(root,draft -> {});
		return root.get();
	}

	private static void editOne(AForkableCursor<?> draft) {
		draft.assoc(A,flip((CVMLong)draft.get(A)));
	}

	@Benchmark public ACell singleEdit() {
		Transactions.execute(root,LatticeCommitBenchmark::editOne);
		return root.get();
	}

	@Benchmark public ACell forkSync() {
		editOne(fork);
		return fork.reconcile((base,own,other) -> own);
	}

	private static void editBoth(AForkableCursor<?> draft,ACell first,ACell second) {
		CVMLong next=flip((CVMLong)draft.get(first));
		draft.assoc(first,next);
		draft.assoc(second,next);
	}

	@Benchmark public ACell twoWrites() {
		Transactions.execute(root,draft -> editBoth(draft,A,B));
		return root.get();
	}

	/** Only the benchmarks using a prepared selection need this view. */
	@State(Scope.Thread)
	public static class Selected {
		final Root<AHashMap<ACell,ACell>> root=Root.create(initial());
		final AForkableCursor<AHashMap<AVector<ACell>,ACell>> view=root.paths(PATH_A,PATH_B);
	}

	@Benchmark public ACell readView(Selected selected) {
		return selected.view.get();
	}

	@Benchmark public ACell reuseView(Selected selected) {
		Transactions.execute(selected.view,draft -> editBoth(draft,PATH_A,PATH_B));
		return selected.root.get();
	}

	@Benchmark public ACell buildView() {
		Transactions.execute(root.paths(PATH_A,PATH_B),draft -> editBoth(draft,PATH_A,PATH_B));
		return root.get();
	}

	@Benchmark public ACell independent() {
		Transactions.executeAll(root,at(PATH_A,LatticeCommitBenchmark::toggle),at(PATH_B,LatticeCommitBenchmark::toggle));
		return root.get();
	}
}
