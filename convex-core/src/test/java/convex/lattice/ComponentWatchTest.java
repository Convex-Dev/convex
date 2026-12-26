package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.prim.CVMLong;
import convex.core.util.ConsumerDispatcher;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.BoundaryCursor;
import convex.lattice.cursor.ProjectionCursor;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;
import convex.test.LogCapture;

class ComponentWatchTest {
	private static final Keyword A=Keyword.intern("a");
	private static final Keyword B=Keyword.intern("b");

	@Test void sharedEntryAcrossBindingsAndAncestorReplacements() {
		var root=new Root<AHashMap<Keyword,CVMLong>>(Maps.empty());
		var map=new MapComponent<>(root);
		var entry=new ValueComponent<>(map.<CVMLong>entry(A));
		var before=new ArrayList<ALatticeComponent<CVMLong>>();
		var after=new ArrayList<ALatticeComponent<CVMLong>>();
		try (var watch=entry.watch((old,next) -> { before.add(old); after.add(next); })) {
			assertTrue(before.isEmpty());
			map.put(A,null);
			new MapComponent<>(root).<CVMLong>entry(A).set(CVMLong.ONE);
			map.put(B,CVMLong.ONE);
			root.set(Maps.of(B,2L,A,1L));
			root.set(Maps.empty());
		}
		map.put(A,CVMLong.ONE);
		assertEquals(3,before.size());
		assertFalse(before.get(0).exists());
		assertTrue(after.get(0).exists());
		assertNull(after.get(0).value());
		assertTrue(before.get(1).exists());
		assertNull(before.get(1).value());
		assertEquals(CVMLong.ONE,after.get(1).value());
		assertEquals(CVMLong.ONE,before.get(2).value());
		assertFalse(after.get(2).exists());
		assertThrows(ReadOnlyCursorException.class,() -> after.get(1).cursor().set(null));
	}

	@Test void projectionOfLiveReadOnlyBoundary() {
		var root=Root.create(CVMLong.ZERO);
		var view=ProjectionCursor.create(BoundaryCursor.over(root).readOnly(),
				n -> CVMLong.create(n.longValue()/10),(old,next) -> next);
		var seen=new ArrayList<CVMLong>();
		try (var watch=new ValueComponent<>(view).watch((old,next) -> seen.add(next.value()))) {
			root.set(CVMLong.ONE);
			root.set(CVMLong.create(20));
			root.set(CVMLong.create(21));
		}
		assertEquals(List.of(CVMLong.create(2)),seen);
	}

	@Test void forkPublicationAndAdoptionHaveSeparateTransitions() {
		var live=new UnionSet<CVMLong>(Root.create(Sets.empty()));
		var draft=live.fork();
		var published=new ArrayList<ASet<CVMLong>>();
		var working=new ArrayList<ASet<CVMLong>>();
		try (var destination=live.watch((old,next) -> published.add(next.value()));
				var local=draft.watch((old,next) -> working.add(next.value()))) {
			draft.add(CVMLong.ONE);
			assertTrue(published.isEmpty());
			live.merge(Sets.of(2));
			live.merge(Sets.of(2));
			assertEquals(List.of(Sets.of(1)),working);
			draft.sync();
			draft.sync();
		}
		assertEquals(List.of(Sets.of(2),Sets.of(1,2)),published);
		assertEquals(List.of(Sets.of(1),Sets.of(1,2)),working);
	}

	private static class Counter extends ALatticeComponent<CVMLong>
			implements TransactionalComponent<CVMLong,Counter> {
		Counter(AForkableCursor<CVMLong> cursor) { super(cursor); }
		@Override public Counter rebind(AForkableCursor<CVMLong> cursor) { return new Counter(cursor); }
		@Override public Watcher<Counter> getWatcher() { return Watcher.create(storage,this::rebind); }
		long count() { return value().longValue(); }
		void increment() { cursor().update(n -> CVMLong.create(n.longValue()+1)); }
	}

