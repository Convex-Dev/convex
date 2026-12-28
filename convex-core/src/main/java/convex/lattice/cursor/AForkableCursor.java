package convex.lattice.cursor;

import java.util.Objects;
import java.util.function.BiConsumer;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AVector;
import convex.lattice.Watch;

/**
 * Cursors with forkable paths. A fork is an isolated working copy that reconciles with this cursor
 * through a merge function supplied to each reconciliation. Cursors carry no lattice, context or signing policy: the merge function
 * closes over whatever policy its owner chooses. A short atomic edit is a
 * {@link Transactions} draft. Use {@link #snapshot()} for a fixed read-only
 * version and {@link #readOnly()} for a live read-only view.
 *
 * @param <V> Value type
 */
public abstract class AForkableCursor<V extends ACell> extends ACursor<V> {

	/**
	 * Experimental. Observe committed changes at this location synchronously, without an
	 * initial read. Both snapshots come from the same successful installation.
	 * @throws UnsupportedOperationException if this cursor has no observable root
	 */
	public final Watch watch(BiConsumer<ImmutableCursor<V>,ImmutableCursor<V>> callback) {
		var delivery=delivery(callback);
		return onChange(new WatchRoute.Listener(delivery),delivery);
	}

	/** Experimental. Observe while the returned handle is reachable. Close for immediate removal. */
	public final Watch watchWeak(BiConsumer<ImmutableCursor<V>,ImmutableCursor<V>> callback) {
		var delivery=delivery(callback);
		return Watch.<Object>weak(listener -> onChange(new WatchRoute.Listener(listener),delivery),delivery);
	}

	private WatchRoute.Delivery delivery(BiConsumer<ImmutableCursor<V>,ImmutableCursor<V>> callback) {
		Objects.requireNonNull(callback);
		return new WatchRoute.Delivery((before,after) -> {
			if (!Objects.equals(before,after)) callback.accept(new ImmutableCursor<>(before),new ImmutableCursor<>(after));
		});
	}

	/**
	 * Creates a path cursor navigating into a nested location within this cursor.
	 *
	 * @param <T> Type of value at the path
	 * @param path Keys to navigate through nested data structures
	 * @return A path cursor positioned at the nested path (returns this if path is empty)
	 */
	@SuppressWarnings("unchecked")
	@Override
	public <T extends ACell> AForkableCursor<T> path(ACell... path) {
		if (path.length == 0) return (AForkableCursor<T>) this;
		return PathCursor.create(this, path);
	}

	/**
	 * Experimental. Projects disjoint paths into a map keyed by the complete
	 * path vectors. For example, {@code view.get(route)} reads one selected
	 * value. Absent paths are omitted and a stored nil is present.
	 *
	 * <p>Writes may replace existing selected values only. A transaction
	 * compares the projected map by value and installs its edits together
	 * through this cursor. A claim still covers this cursor's boundary.</p>
	 *
	 * @param routes Non-empty paths, with no duplicates or prefixes
	 * @return A live, forkable view over one or more paths
	 */
	public final AForkableCursor<AHashMap<AVector<ACell>,ACell>> paths(AVector<?>... routes) {
		var selection=new PathSelection(routes);
		return ProjectionCursor.create(this,selection::read,selection::write);
	}

	/**
	 * Returns a read-only view of this cursor. Reads pass through; every write through
	 * the view, its paths or views over it throws {@link ReadOnlyCursorException}, and
	 * so does syncing the view itself; paths and views over it sync by reading. A fork
	 * of the view is writable working storage whose sync is refused.
	 *
	 * @return Read-only view, or this cursor if it is one already
	 */
	public AForkableCursor<V> readOnly() {
		return new ReadOnlyCursor.Live<>(this);
	}

	/** Creates isolated working storage which publishes here when explicitly synced. */
	public ForkedCursor<V> fork() {
		return ForkedCursor.create(this);
	}

	/**
	 * Shares this cursor's edits and claims without the ability to publish its fork.
	 * Pass this view to a child editing the same location when only the parent
	 * should publish it. A fork of the view publishes into the shared working state.
	 * Ordinary cursors return themselves. Cursors that publish on reconciliation
	 * must override this method.
	 *
	 * @return A live view of the working storage
	 */
	public AForkableCursor<V> workingView() {
		return this;
	}

	/**
	 * Returns the current value, or nil for absence. Ordinary cursors, including paths and transformed
	 * views over forks, never publish enclosing storage or invoke the merge function.
	 * ForkedCursor overrides this to reconcile at its own destination, and a read-only
	 * view to refuse it.
	 *
	 * @param merge Reconciliation of base, working and destination values
	 * @return The current value, or nil for absence
	 */
	public V reconcile(ThreeWayMerge<V> merge) {
		return getOrDefault(null);
	}
}
