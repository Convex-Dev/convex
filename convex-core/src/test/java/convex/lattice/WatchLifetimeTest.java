package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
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
