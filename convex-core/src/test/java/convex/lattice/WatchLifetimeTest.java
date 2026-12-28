package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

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
	// Each factory returns before collection, leaving only the live side of
	// its fixture in the assertion closure. All twelve cases share one GC.
	@TestFactory List<DynamicTest> lifetimes() {
		var checks=List.of(
			closedPath(),abandonedChild(),inlineCallback(),ordinaryWatch(),sharedCallback(),
			abandonedViews(),projectedPath(),mixedWatches(false),mixedWatches(true),
			sharedEntry(),temporaryProjection(),abandonedSource());
		System.gc();
		return checks;
	}

	private static void assertCollected(WeakReference<?>... references) {
		for (var reference:references) {
			assertTrue(reference.refersTo(null),() -> "Still reachable: "+reference.get());
		}
	}

	// A path key is strongly reachable until the Cleaner unregisters the
	// collected watch. Observe removal itself instead of requesting another
	// collection for the key. Nothing else writes to this idle root.
	private record IdleRoot(Root<?> root,Object before) {
		private static Object observers(Root<?> root) {
			try {
				var field=Root.class.getDeclaredField("observers");
				field.setAccessible(true);
				return field.get(root);
			} catch (ReflectiveOperationException e) {
				throw new AssertionError(e);
			}
		}

		IdleRoot(Root<?> root) { this(root,observers(root)); }

		void awaitRemoval() {
			long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
			while (observers(root)==before) {
				if (System.nanoTime()-deadline>=0) fail("Cleaner did not unregister the abandoned path");
				LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
			}
		}

		void assertEmpty() {
			assertNull(observers(root),"Path still registered after the last sibling closed");
		}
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

	private static DynamicTest closedPath() {
		var root=new Root<ACell>(Maps.empty());
		var a=root.path(Strings.create("a")).watch((x,y) -> {});
		var b=root.path(Strings.create("b")).watch((x,y) -> {});
		var closed=closeOne(root);
		return DynamicTest.dynamicTest("closed handle and live siblings release the removed path",() -> {
			try (a;b) {
				assertCollected(closed.key,closed.target);
				Reference.reachabilityFence(closed);
			}
		});
	}

	private static final class Owner {
		private final Watch watch;
		private int calls;

		Owner(ValueComponent<ACell> source) {
			watch=source.watchWeak((a,b) -> calls++);
		}
	}

	private static DynamicTest abandonedChild() {
		var root=new Root<ACell>(Maps.empty());
		var sibling=root.path(Strings.create("other")).watch((x,y) -> {});
		var key=Strings.create("abandoned child");
		var owner=new Owner(new ValueComponent<>(root.path(key)));
		root.set(Maps.of(key,1L));
		assertEquals(1,owner.calls);
		root.set(Maps.empty());
		var check=idlePath("abandoned owner releases handle and path on idle root",root,sibling,
			new WeakReference<>(owner),new WeakReference<>(owner.watch));
		Reference.reachabilityFence(owner);
		return check;
	}

	private static DynamicTest idlePath(String name,Root<?> root,Watch sibling,WeakReference<?>... refs) {
		var idle=new IdleRoot(root);
		return DynamicTest.dynamicTest(name,() -> {
			try (sibling) {
				assertCollected(refs);
				idle.awaitRemoval();
			}
			idle.assertEmpty();
		});
	}

	private static DynamicTest inlineCallback() {
		var root=Root.create(CVMLong.ZERO);
		var calls=new AtomicInteger();
		Watcher<ValueComponent<CVMLong>> typed=Watcher.create(root,ValueComponent::new);
		var handle=typed.watchWeak((a,b) -> calls.incrementAndGet());
		return DynamicTest.dynamicTest("keeping the handle keeps an inline callback alive",() -> {
			try (handle) {
				root.set(CVMLong.ONE);
				assertEquals(1,calls.get());
				handle.close();
				handle.close();
				root.set(CVMLong.TWO);
				assertEquals(1,calls.get());
			}
		});
	}

	private static WeakReference<?> discardHandle(ValueComponent<CVMLong> component,AtomicInteger calls) {
		return new WeakReference<>(component.watch((a,b) -> calls.incrementAndGet()));
	}

	private static DynamicTest ordinaryWatch() {
		var root=Root.create(CVMLong.ZERO);
		var calls=new AtomicInteger();
		var discarded=discardHandle(new ValueComponent<>(root),calls);
		return DynamicTest.dynamicTest("ordinary watch survives collection of its handle",() -> {
			assertCollected(discarded);
			root.set(CVMLong.ONE);
			assertEquals(1,calls.get());
		});
	}

	private static DynamicTest sharedCallback() {
		var root=Root.create(CVMLong.ZERO);
		var source=new ValueComponent<>(root);
		var calls=new AtomicInteger();
		BiConsumer<ALatticeComponent<CVMLong>,ALatticeComponent<CVMLong>> callback=(a,b) -> calls.incrementAndGet();
		var live=source.watchWeak(callback);
		var other=source.watchWeak(callback);
		root.set(CVMLong.ONE);
		assertEquals(2,calls.get());
		var dropped=new WeakReference<>(other);
		Reference.reachabilityFence(other);
		return DynamicTest.dynamicTest("a second watch of the same callback stays active",() -> {
			try (live) {
				assertCollected(dropped);
				root.set(CVMLong.TWO);
				assertEquals(3,calls.get());
			}
		});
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

	private static DynamicTest abandonedViews() {
		var root=new Root<AHashMap<Keyword,CVMLong>>(Maps.empty());
		var calls=new AtomicInteger();
		var refs=abandonViews(root,calls);
		return DynamicTest.dynamicTest("live root releases typed bindings, entries and projections",() -> {
			assertCollected(refs);
			root.set(Maps.of(KEY,2L));
			assertEquals(4,calls.get());
		});
	}

	private static DynamicTest projectedPath() {
		var root=new Root<ACell>(Maps.empty());
		var sibling=root.watch((x,y) -> {});
		var key=Strings.create("only held by the projected path");
		var projected=ProjectionCursor.create(root,n -> n,(a,b) -> b);
		var handle=projected.path(key).watchWeak((x,y) -> {});
		var check=idlePath("collected projection removes its path from an idle root",root,sibling,
			new WeakReference<>(projected),new WeakReference<>(handle));
		Reference.reachabilityFence(handle);
		return check;
	}

	private static DynamicTest mixedWatches(boolean weakFirst) {
		var root=Root.create(CVMLong.ZERO);
		var reads=new AtomicInteger();
		var calls=new AtomicInteger();
		var projected=ProjectionCursor.create(root,n -> {
			reads.incrementAndGet();
			return n;
		},(a,b) -> b);
		BiConsumer<ImmutableCursor<CVMLong>,ImmutableCursor<CVMLong>> callback=(x,y) -> calls.incrementAndGet();
		var first=weakFirst?projected.watchWeak(callback):projected.watch(callback);
		var second=weakFirst?projected.watch(callback):projected.watchWeak(callback);
		root.set(CVMLong.ONE);
		assertEquals(2,reads.get());
		assertEquals(2,calls.get());
		first.close();
		return DynamicTest.dynamicTest("mixed watches share a reader, weak first = "+weakFirst,() -> {
			try (second) {
				root.set(CVMLong.TWO);
				assertEquals(4,reads.get());
				assertEquals(3,calls.get());
			}
			root.set(CVMLong.ZERO);
			assertEquals(4,reads.get());
		});
	}

	private static DynamicTest sharedEntry() {
		var root=new Root<AHashMap<Keyword,AHashMap<ACell,ACell>>>(Maps.empty());
		var tables=new MapComponent<>(root);
		var calls=new AtomicInteger();
		var key=Strings.create("discarded sibling");
		var first=tables.entry(KEY).path(key).watchWeak((a,b) -> calls.incrementAndGet());
		var second=tables.entry(KEY).path(KEY).watchWeak((a,b) -> calls.incrementAndGet());
		var idle=new IdleRoot(root);
		var dropped=new WeakReference<>(first);
		Reference.reachabilityFence(first);
		return DynamicTest.dynamicTest("collecting first weak watch leaves shared entry live",() -> {
			try (second) {
				assertCollected(dropped);
				idle.awaitRemoval();
				root.set(Maps.of(KEY,Maps.of(KEY,1L)));
				assertEquals(1,calls.get());
			}
			idle.assertEmpty();
		});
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

	private static DynamicTest temporaryProjection() {
		var root=Root.create(CVMLong.ZERO);
		var calls=new AtomicInteger();
		var strong=root.watch((a,b) -> calls.incrementAndGet());
		var weak=watchTemporaryProjection(root,calls);
		return DynamicTest.dynamicTest("weak handle keeps temporary projection alive alongside strong watch",() -> {
			try (strong;weak) {
				root.set(CVMLong.ONE);
				assertEquals(2,calls.get());
				weak.close();
				root.set(CVMLong.TWO);
				assertEquals(3,calls.get());
			}
		});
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

	private static DynamicTest abandonedSource() {
		var source=abandonSource();
		return DynamicTest.dynamicTest("cleanup must not keep an abandoned source alive",() -> assertCollected(source));
	}
}
