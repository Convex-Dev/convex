package convex.lattice;

/**
 * One observation registration, independent of other registrations of the same
 * callback. Keep a strong reference to a {@link Watcher#watchWeak} handle for
 * the desired lifetime. Ordinary {@link Watcher#watch} registrations last until
 * closed or the source itself becomes unreachable.
 */
@FunctionalInterface
public interface Watch extends AutoCloseable {

	/** Unregisters once. A dispatch already in progress may still call the observer. */
	@Override
	void close();
}
