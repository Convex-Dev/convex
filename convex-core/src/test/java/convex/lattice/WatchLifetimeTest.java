package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ImmutableCursor;
import convex.lattice.cursor.ProjectionCursor;
import convex.lattice.cursor.Root;

class WatchLifetimeTest {
	private static void awaitCollection(WeakReference<?>... references) throws InterruptedException {
		long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
		do {
			System.gc();
			boolean cleared=true;
			for (var reference:references) cleared &= reference.refersTo(null);
			if (cleared) return;
			Thread.sleep(50);
		} while (System.nanoTime()<deadline);
		for (var reference:references) assertTrue(reference.refersTo(null),"Still reachable: "+reference.get());
	}

	private record Closed(Watch handle,WeakReference<?> key,WeakReference<?> target) {}

	private static Closed closeOne(Root<ACell> root) {
		var key=Strings.create("discarded child");
		var target=new StringBuilder();
		var handle=root.path(key,CVMLong.ZERO).watch((a,b) -> target.append(b.get()));
		handle.close();
		handle.close();
		return new Closed(handle,new WeakReference<>(key),new WeakReference<>(target));
	}

	@Test void closedHandleAndLiveSiblingsReleaseTheRemovedPath() throws InterruptedException {
		var root=new Root<ACell>(Maps.empty());
		try (var a=root.path(Strings.create("a")).watch((x,y) -> {});
				var b=root.path(Strings.create("b")).watch((x,y) -> {})) {
			var closed=closeOne(root);
			awaitCollection(closed.key,closed.target);
			Reference.reachabilityFence(closed);
		}
	}

	private static final class Owner {
		private final Watch watch;
		private int calls;

		Owner(ValueComponent<ACell> source) {
			watch=source.watchWeak((a,b) -> calls++);
		}
	}

	private static WeakReference<?>[] abandonChild(Root<ACell> root) {
		var key=Strings.create("abandoned child");
		var owner=new Owner(new ValueComponent<>(root.path(key)));
		root.set(Maps.of(key,1L));
		assertEquals(1,owner.calls);
		root.set(Maps.empty());
		return new WeakReference<?>[] {
			new WeakReference<>(owner),new WeakReference<>(owner.watch),new WeakReference<>(key)
		};
	}

	@Test void abandonedOwnerReleasesHandleAndPathOnIdleRoot() throws InterruptedException {
		var root=new Root<ACell>(Maps.empty());
		try (var sibling=root.path(Strings.create("other")).watch((x,y) -> {})) {
			awaitCollection(abandonChild(root));
			Reference.reachabilityFence(root);
		}
	}

	@Test void keepingTheHandleKeepsAnInlineCallbackAlive() {
		var root=Root.create(CVMLong.ZERO);
		var calls=new AtomicInteger();
		Watcher<ValueComponent<CVMLong>> typed=Watcher.create(root,ValueComponent::new);
		try (var handle=typed.watchWeak((a,b) -> calls.incrementAndGet())) {
			System.gc();
			root.set(CVMLong.ONE);
			assertEquals(1,calls.get());
			handle.close();
			handle.close();
			root.set(CVMLong.TWO);
			assertEquals(1,calls.get());
		}
	}

	private static WeakReference<?> discardHandle(ValueComponent<CVMLong> component,AtomicInteger calls) {
		return new WeakReference<>(component.watch((a,b) -> calls.incrementAndGet()));
	}

	@Test void ordinaryWatchSurvivesCollectionOfItsHandle() throws InterruptedException {
		var root=Root.create(CVMLong.ZERO);
		var calls=new AtomicInteger();
		awaitCollection(discardHandle(new ValueComponent<>(root),calls));
		root.set(CVMLong.ONE);
		assertEquals(1,calls.get());
	}

