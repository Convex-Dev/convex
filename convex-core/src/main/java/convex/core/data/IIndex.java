package convex.core.data;

import java.util.function.Consumer;

/**
 * Read-only lookup by a complete key or a supported leading prefix.
 * A lookup returns zero or more matches. Key equivalence and result order are defined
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
	 * Tests whether this object supports an arity. Up to {@link #getArity()},
	 * this tells callers which key lengths they can use. A shorter key fixes
	 * the leading components, so zero selects all matches.
	 *
	 * <p>A function may also support higher arities (e.g. a default argument).
	 * These do not imply support for extra index keys.
	 *
	 * @param n Number of arguments
	 * @return True for the complete key by default
	 */
	default boolean hasArity(int n) {
		return n==getArity();
	}

	/**
	 * Looks up a complete key or a supported prefix. See {@link ISegmentedIndex}.
	 * @param keys Key components in index order
	 * @return Matching values, empty for a missing key
	 * @throws IllegalArgumentException if the key length is unsupported
	 */
	Iterable<V> getMatchesForKeys(ASequence<? extends K> keys);

	/**
	 * Array form of {@link #getMatchesForKeys(ASequence)}. The default
	 * copies the components into a vector so lazy results remain valid.
	 */
	default Iterable<V> getMatchesForKeys(K[] keys) {
		return getMatchesForKeys(Vectors.<K>create(keys));
	}

	/**
	 * Looks up a single key without constructing an array.
	 * Implementations supporting one component must override this method
	 * or implement {@link ISingleIndex}.
	 * @param key First key component
	 * @return Matching values, empty for a missing key
	 * @throws IllegalArgumentException if one component is unsupported
	 */
	default Iterable<V> getMatches(K key) {
		throw new IllegalArgumentException("Expected " + getArity() + " key components");
	}

	/** Visits the matches of {@link #getMatches(ACell)}. */
	default void forEachMatch(K key, Consumer<? super V> visitor) {
		getMatches(key).forEach(visitor);
	}

	/** Visits the matches of {@link #getMatchesForKeys(ASequence)}. */
	default void forEachMatchKeys(ASequence<? extends K> keys, Consumer<? super V> visitor) {
		getMatchesForKeys(keys).forEach(visitor);
	}

	/** Visits the matches of {@link #getMatchesForKeys(ACell[])}. */
	default void forEachMatchKeys(K[] keys, Consumer<? super V> visitor) {
		getMatchesForKeys(keys).forEach(visitor);
	}
}
