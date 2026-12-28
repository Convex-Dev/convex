package convex.lattice;

import convex.core.data.ACell;
import convex.lattice.cursor.AForkableCursor;

/**
 * Application lifecycle over a component's working state and managed children.
 *
 * <p>Applications define incoming merge and routing through their domain components.
 * No abstract lattice or parallel structure declaration is required. An application
 * binds the storage it is given: a live application shares {@code host.cursor()},
 * and one holding a private copy of the root is given a fork,
 * {@code super(host.cursor().fork())}. Children may share that state or own separate
 * publication boundaries.</p>
 *
 * <p>Sync prepares the application, syncs any children it manages in forks of their
 * own ({@link #syncChildren()}; none by default), then publishes its own working
 * boundary. Publication stops at the destination cursor. The host owns
 * storage and replication; host sync and physical durability remain separate.
 * Failures stop later stages without rolling back completed child publications.</p>
 *
 * @param <V> Value managed by the application
 */
public abstract class ALatticeApplication<V extends ACell> extends ALatticeComponent<V> {

	/**
	 * Binds the storage given: shared, for a live application, nested container or
	 * transaction view, or a fork, for a private copy such as {@code host.cursor().fork()}.
	 */
	protected ALatticeApplication(AForkableCursor<V> cursor) {
		super(cursor);
	}

	/**
	 * Prepares application state before children or the application publish.
	 * Failure prevents subsequent publication stages. This hook can be called
	 * concurrently and must use thread-safe component APIs. Individual component
	 * syncs do not invoke the containing application's lifecycle.
	 */
	protected void beforeSync() {
	}

	/** Prepares, then syncs as every component does: managed children, then this application's own boundary. */
	@Override
	public V sync() {
		beforeSync();
		return super.sync();
	}

	/** Accepts incoming state according to this application's domain policy, without publishing it. */
	@Override
	public abstract V merge(ACell incoming);
}