	@Test void collectingOneHandleLeavesAnotherWatchOfTheSameCallbackActive() throws InterruptedException {
		var root=Root.create(CVMLong.ZERO);
		var source=new ValueComponent<>(root);
		var calls=new AtomicInteger();
		BiConsumer<ALatticeComponent<CVMLong>,ALatticeComponent<CVMLong>> callback=(a,b) -> calls.incrementAndGet();
		try (var live=source.watchWeak(callback)) {
			var other=source.watchWeak(callback);
			root.set(CVMLong.ONE);
			assertEquals(2,calls.get());
			var dropped=new WeakReference<>(other);
			other=null;
			awaitCollection(dropped);
			root.set(CVMLong.TWO);
			assertEquals(3,calls.get());
		}
	}

	private static final Keyword KEY=Keyword.intern("child");

	private static final class SelfWatching extends MapComponent<Keyword,CVMLong> {
		final Watch watch;

		SelfWatching(Root<AHashMap<Keyword,CVMLong>> root,int kind,AtomicInteger calls) {
			super(root);
			watch=switch (kind) {
				case 0 -> getWatcher().watchWeak((a,b) -> calls.incrementAndGet());
				case 1 -> watchWeak((a,b) -> calls.incrementAndGet());
				case 2 -> observe(entry(KEY),calls);
				default -> observe(ProjectionCursor.create(root.path(KEY),this::read,(a,b) -> b),calls);
			};
		}

		private CVMLong read(CVMLong n) { return n; }

		private Watch observe(AForkableCursor<CVMLong> cursor,AtomicInteger calls) {
			return new ValueComponent<>(cursor).watchWeak((a,b) -> calls.incrementAndGet());
		}

		@Override public Watcher<ValueComponent<AHashMap<Keyword,CVMLong>>> getWatcher() {
			return Watcher.create(storage,this::snapshotOf);
		}

		private ValueComponent<AHashMap<Keyword,CVMLong>> snapshotOf(AForkableCursor<AHashMap<Keyword,CVMLong>> cursor) {
			return new ValueComponent<>(cursor);
		}
	}

	private static WeakReference<?>[] abandonViews(Root<AHashMap<Keyword,CVMLong>> root,AtomicInteger calls) {
		var owners=new SelfWatching[4];
		var refs=new WeakReference<?>[owners.length];
		for (int i=0;i<owners.length;i++) {
			owners[i]=new SelfWatching(root,i,calls);
			refs[i]=new WeakReference<>(owners[i]);
		}
		root.set(Maps.of(KEY,1L));
		assertEquals(owners.length,calls.get());
		Reference.reachabilityFence(owners);
		return refs;
	}

	@Test void liveRootReleasesTypedBindingsEntriesAndProjections() throws InterruptedException {
		var root=new Root<AHashMap<Keyword,CVMLong>>(Maps.empty());
		var calls=new AtomicInteger();
		awaitCollection(abandonViews(root,calls));
		root.set(Maps.of(KEY,2L));
		assertEquals(4,calls.get());
	}

	private static WeakReference<?>[] abandonProjectedPath(Root<ACell> root) {
		var key=Strings.create("only held by the projected path");
		var projected=ProjectionCursor.create(root,n -> n,(a,b) -> b);
		var handle=projected.path(key).watchWeak((x,y) -> {});
		return new WeakReference<?>[] {
			new WeakReference<>(projected),new WeakReference<>(key),new WeakReference<>(handle)
		};
	}

