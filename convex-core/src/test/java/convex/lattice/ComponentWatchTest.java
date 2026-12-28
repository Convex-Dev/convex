package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.Blob;
import convex.core.data.IRefFunction;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.RefSoft;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.MissingDataException;
import convex.core.store.NullStore;
import convex.core.util.LatestUpdateQueue;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.BoundaryCursor;
import convex.lattice.cursor.LazyCursor;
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

	@Test void manyEntryWatchesOnlyReadChangedKeys() {
		class CountingMap extends MapComponent<CVMLong,CVMLong> {
			int reads;
			CountingMap(AForkableCursor<AHashMap<CVMLong,CVMLong>> root) { super(root); }
			@Override protected AHashMap<CVMLong,CVMLong> requireMap(ACell value) {
				reads++;
				return super.requireMap(value);
			}
		}
		var root=new Root<AHashMap<CVMLong,CVMLong>>(Maps.empty());
		var map=new CountingMap(root);
		var watches=new ArrayList<Watch>();
		var changes=new ArrayList<Long>();
		for (long i=0;i<1024;i++) {
			var key=CVMLong.create(i);
			watches.add(new ValueComponent<>(map.entry(key)).watch((a,b) -> changes.add(key.longValue())));
		}
		assertEquals(0,map.reads);
		root.set(Maps.of(2000L,2L));
		assertEquals(0,map.reads);
		root.set(Maps.of(2000L,3L,888L,null));
		assertEquals(List.of(888L),changes);
		assertEquals(2,map.reads);
		for (int i=0;i<watches.size();i+=2) watches.get(i).close();
		root.set(Maps.of(1023L,1L));
		assertEquals(List.of(888L,1023L),changes);
		assertEquals(4,map.reads);
		watches.forEach(Watch::close);
		root.set(Maps.empty());
		assertEquals(4,map.reads);
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void sparseChangeReadsOnlyTheChangedBranch(boolean index) {
		AMap<Blob,CVMLong> map=index?Index.none():Maps.empty();
		for (int i=0;i<1024;i++) map=map.assoc(Blob.wrap(new byte[]{(byte)i,(byte)(i>>>8)}),CVMLong.ONE);
		int[] reads={0};
		IRefFunction count=ref -> new RefSoft<ACell>(
				NullStore.INSTANCE,ref.getValue(),ref.getHash(),ref.getFlags()) {
			@Override public ACell getValue() {
				reads[0]++;
				return super.getValue();
			}
		};
		var key=map.entryAt(1023).getKey();
		var root=new Root<ACell>(map.updateRefs(count));
		var next=map.assoc(key,CVMLong.TWO).updateRefs(count);
		var seen=new ArrayList<Blob>();
		reads[0]=0;
		map.forEach((k,v) -> root.path(k).watch((a,b) -> seen.add(k)));
		assertEquals(0,reads[0]);
		root.set(next);
		assertEquals(List.of(key),seen);
		assertEquals(2,reads[0],"one child ref from each snapshot, no second lookup");
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void freshEntryBindingsShareOneCheckedParentRead(boolean weak) {
		class Tables extends IndexComponent<Keyword,AHashMap<CVMLong,CVMLong>> {
			int reads;
			Tables(Root<Index<Keyword,AHashMap<CVMLong,CVMLong>>> root) { super(root); }
			@Override protected Index<Keyword,AHashMap<CVMLong,CVMLong>> requireMap(ACell value) {
				reads++;
				return super.requireMap(value);
			}
		}
		var root=new Root<Index<Keyword,AHashMap<CVMLong,CVMLong>>>();
		var tables=new Tables(root);
		var watches=new ArrayList<Watch>();
		var seen=new ArrayList<CVMLong>();
		for (long i=0;i<1024;i++) {
			var key=CVMLong.create(i);
			var child=tables.entry(A).path(key);
			watches.add(weak?child.watchWeak((a,b) -> seen.add(key)):child.watch((a,b) -> seen.add(key)));
		}
		watches.add(tables.entry(B).watch((a,b) -> seen.add(CVMLong.ZERO)));
		root.set(Index.of(A,Maps.of(1L,1L)));
		assertEquals(2,tables.reads);
		watches.getFirst().close();
		root.set(Index.of(A,Maps.of(1L,1L,2L,2L)));
		assertEquals(4,tables.reads);
		assertEquals(List.of(CVMLong.ONE,CVMLong.TWO),seen);
		root.set(Index.of(A,Maps.of(1L,1L,2L,2L,2000L,1L)));
		assertEquals(6,tables.reads,"unwatched sibling also needs only one shared read per snapshot");
		assertEquals(List.of(CVMLong.ONE,CVMLong.TWO),seen);
		watches.forEach(Watch::close);
		root.set(null);
		assertEquals(6,tables.reads);
	}

	@Test void nestedPathsShareTheirPrefixAcrossBindings() {
		var root=new Root<ACell>(Maps.of(A,Maps.of(A,1L,B,2L)));
		var seen=new ArrayList<String>();
		int[] reads={0};
		var projected=ProjectionCursor.create(root.<CVMLong>path(A,A),n -> {
			reads[0]++;
			return n;
		},(a,b) -> b);
		try (var first=projected.watch((a,b) -> seen.add("one"));
				var second=projected.watch((a,b) -> seen.add("two"));
				var other=root.readOnly().path(A).path(B).watch((a,b) -> seen.add("b"))) {
			root.set(Maps.of(A,Maps.of(A,1L,B,3L)));
			assertEquals(0,reads[0]);
			assertEquals(List.of("b"),seen);
			root.set(Maps.of(A,Maps.of(A,4L,B,3L)));
			assertEquals(2,reads[0]);
			assertEquals(List.of("b","one","two"),seen);
			root.set(null);
			assertEquals(3,reads[0]);
			assertEquals(6,seen.size());
		}
	}

	@Test void indexAliasesRemainIndependentWhenTheContainerChanges() {
		var alias=Strings.create("a");
		var root=new Root<ACell>(Index.none());
		var seen=new ArrayList<ACell>();
		try (var a=root.path(A).watch((x,y) -> seen.add(A));
				var s=root.path(alias).watch((x,y) -> seen.add(alias));
				var b=root.path(B).watch((x,y) -> seen.add(B))) {
			root.set(Index.of(A,CVMLong.ONE));
			assertEquals(2,seen.size());
			assertTrue(seen.containsAll(List.of(A,alias)));
			seen.clear();
			root.set(Index.of(alias,CVMLong.ONE));
			assertTrue(seen.isEmpty());
			root.set(Maps.of(A,1L,alias,1L));
			assertTrue(seen.isEmpty());
			root.set(Maps.of(A,1L,alias,2L));
			assertEquals(List.of(alias),seen);
			s.close();
			root.set(Index.of(alias,CVMLong.TWO));
			root.set(Index.of(alias,CVMLong.ONE));
			assertEquals(List.of(alias,A,A),seen);
		}
	}

	@Test void lazyDefaultsAndNilKeysSurviveContainerReplacement() {
		var root=new Root<ACell>(Maps.empty());
		var seen=new ArrayList<ACell>();
		try (var nil=LazyCursor.create(root,null,CVMLong.ONE).watch((a,b) -> seen.add(b.get()));
				var pos=root.path(CVMLong.ZERO).watch((a,b) -> seen.add(b.get()))) {
			root.set(Maps.of(null,1L));
			assertTrue(seen.isEmpty());
			root.set(Maps.of(null,2L));
			root.set(Maps.empty());
			root.set(Vectors.of(3L));
			assertEquals(List.of(CVMLong.TWO,CVMLong.ONE,CVMLong.create(3)),seen);
		}
	}

	@Test
	@ResourceLock("java.util.logging:convex.lattice.cursor.WatchTable")
	void missingSelectedBranchDoesNotReplayOrSuppressReadableChanges() throws ReflectiveOperationException {
		var a=Blob.fromHex("10");
		var b=Blob.fromHex("20");
		var c=Blob.fromHex("30");
		var next=Index.of(a,CVMLong.ONE).assoc(b,CVMLong.TWO).assoc(c,CVMLong.ONE);
		var hidden=next.getRef(1);
		var partial=next.updateRefs(r -> r==hidden?Ref.forHash(r.getHash(),NullStore.INSTANCE).markEmbedded(false):r);
		var root=new Root<ACell>(Index.none());
		var seen=new ArrayList<Blob>();
		try (var first=root.path(a).watch((x,y) -> seen.add(a));
				var missing=root.path(b).watch((x,y) -> seen.add(b));
				var last=root.path(c).watch((x,y) -> seen.add(c))) {
			var logs=LogCapture.capture("convex.lattice.cursor.WatchTable",() -> root.set(partial));
			assertEquals(1,logs.size());
			assertInstanceOf(MissingDataException.class,logs.getFirst().thrown());
			assertEquals(2,seen.size());
			assertTrue(seen.containsAll(List.of(a,c)));
		}
	}

	@Test void registrationChangesApplyToTheNextCommit() {
		var root=new Root<ACell>(Maps.empty());
		var seen=new ArrayList<String>();
		var watches=new ArrayList<Watch>();
		watches.add(root.path(A).watch((a,b) -> seen.add("old")));
		watches.add(root.path(B).watch((a,b) -> seen.add("other")));
		try (var parent=root.watch((a,b) -> {
			watches.getFirst().close();
			watches.add(root.path(A).watch((x,y) -> seen.add("new")));
		})) {
			root.set(Maps.of(A,1L));
			root.set(Maps.of(A,2L));
			assertEquals(List.of("old","new"),seen);
		} finally {
			watches.forEach(Watch::close);
		}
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

	@Test void asyncWatchAllowsAnotherCommitAndDeliveryWhileBlocked() throws Exception {
		var counter=new Counter(Root.create(CVMLong.ZERO));
		var first=new CompletableFuture<Thread>();
		var release=new CompletableFuture<Void>();
		var finished=new CompletableFuture<List<Long>>();
		var second=new CompletableFuture<Thread>();
		try {
			try (var watch=counter.getWatcher().watchAsync((before,after) -> {
				if (after.count()==1) {
					first.complete(Thread.currentThread());
					release.orTimeout(15,TimeUnit.SECONDS).join();
					finished.complete(List.of(before.count(),after.count()));
				} else if (before.count()==1 && after.count()==2) {
					second.complete(Thread.currentThread());
				}
			})) {
				CompletableFuture.runAsync(() -> counter.exclusive().execute(Counter::increment),
						Thread::startVirtualThread).get(5,TimeUnit.SECONDS);
				var blocked=first.get(5,TimeUnit.SECONDS);
				counter.increment();
				var other=second.get(5,TimeUnit.SECONDS);
				assertTrue(blocked.isVirtual());
				assertTrue(other.isVirtual());
				assertNotSame(blocked,other);
			}
			assertFalse(finished.isDone());
		} finally {
			release.complete(null);
		}
		assertEquals(List.of(0L,1L),finished.get(5,TimeUnit.SECONDS));
	}

	@Test void watchCanCoalesceRefreshesWithLatestUpdateQueue() {
		var counter=new Counter(Root.create(CVMLong.ZERO));
		var refresh=new LatestUpdateQueue<Boolean>();
		try (var watch=counter.watch((before,after) -> refresh.offer(Boolean.TRUE))) {
			assertNull(refresh.poll());
			counter.increment();
			counter.increment();
			assertEquals(Boolean.TRUE,refresh.poll());
			assertEquals(2,counter.count());
			assertNull(refresh.poll());
		}
		counter.increment();
		assertNull(refresh.poll());
	}

	@Test void asyncComponentWatchForwardsSnapshots() throws Exception {
		var counter=new Counter(Root.create(CVMLong.ZERO));
		var changes=new LatestUpdateQueue<ALatticeComponent<CVMLong>>();
		assertThrows(NullPointerException.class,() -> counter.watchAsync(null));
		try (var watch=counter.watchAsync((before,after) -> changes.offer(after))) {
			counter.increment();
			var snapshot=changes.poll(5,TimeUnit.SECONDS);
			assertNotNull(snapshot);
			assertEquals(CVMLong.ONE,snapshot.value());
			assertThrows(ReadOnlyCursorException.class,() -> snapshot.cursor().set(null));
		}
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
	@ResourceLock("java.util.logging:convex.lattice.cursor.WatchTable")
	void observerFailureWarnsAndDeliveryContinues() throws ReflectiveOperationException {
		var counter=new Counter(Root.create(CVMLong.ZERO));
		var failure=new IllegalStateException("Observer failed");
		var seen=new ArrayList<Long>();
		try (var failing=counter.watch((a,b) -> { throw failure; });
				var other=counter.getWatcher().watch((a,b) -> seen.add(b.count()))) {
			var logs=LogCapture.capture("convex.lattice.cursor.WatchTable",() -> {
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
