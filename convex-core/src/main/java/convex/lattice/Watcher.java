package convex.lattice;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.lattice.cursor.AForkableCursor;

/**
 * Observes committed changes at one working binding. A fork has its own watches.
 *
 * @param <T> Component type of the before and after snapshots
 */
@FunctionalInterface
public interface Watcher<T extends ALatticeComponent<?>> {

	/**
	 * Experimental. Calls the observer with read-only snapshots before and after each change,
	 * including creation and removal. There is no initial call. A stored nil is
	 * present, and an equal replacement is silent. The default watcher keeps
	 * the callback registered until close, even if the handle is discarded.
	 *
	 * <p>Delivery runs on the committing thread after installation, possibly
	 * under a claim. Concurrent writers may call the observer concurrently or
	 * out of order. Keep callbacks short and avoid writing back or waiting on
	 * writers. The default dispatcher logs callback exceptions at WARNING
	 * and continues delivery. The commit stands and the watch stays active.</p>
	 *
	 * @param callback Receives the previous and installed snapshots
	 * @return An independent registration to close when done
	 */
	Watch watch(BiConsumer<? super T,? super T> callback);

	/**
	 * Experimental. Watches while the returned handle remains reachable. Keep it in a field
	 * or use try-with-resources. The handle keeps the callback alive, even if
	 * it is a temporary lambda. Losing the handle allows eventual cleanup even
	 * on an idle source. Close it for immediate removal.
	 *
	 * <p>The default adapter delegates to {@link #watch}. Custom registrations
	 * must keep the supplied listener while active and allow close from the
	 * cleaner thread. Override this method if the source would independently
	 * retain the owner or cleanup must run on a particular thread.</p>
	 */
	default Watch watchWeak(BiConsumer<? super T,? super T> callback) {
		return Watch.<T>weak(this::watch,callback);
	}

	/**
	 * Watches a cursor through a component's snapshot binding, typically
	 * {@code Watcher.create(storage, this::rebind)}. The binding must use only
	 * the supplied fixed cursor for state and support absent locations.
	 */
	static <V extends ACell,T extends ALatticeComponent<V>> Watcher<T> create(
			AForkableCursor<V> storage,Function<AForkableCursor<V>,T> bind) {
		Objects.requireNonNull(storage);
		Objects.requireNonNull(bind);
		return new Watcher<>() {
			@Override public Watch watch(BiConsumer<? super T,? super T> callback) {
				Objects.requireNonNull(callback);
				return storage.watch((before,after) -> callback.accept(bind.apply(before),bind.apply(after)));
			}

			@Override public Watch watchWeak(BiConsumer<? super T,? super T> callback) {
				Objects.requireNonNull(callback);
				return storage.watchWeak((before,after) -> callback.accept(bind.apply(before),bind.apply(after)));
			}
		};
	}
}
