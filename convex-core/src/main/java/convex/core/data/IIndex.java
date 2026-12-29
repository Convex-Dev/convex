package convex.core.data;

import java.util.function.Consumer;

/**
 * Read-only lookup by a fixed number of key components. An exact lookup
 * returns zero or more matches. Key equivalence and result order are defined
 * by the implementation. A stored nil is one match (Java null).
 *
 * <p>Results may be lazy. Implementations must neither modify nor retain a
 * caller's key array, so callers can reuse it as soon as the call returns.
 * Visitors run synchronously over the same matches and propagate exceptions.
 *
 * @param <K> Type of each key component
 * @param <V> Type of matching values
 */
public interface IIndex<K extends ACell,V extends ACell> {

	/** Number of components in a complete key. */
	int getArity();

	/**
	 * Looks up a complete key. Use {@link ISingleIndex} for arity one.
	 * @param keys Key components in index order
	 * @return Matching values, empty for a missing key
	 * @throws IllegalArgumentException if the length differs from the arity
	 */
	Iterable<V> getMatchesForKeys(K[] keys);

	/**
	 * Looks up a single key without constructing an array.
	 * The default rejects incomplete keys. Implementations with arity one
	 * must override this method or implement {@link ISingleIndex}.
	 * @param key Sole key component
	 * @return Matching values, empty for a missing key
	 * @throws IllegalArgumentException if the arity is not one
	 */
	default Iterable<V> getMatches(K key) {
		throw new IllegalArgumentException("Expected " + getArity() + " key components");
	}

	/** Visits the matches of {@link #getMatches(ACell)}. */
	default void forEachMatch(K key, Consumer<? super V> visitor) {
		getMatches(key).forEach(visitor);
	}

	/** Visits the matches of {@link #getMatchesForKeys(ACell[])}. */
	default void forEachMatchKeys(K[] keys, Consumer<? super V> visitor) {
		getMatchesForKeys(keys).forEach(visitor);
	}
}