	@Test void collectedProjectionStillRemovesItsPathFromAnIdleRoot() throws InterruptedException {
		var root=new Root<ACell>(Maps.empty());
		try (var sibling=root.watch((x,y) -> {})) {
			awaitCollection(abandonProjectedPath(root));
			Reference.reachabilityFence(root);
		}
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void mixedWatchesShareAReaderUntilTheLastClose(boolean weakFirst) {
		var root=Root.create(CVMLong.ZERO);
		var reads=new AtomicInteger();
		var calls=new AtomicInteger();
		var projected=ProjectionCursor.create(root,n -> {
			reads.incrementAndGet();
			return n;
		},(a,b) -> b);
		BiConsumer<ImmutableCursor<CVMLong>,ImmutableCursor<CVMLong>> callback=(x,y) -> calls.incrementAndGet();
		try (var first=weakFirst?projected.watchWeak(callback):projected.watch(callback);
				var second=weakFirst?projected.watch(callback):projected.watchWeak(callback)) {
			root.set(CVMLong.ONE);
			assertEquals(2,reads.get());
			assertEquals(2,calls.get());
			first.close();
			System.gc();
			root.set(CVMLong.TWO);
			assertEquals(4,reads.get());
			assertEquals(3,calls.get());
		}
		root.set(CVMLong.ZERO);
		assertEquals(4,reads.get());
	}

	@Test void collectingFirstWeakWatchLeavesSharedEntryLive() throws InterruptedException {
		var root=new Root<AHashMap<Keyword,AHashMap<ACell,ACell>>>(Maps.empty());
		var tables=new MapComponent<>(root);
		var calls=new AtomicInteger();
		var key=Strings.create("discarded sibling");
		var first=tables.entry(KEY).path(key).watchWeak((a,b) -> calls.incrementAndGet());
		try (var second=tables.entry(KEY).path(KEY).watchWeak((a,b) -> calls.incrementAndGet())) {
			var dropped=new WeakReference<>(first);
			var removedKey=new WeakReference<>(key);
			first=null;
			key=null;
			awaitCollection(dropped,removedKey);
			root.set(Maps.of(KEY,Maps.of(KEY,1L)));
			assertEquals(1,calls.get());
		}
	}

	@Test void weakSiblingsShareAProjectionAndCloseIndependently() {
		var root=new Root<AHashMap<Keyword,CVMLong>>(Maps.empty());
		var reads=new AtomicInteger();
		var calls=new AtomicInteger();
		var projected=ProjectionCursor.create(root,map -> {
			reads.incrementAndGet();
			return map;
		},(a,b) -> b);
		var other=Keyword.intern("other");
		try (var a=projected.path(KEY).watchWeak((x,y) -> calls.incrementAndGet());
				var b=projected.path(other).watchWeak((x,y) -> calls.incrementAndGet())) {
			root.set(Maps.of(KEY,1L,other,2L));
			assertEquals(2,reads.get());
			assertEquals(2,calls.get());
			a.close();
			root.set(Maps.empty());
			assertEquals(4,reads.get());
			assertEquals(3,calls.get());
		}
		root.set(Maps.of(KEY,2L));
		assertEquals(4,reads.get());
	}

	private static Watch watchTemporaryProjection(Root<CVMLong> root,AtomicInteger calls) {
		return ProjectionCursor.create(root,n -> n,(a,b) -> b).watchWeak((x,y) -> calls.incrementAndGet());
	}

	@Test void weakHandleKeepsTemporaryProjectionAliveAlongsideStrongWatch() {
		var root=Root.create(CVMLong.ZERO);
		var calls=new AtomicInteger();
		try (var strong=root.watch((a,b) -> calls.incrementAndGet());
				var weak=watchTemporaryProjection(root,calls)) {
			System.gc();
			root.set(CVMLong.ONE);
			assertEquals(2,calls.get());
			weak.close();
			root.set(CVMLong.TWO);
			assertEquals(3,calls.get());
		}
	}

	@Test void weakWatchStaysOnItsWorkingRoot() {
		var live=new ValueComponent<>(Root.create(CVMLong.ZERO));
		var calls=new AtomicInteger();
		try (var watch=live.watchWeak((a,b) -> calls.incrementAndGet())) {
			var fork=live.fork();
			fork.cursor().set(CVMLong.ONE);
			assertEquals(0,calls.get());
			fork.sync();
			assertEquals(1,calls.get());
		}
	}

	private static WeakReference<?> abandonSource() {
		class Source extends ValueComponent<CVMLong> {
			private final Watch watch;

			Source() {
				super(Root.create(CVMLong.ZERO));
				// A typed binding can capture its source, which in turn holds the handle.
				watch=Watcher.create(storage,this::rebind).watchWeak((a,b) -> {});
			}
		}
		return new WeakReference<>(new Source());
	}

	@Test void cleanupMustNotKeepAnAbandonedSourceAlive() throws InterruptedException {
		awaitCollection(abandonSource());
	}
}
