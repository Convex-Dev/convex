package convex.core.data;

import java.util.Collections;
import java.util.function.Consumer;

/**
 * A composite index supporting every leading prefix, including the empty
 * prefix. Each component selects a sub-index until one component remains.
 * The last index can be any single-key index, including a CVM data function.
 * Prefix matches preserve multiplicity across the selected keys.
 *
 * @param <K> Type of each key component
 * @param <V> Type of matching values
 */
public interface ISegmentedIndex<K extends ACell,V extends ACell> extends IIndex<K,V> {

	@Override
	default boolean hasArity(int n) {
		return n>=0 && n<=getArity();
	}

	/**
	 * Fixes the first component of a key of arity two or more.
	 * @param key First component
	 * @return An index of arity one less, itself segmented if more than one
	 *         component remains, or null if the segment is absent
	 */
	IIndex<K,V> getSubIndex(K key);

	/** All matches across all segments. */
	Iterable<V> getAllMatches();

	/** All matches in the segment selected by the first component. */
	@Override
	Iterable<V> getMatches(K key);

	@Override
	default Iterable<V> getMatchesForKeys(ASequence<? extends K> keys) {
		long n=keys.count();
		if (n==0) return getAllMatches();
		IIndex<K,V> index=lastIndex(n,keys,null);
		return index==null ? Collections.emptyList() : index.getMatches(keys.get(n-1));
	}

	@Override
	default void forEachMatchKeys(ASequence<? extends K> keys, Consumer<? super V> visitor) {
		long n=keys.count();
		if (n==0) {
			getAllMatches().forEach(visitor);
			return;
		}
		IIndex<K,V> index=lastIndex(n,keys,null);
		if (index!=null) index.forEachMatch(keys.get(n-1),visitor);
	}

	@Override
	default Iterable<V> getMatchesForKeys(K[] keys) {
		if (keys.length==0) return getAllMatches();
		IIndex<K,V> index=lastIndex(keys.length,null,keys);
		return index==null ? Collections.emptyList() : index.getMatches(keys[keys.length-1]);
	}

	@Override
	default void forEachMatchKeys(K[] keys, Consumer<? super V> visitor) {
		if (keys.length==0) {
			getAllMatches().forEach(visitor);
			return;
		}
		IIndex<K,V> index=lastIndex(keys.length,null,keys);
		if (index!=null) index.forEachMatch(keys[keys.length-1],visitor);
	}

	// Read directly from the supplied sequence or array. Leave the last
	// component for the scalar operation, irrespective of any function defaults.
	private IIndex<K,V> lastIndex(long n, ASequence<? extends K> sequence, K[] array) {
		if (n>getArity()) throw new IllegalArgumentException("Too many key components");
		IIndex<K,V> index=this;
		for (int i=0;i<n-1;i++) {
			if (!(index instanceof ISegmentedIndex<K,V> segment)) {
				throw new IllegalStateException("Expected a segmented sub-index");
			}
			index=segment.getSubIndex(array==null ? sequence.get(i) : array[i]);
			if (index==null) return null;
		}
		return index;
	}
}
