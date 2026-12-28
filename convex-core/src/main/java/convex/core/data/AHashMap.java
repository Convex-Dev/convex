package convex.core.data;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import convex.core.util.MergeFunction;
import convex.core.util.ThreeWayMerge;

public abstract class AHashMap<K extends ACell, V extends ACell> extends AMap<K, V> {

	protected AHashMap(long count) {
		super(count);
	}

	@Override
	public AHashMap<K, V> empty() {
		return Maps.empty();
	}

	@Override
	public abstract AHashMap<K, V> assoc(ACell key, ACell value);
	
	public abstract AHashMap<K, V> assocRef(Ref<K> keyRef, V value);

	public abstract AHashMap<K, V> assocEntry(MapEntry<K, V> e);

	@Override
	public <A> AHashMap<K, V> update(ACell key, BiFunction<? super V, ? super A, ? extends V> function, A arg) {
		return (AHashMap<K, V>) super.update(key,function,arg);
	}

	@Override
	public AHashMap<K, V> update(ACell key, UnaryOperator<V> function) {
		return (AHashMap<K, V>) super.update(key,function);
	}

	@Override
	public abstract AHashMap<K, V> dissoc(ACell key);
	
	/**
	 * Dissoc given a Hash for the key value.
	 * @param key Hash of key to remove
	 * @return Map with specified key removed.
	 */
	public abstract AHashMap<K, V> dissocHash(Hash key);

	/**
	 * Merge another map into this map. Replaces existing entries if they are
	 * different
	 * 
	 * The fallback inserts each incoming entry. MapLeaf and MapTree override this
	 * to merge their structures, preserving right-hand entries even when their values are null.
	 * 
	 * @param m HashMap to merge into this HashMap 
	 * @return Merged HashMap
	 */
	public AHashMap<K, V> merge(AHashMap<K, V> m) {
		AHashMap<K, V> result = this;
		long n = m.count();
		for (int i = 0; i < n; i++) {
			result = result.assocEntry(m.entryAt(i));
		}
		return result;
	}
	
	@Override
	public AHashMap<K, V> merge(AMap<K, V> m) {
		if (m instanceof AHashMap) return merge((AHashMap<K,V>)m);
		return (AHashMap<K, V>) super.merge(m);
	}


	@Override
	public void visitDifferences(AMap<K,V> after,AMap<?,?> selection,BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor) {
		if (!(after instanceof AHashMap<K,V> next) || (selection!=null && !(selection instanceof AHashMap))) {
			throw new IllegalArgumentException("Expected hash maps");
		}
		Objects.requireNonNull(visitor);
		if ((selection!=null && selection.isEmpty()) || sameRoot(next)) return;
		MapTree.visitChanges(this,next,(AHashMap<?,?>)selection,visitor,null);
	}

	@Override
	public AHashMap<K,V> mergeThreeWay(AMap<K,V> base,AMap<K,V> own,ThreeWayMerge<MapEntry<K,V>> merge) {
		if (!(base instanceof AHashMap<K,V> b) || !(own instanceof AHashMap<K,V> o)) {
			throw new IllegalArgumentException("Expected two hash maps");
		}
		Objects.requireNonNull(merge);
		if (Cells.equals(b,o)) return this;
		if (Cells.equals(b,this)) return o;
		return MapTree.mergeThree(b,o,this,merge,0);
	}

	@Override
	public AHashMap<K, V> mergeDifferences(AMap<K, V> b, MergeFunction<V> func) {
		if (b instanceof AHashMap) {
			return mergeDifferences((AHashMap<K, V>)b,func,0);
		} else {
			throw new UnsupportedOperationException("Cannot merge maps for different type");
		}
	}

	/**
	 * Merges as {@link #mergeDifferences(AMap, MergeFunction)} does, given a number of leading
	 * hex digits that every key hash of both maps is known to share.
	 *
	 * @param b Other map to merge with
	 * @param func Merge function, returning a new value for each key
	 * @param prefix Number of leading hex digits shared by every key hash of both maps
	 * @return A merged map, or this map if no changes occurred
	 */
	protected abstract AHashMap<K, V> mergeDifferences(AHashMap<K, V> b, MergeFunction<V> func, int prefix);

	/**
	 * Merge this map with another map, using the given function for each key that
	 * is present in either map. The function is applied to the corresponding values
	 * with the same key.
	 * 
	 * The function is passed null for missing values in either map, and must return
	 * type V.
	 * 
	 * If the function returns null, the entry is removed.
	 * 
	 * Returns the same map if no changes occurred.
	 * 
	 * PERF WARNING: This method's contract requires calling the function on all
	 * values in both sets, which will cause a full data structure traversal. If the
	 * function will only return one or other of the compared values consider using
	 * mergeDifferences instead.
	 * 
	 * @param b    Other map to merge with
	 * @param func Merge function, returning a new value for each key
	 * @return A merged map, or this map if no changes occurred
	 */
	public abstract AHashMap<K, V> mergeWith(AHashMap<K, V> b, MergeFunction<V> func);

	/**
	 * Merges as {@link #mergeWith(AHashMap, MergeFunction)} does, given a number of leading hex
	 * digits that every key hash of both maps is known to share.
	 *
	 * @param b Other map to merge with
	 * @param func Merge function, returning a new value for each key
	 * @param prefix Number of leading hex digits shared by every key hash of both maps
	 * @return A merged map, or this map if no changes occurred
	 */
	protected abstract AHashMap<K, V> mergeWith(AHashMap<K, V> b, MergeFunction<V> func, int prefix);

	@Override
	public AHashMap<K, V> filterValues(Predicate<V> pred) {
		return mergeWith(this, (a, b) -> pred.test(a) ? a : null);
	}

	/**
	 * Maps a function over all entries in this Map to produce updated entries.
	 * 
	 * May not change keys, but may return null to remove an entry.
	 * 
	 * @param func A function that maps old map entries to updated map entries.
	 * @return The updated Map, or this Map if no changes
	 */
	public abstract AHashMap<K, V> mapEntries(Function<MapEntry<K, V>, MapEntry<K, V>> func);
	
	@SuppressWarnings("unchecked")
	@Override
	public <R extends ACell> ADataStructure<R> map(Function<MapEntry<K, V>, R> mapper) {
		return (ADataStructure<R>) mapEntries((Function<MapEntry<K, V>, MapEntry<K, V>>)mapper);
	}


	/**
	 * Returns true if this map contains all the same keys as another map
	 * @param map Map to compare with
	 * @return True if this map contains all the keys of the other
	 */
	public abstract boolean containsAllKeys(AHashMap<K, V> map);

	@SuppressWarnings("unchecked")
	public final boolean containsKey(ACell key) {
		if (count==0) return false;
		return getEntry((K)key)!=null;
	}
	
	/**
	 * Writes this HashMap to a byte array. Will include values by default.
	 * @param bs Byte array to encode into
	 * @param pos Start position to encode at
	 * @return Updated position
	 */
	public abstract int encode(byte[] bs, int pos);
	
	/**
	 * Gets the Hash for the first entry. Useful for prefix comparisons etc.
	 * @return
	 */
	protected abstract Hash getFirstHash();
	
	@Override
	public AHashMap<K,V> slice(long start) {
		return slice(start,count);
	}

	@Override
	public abstract AHashMap<K,V> slice(long start, long end);

	// TODO: better conversion to Sets
	// public abstract AHashSet<MapEntry<K,V>> buildEntrySet();
	// public abstract AHashSet<K> buildKeySet();

}
