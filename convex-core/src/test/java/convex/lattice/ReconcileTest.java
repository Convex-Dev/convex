package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;
import convex.lattice.cursor.ThreeWayMerge;
import convex.lattice.cursor.Transactions;
import convex.lattice.generic.LWWLattice;
import convex.lattice.generic.SetLattice;

/**
 * Reconciling a working value with its destination, by a merge given the base.
 */
class ReconcileTest {

	private static final Keyword A=Keyword.intern("a");
	private static final Keyword B=Keyword.intern("b");
	private static final Keyword X=Keyword.intern("x");
	private static final Keyword Y=Keyword.intern("y");
	private static final ACell ONE=CVMLong.ONE;
	private static final ACell OURS=CVMLong.create(1000);
	private static final ACell THEIRS=CVMLong.create(2000);

	@Test void latticeTakesOneSidedChangesEvenWithEqualCopiesOfTheBase() {
		ThreeWayMerge<ASet<CVMLong>> union=SetLattice.create();
		ASet<CVMLong> base=Sets.of(1,2);
		ASet<CVMLong> copy=Sets.of(1,2);
		ASet<CVMLong> smaller=Sets.of(1);
		assertNotSame(base,copy);
		// A binary union would restore the removed element on either side.
		assertSame(smaller,union.merge(base,copy,smaller));
		assertSame(smaller,union.merge(base,smaller,copy));
		assertNull(union.merge(base,copy,null));
		assertNull(union.merge(base,null,copy));
		assertEquals(base,union.merge(null,smaller,Sets.of(2)));
	}

	@Test void aForkCanUseALatticeDirectlyWithWorkingFirstOnTies() {
		var rule=LWWLattice.<ACell>create(value -> 100);
		var root=Root.create(ONE);
		var fork=root.fork();
		fork.set(OURS);
		root.set(THEIRS);
		assertSame(OURS,fork.reconcile(rule));
		assertSame(OURS,root.get());
		assertSame(OURS,fork.get());
	}

	@Test void aTransactionCanUseALatticeDirectlyToCombineConcurrentChanges() {
		var union=SetLattice.<CVMLong>create();
		var root=Root.create(union.zero());
		Transactions.execute(root,draft -> {
			draft.set(Sets.of(1));
			root.set(Sets.of(2));
		},union);
		assertEquals(Sets.of(1,2),root.get());
	}

	@Test void aForkRetriesTheOriginalEditAgainstTheLatestDestination() {
		AHashMap<Keyword,ACell> original=Maps.of(A,ONE);
		var edit=original.assoc(B,OURS);
		var first=original.assoc(X,THEIRS);
		var latest=original.assoc(Y,THEIRS);
		var root=new Root<>(original) {
			@Override protected boolean install(AHashMap<Keyword,ACell> held,AHashMap<Keyword,ACell> next) {
				if (held==first) set(latest);
				return super.install(held,next);
			}
		};
		var fork=root.fork();
		fork.set(edit);
		root.set(first);
		var destinations=new ArrayList<AHashMap<Keyword,ACell>>();
		var published=fork.reconcile((base,own,other) -> {
			assertSame(original,base);
			assertSame(edit,own);
			destinations.add(other);
			return other.assoc(B,own.get(B));
		});
		assertEquals(List.of(first,latest),destinations);
		assertEquals(Maps.of(A,ONE,B,OURS,Y,THEIRS),published);
		assertSame(published,root.get());
		assertSame(published,fork.get());
	}

	@ParameterizedTest
	@ValueSource(booleans={false,true})
	void aLosingTransactionProposalCannotRestoreAWithdrawnEdit(boolean exclusive) {
		ASet<CVMLong> original=Sets.empty();
		ASet<CVMLong> edit=Sets.of(1);
		ASet<CVMLong> temporary=Sets.of(2);
		var root=new Root<>(original) {
			int attempts;
			@Override protected boolean install(ASet<CVMLong> held,ASet<CVMLong> next) {
				// The first CAS loses to an addition. The union then loses to its removal.
				switch (++attempts) {
					case 1 -> set(temporary);
					case 2 -> set(original);
				}
				return super.install(held,next);
			}
		};
		var runs=new AtomicInteger();
		Function<AForkableCursor<ASet<CVMLong>>,Integer> action=draft -> {
			draft.set(edit);
			return runs.incrementAndGet();
		};
		ThreeWayMerge<ASet<CVMLong>> union=(base,own,other) -> own.includeAll(other);
		int output=exclusive ? Transactions.transactExclusively(root,action,union)
				: Transactions.transact(root,action,union);
		assertEquals(3,root.attempts);
		assertEquals(1,output);
		assertEquals(1,runs.get());
		assertSame(edit,root.get());
	}

