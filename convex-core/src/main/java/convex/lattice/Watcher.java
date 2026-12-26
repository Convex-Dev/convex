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
	 * Calls the observer with read-only snapshots before and after each change,
	 * including creation and removal. There is no initial call. A stored nil is
	 * present, and an equal replacement is silent.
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
	 * Watches a cursor through a component's snapshot binding, typically
	 * {@code Watcher.create(storage, this::rebind)}. The binding must use only
	 * the supplied fixed cursor for state and support absent locations.
	 */
	static <V extends ACell,T extends ALatticeComponent<V>> Watcher<T> create(
			AForkableCursor<V> storage,Function<AForkableCursor<V>,T> bind) {
		Objects.requireNonNull(storage);
		Objects.requireNonNull(bind);
		return callback -> {
			Objects.requireNonNull(callback);
			return storage.watch((before,after) -> callback.accept(bind.apply(before),bind.apply(after)));
		};
	}
}
