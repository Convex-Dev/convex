package convex.lattice;

import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * One observation registration, independent of other registrations of the same
 * callback. Keep a strong reference to a {@link Watcher#watchWeak} handle for
 * the desired lifetime. Ordinary {@link Watcher#watch} registrations last until
 * closed or the source itself becomes unreachable.
 */
@FunctionalInterface
public interface Watch extends AutoCloseable {

	/**
	 * Adapt a registration function to the lifetime of the returned handle.
	 * The source must keep the supplied listener while subscribed, avoid other
	 * strong links to its owner and support close on the cleaner thread.
	 */
	static <T> Watch weak(Function<BiConsumer<T,T>,Watch> register,BiConsumer<? super T,? super T> callback) {
		return new WeakWatch<>(register,callback);
	}

	/** Unregisters once. A dispatch already in progress may still call the observer. */
	@Override
	void close();
}
