package convex.lattice;

/** One observation registration, independent of other registrations of the same callback. */
@FunctionalInterface
public interface Watch extends AutoCloseable {

	/** Unregisters once. A dispatch already in progress may still call the observer. */
	@Override
	void close();
}
