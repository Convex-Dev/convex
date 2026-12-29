package convex.core.data;

import java.util.function.Consumer;

/**
 * An index with one key component and any number of matches per key.
 * Array lookups delegate to the corresponding single-key operation.
 *
 * @param <K> Key type
 * @param <V> Type of matching values
 */
@FunctionalInterface
public interface ISingleIndex<K extends ACell,V extends ACell> extends IIndex<K,V> {

	@Override
	default int getArity() {
		return 1;
	}

	@Override
	Iterable<V> getMatches(K key);

	@Override
	default Iterable<V> getMatchesForKeys(K[] keys) {
		return getMatches(singleKey(keys));
	}

	@Override
	default void forEachMatchKeys(K[] keys, Consumer<? super V> visitor) {
		forEachMatch(singleKey(keys),visitor);
	}

	private static <K extends ACell> K singleKey(K[] keys) {
		if (keys.length!=1) throw new IllegalArgumentException("Expected one key component");
		return keys[0];
	}
}
