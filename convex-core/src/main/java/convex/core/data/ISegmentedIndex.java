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
	default Iterable<V> getMatchesForKeys(K[] keys) {
		if (keys.length==0) return getAllMatches();
		IIndex<K,V> index=lastIndex(keys);
		return index==null ? Collections.emptyList() : index.getMatches(keys[keys.length-1]);
	}

	@Override
	default void forEachMatchKeys(K[] keys, Consumer<? super V> visitor) {
		if (keys.length==0) {
			getAllMatches().forEach(visitor);
			return;
		}
		IIndex<K,V> index=lastIndex(keys);
		if (index!=null) index.forEachMatch(keys[keys.length-1],visitor);
	}

	// Leave the last component for the scalar operation. No suffix arrays,
	// and the leaf's function arities never change the complete key length.
	private IIndex<K,V> lastIndex(K[] keys) {
		if (keys.length>getArity()) throw new IllegalArgumentException("Too many key components");
		IIndex<K,V> index=this;
		for (int i=0;i<keys.length-1;i++) {
			if (!(index instanceof ISegmentedIndex<K,V> segment)) {
				throw new IllegalStateException("Expected a segmented sub-index");
			}
			index=segment.getSubIndex(keys[i]);
			if (index==null) return null;
		}
		return index;
	}
}