	@Test void aComponentReceivesTheActualSnapshotsWhenTheDestinationWasReplaced() {
		var root=Root.create(OURS);
		var fork=root.fork();
		fork.set(THEIRS);
		ACell replacement=CVMLong.create(1000);
		assertNotSame(OURS,replacement);
		root.updateAndGet(v -> replacement);
		var component=new ALatticeComponent<ACell>(fork) {
			int calls;
			@Override protected ACell reconcile(ACell base,ACell own,ACell other) {
				calls++;
				assertSame(OURS,base);
				assertSame(THEIRS,own);
				assertSame(replacement,other);
				return super.reconcile(base,own,other);
			}
		};
		assertSame(THEIRS,component.sync());
		assertEquals(1,component.calls);
	}

	@Test void aTransactionSuppliesTheDraftAsProducedToItsReconciliationFunction() {
		var root=Root.create(OURS);
		ACell copy=CVMLong.create(1000);
		assertNotSame(OURS,copy);
		var inputs=new ArrayList<ACell>();
		Transactions.executeExclusively(root,draft -> {
			draft.updateAndGet(v -> copy);
			root.set(THEIRS);
		},(base,own,other) -> {
			inputs.add(own);
			return other;
		});
		assertEquals(1,inputs.size());
		assertSame(copy,inputs.getFirst());
		assertSame(THEIRS,root.get());
	}

	@Test void aRegionKeepsTheEntireChosenEntryWhenKeysShareAnIndexSlot() {
		var alias=Strings.create("a");
		assertTrue(Index.keyMatch(A,alias));
		for (ACell key:List.of(A,alias)) {
			Index<Keyword,ACell> base=Index.<Keyword,ACell>none().assoc(key,ONE);
			var root=Root.create(base);
			var fork=root.fork();
			fork.set(base.assoc(A,OURS));
			var stored=base.assoc(key==A?alias:A,THEIRS);
			root.set(stored);
			// No child serves this slot. Keep the destination entry exactly.
			assertSame(stored,new Regions(fork).sync());
		}
	}

	@Test void changingOnlyAnIndexKeySurvivesAnUnrelatedConcurrentEdit() {
		Index<Keyword,ACell> base=Index.of(A,ONE);
		var root=Root.create(base);
		var fork=root.fork();
		var own=base.assoc(Strings.create("a"),ONE);
		assertNotEquals(own,base);
		fork.set(own);
		root.set(base.assoc(B,THEIRS));
		assertEquals(own.assoc(B,THEIRS),new Regions(fork).sync());
	}

	@Test void aComponentCanRemoveTheWholeMapAfterAnEqualReplacement() {
		Index<Keyword,ACell> base=Index.of(A,ONE);
		var root=Root.create(base);
		var fork=root.fork();
		var component=new Regions(fork);
		fork.set(null);
		root.updateAndGet(v -> Index.of(A,ONE));
		assertNotSame(base,root.get());
		assertNull(component.sync());
		assertNull(root.get());
	}

	@Test void aReadOnlyViewRefusesToReconcile() {
		var root=new Root<AHashMap<Keyword,ACell>>(Maps.empty());
		assertThrows(ReadOnlyCursorException.class,() -> root.readOnly().reconcile((base,own,other) -> own));
	}

	@Test void aComponentWithOnlyATwoValueMergeStillUsesIt() {
		AHashMap<Keyword,ACell> original=Maps.of(A,ONE);
		var root=new Root<AHashMap<Keyword,ACell>>(original);
		var fork=root.fork();
		var component=new ALatticeComponent<AHashMap<Keyword,ACell>>(fork) {
			@Override protected AHashMap<Keyword,ACell> reconcile(AHashMap<Keyword,ACell> own,AHashMap<Keyword,ACell> other) {
				return own.assoc(X,OURS);
			}
		};
		fork.set(original.assoc(B,OURS));
		root.set(original.assoc(Y,THEIRS));
		assertEquals(Maps.of(A,ONE,B,OURS,X,OURS),component.sync(),"The two-value rule decides, not a walk of changes");
	}

	@Test void aComponentThatDefinesNoMergeStillRefuses() {
		AHashMap<Keyword,ACell> original=Maps.of(A,ONE);
		var root=new Root<AHashMap<Keyword,ACell>>(original);
		var fork=root.fork();
		var component=new ALatticeComponent<AHashMap<Keyword,ACell>>(fork) {};
		fork.set(original.assoc(B,OURS));
		root.set(original.assoc(Y,THEIRS));
		assertThrows(MergeConflictException.class,component::sync);
	}
}