	@Test void componentCanDecorateWatchAndKeepTypedWatcher() {
		var counter=new Counter(Root.create(CVMLong.ZERO)) {
			int registrations;
			@Override public Watch watch(
					BiConsumer<? super ALatticeComponent<CVMLong>,? super ALatticeComponent<CVMLong>> callback) {
				registrations++;
				return super.watch(callback);
			}
		};
		ALatticeComponent<CVMLong> component=counter;
		var snapshots=new ArrayList<ALatticeComponent<CVMLong>>();
		var counts=new ArrayList<Long>();
		try (var direct=component.watch((old,next) -> snapshots.add(next));
				var typed=counter.getWatcher().watch((old,next) -> counts.add(next.count()))) {
			counter.increment();
		}
		assertEquals(1,counter.registrations);
		assertEquals(1,assertInstanceOf(Counter.class,snapshots.getFirst()).count());
		assertEquals(List.of(1L),counts);
	}

	@Test void typedSnapshotsOnlyOnSuccessfulCommit() {
		var counter=new Counter(Root.create(CVMLong.ZERO));
		var changes=new ArrayList<String>();
		try (var watch=counter.getWatcher().watch((old,next) -> changes.add(old.count()+"->"+next.count()))) {
			counter.execute(draft -> { draft.increment(); draft.increment(); });
			assertThrows(IllegalStateException.class,() -> counter.execute(draft -> {
				draft.increment();
				throw new IllegalStateException();
			}));
			counter.exclusive().execute(Counter::increment);
		}
		assertEquals(List.of("0->2","2->3"),changes);
	}

	@Test void independentRegistrations() {
		var root=Root.create(CVMLong.ZERO);
		var component=new ValueComponent<>(root);
		var calls=new ArrayList<Thread>();
		BiConsumer<ALatticeComponent<CVMLong>,ALatticeComponent<CVMLong>> callback=(a,b) -> calls.add(Thread.currentThread());
		try (var second=component.watch(callback)) {
			var first=component.watch(callback);
			assertFalse(root.compareAndSet(CVMLong.ONE,CVMLong.ZERO));
			assertTrue(root.compareAndSet(CVMLong.ZERO,CVMLong.ONE));
			root.set(new CVMLong(1));
			first.close();
			first.close();
			root.set(CVMLong.ZERO);
		}
		root.set(CVMLong.ONE);
		assertEquals(List.of(Thread.currentThread(),Thread.currentThread(),Thread.currentThread()),calls);
	}

	@Test
	@ResourceLock("java.util.logging:convex.core.util.ConsumerDispatcher")
	void observerFailureWarnsAndDeliveryContinues() throws ReflectiveOperationException {
		var counter=new Counter(Root.create(CVMLong.ZERO));
		var failure=new IllegalStateException("Observer failed");
		var seen=new ArrayList<Long>();
		try (var failing=counter.watch((a,b) -> { throw failure; });
				var other=counter.getWatcher().watch((a,b) -> seen.add(b.count()))) {
			var logs=LogCapture.capture(ConsumerDispatcher.class.getName(),() -> {
				counter.increment();
				counter.increment();
			});
			assertEquals(2,logs.size());
			for (var entry:logs) {
				assertEquals("WARNING",entry.level());
				assertSame(failure,entry.thrown());
			}
		}
		assertEquals(List.of(1L,2L),seen);
		assertEquals(2,counter.count());
	}

	@Test void retryReportsOnlyTheWinningPairs() {
		var root=new Root<CVMLong>(CVMLong.ZERO) {
			boolean contested=true;
			@Override protected boolean install(CVMLong held,CVMLong next) {
				if (contested) {
					contested=false;
					set(CVMLong.create(10));
				}
				return super.install(held,next);
			}
		};
		var counter=new Counter(root);
		var changes=new ArrayList<String>();
		try (var watch=counter.getWatcher().watch((old,next) -> changes.add(old.count()+"->"+next.count()))) {
			counter.increment();
		}
		assertEquals(List.of("0->10","10->11"),changes);
	}

	@Test void concurrentWritersReportEachInstalledPair() throws Exception {
		var counter=new Counter(Root.create(CVMLong.ZERO));
		var starts=new ConcurrentLinkedQueue<Long>();
		try (var watch=counter.getWatcher().watch((old,next) -> starts.add(next.count()==old.count()+1?old.count():-1L));
				var pool=Executors.newVirtualThreadPerTaskExecutor()) {
			for (int i=0;i<100;i++) pool.submit(counter::increment);
			pool.shutdown();
			assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS));
		}
		assertEquals(100,counter.count());
		assertEquals(LongStream.range(0,100).boxed().toList(),starts.stream().sorted().toList());
	}
}
