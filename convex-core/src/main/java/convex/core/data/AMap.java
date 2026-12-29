package convex.core.data;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import convex.core.data.type.AType;
import convex.core.data.type.Types;
import convex.core.data.util.BlobBuilder;
import convex.core.exceptions.TODOException;
import convex.core.lang.RT;
import convex.core.util.ErrorMessages;
import convex.core.util.MergeFunction;
import convex.core.util.ThreeWayMerge;
import convex.core.util.Utils;

/**
 * Abstract base class for maps.
 * 
 * Maps are Smart Data Structures that represent an immutable mapping of keys to
 * values. The can also be seen as a data structure where the elements are map entries
 * (equivalent to length 2 vectors)
 * 
 * Ordering of map entries (as seen through iterators etc.) depends on map type.
 * 
 * @param <K> Type of keys
 * @param <V> Type of values
 */
public abstract class AMap<K extends ACell, V extends ACell> extends ADataStructure<MapEntry<K, V>>
		implements Map<K, V>, IAssociative<K,V> {

	protected AMap(long count) {
		super(count);
	}
	
	@Override
	public AType getType() {
		return Types.MAP;
	}

	/**
	 * Associates the given key with the specified value.
	 * 
	 * @param key Map key to associate
	 * @param value Map value
	 * @return An updated map with the new association, or null if the association fails
	 */
	public abstract AMap<K,V> assoc(ACell key, ACell value);

	/**
	 * Updates the value for a key, equivalent in value to
	 * {@code assoc(key, function.apply(get(key), arg))}. The function receives null
	 * for an absent key, and a null result is stored as a nil value: unlike
	 * {@link #mergeDifferences}, it does not remove the key. If the function returns
	 * the current value instance of a present key, this map is returned unchanged.
	 * The function must be pure: it may be applied again.
	 *
	 * Passing the varying input as {@code arg} lets a caller reuse one function
	 * instance rather than build a closure per call.
	 *
	 * @param <A> Type of the function argument
	 * @param key Key to update
	 * @param function Function of the current value and the argument
	 * @param arg Argument passed to the function
	 * @return Updated map, or null if the association fails
	 */
	public <A> AMap<K, V> update(ACell key, BiFunction<? super V, ? super A, ? extends V> function, A arg) {
		MapEntry<K, V> e=getEntry(key);
		V value=(e==null)?null:e.getValue();
		V newValue=function.apply(value,arg);
		if ((e!=null)&&(newValue==value)) return this;
		return assoc(key,newValue);
	}

	/**
	 * Updates the value for a key with a function of the current value, as
	 * {@link #update(ACell, BiFunction, Object)}. Builds no closure.
	 *
	 * @param key Key to update
	 * @param function Function of the current value
	 * @return Updated map, or null if the association fails
	 */
	public AMap<K, V> update(ACell key, UnaryOperator<V> function) {
		return update(key,(v,f) -> f.apply(v),function);
	}


	/**
	 * Dissociates a key from this map, returning an updated map if the key was
	 * removed, or the same unchanged map if the key is not present.
	 * 
	 * @param key Key to remove.
	 * @return Updated map
	 */
	public abstract AMap<K, V> dissoc(ACell key);

	public final boolean containsKeyRef(Ref<ACell> ref) {
		return getKeyRefEntry(ref) != null;
	}
	
	/**
	 * Checks if this map contains and entry for the given key
	 * 
	 * @param key Key to check
	 */
	@SuppressWarnings("unchecked")
	public boolean containsKey(ACell key) {
		return getEntry((K)key)!=null;
	}

	@Override
	public final boolean containsKey(Object key) {
		return containsKey(RT.cvm(key));
	}
	
	@Override
	public final boolean containsValue(Object value) {
		if (value instanceof ACell cell) return containsValue(cell);
		return false;
	}

	/**
	 * Checks if this map contains the given value. WARNING: probably O(n)
	 * @param value Value to check
	 * @return true if map contains value, false otherwise
	 */
	public abstract boolean containsValue(ACell value);

	/**
	 * Get an entry given a Ref to the key value. This is more efficient than
	 * directly looking up using the key for some map types, and should be preferred
	 * if the caller already has a Ref available.
	 * 
	 * @param ref Ref to Map key
	 * @return MapEntry for the given key ref
	 */
	public abstract MapEntry<K, V> getKeyRefEntry(Ref<ACell> ref);

	/**
	 * Accumulate all entries from this map in the given collection
	 * 
	 * @param h HashSet in which to accumulate entries
	 */
	protected abstract void accumulateEntries(Collection<Entry<K, V>> h);

	/**
	 * Accumulate all keys from this map in the given mutable Set.
	 * 
	 * @param h HashSet in which to accumulate keys
	 */
	protected abstract void accumulateKeySet(Set<K> h);

	/**
	 * Accumulate all values from this map in the given mutable list.
	 * 
	 * @param al ArrayList in which to accumulate values
	 */
	protected abstract void accumulateValues(java.util.List<V> al);

	@Override
	public final V put(K key, V value) {
		throw new UnsupportedOperationException(ErrorMessages.immutable(this));
	}

	@Override
	public final V remove(Object key) {
		throw new UnsupportedOperationException(ErrorMessages.immutable(this));
	}

	@Override
	public final void putAll(Map<? extends K, ? extends V> m) {
		throw new UnsupportedOperationException(ErrorMessages.immutable(this));
	}

	@Override
	public final void clear() {
		throw new UnsupportedOperationException(ErrorMessages.immutable(this));
	}

	@Override
	public abstract void forEach(BiConsumer<? super K, ? super V> action);

	@Override
	public boolean print(BlobBuilder sb, long limit) {
		sb.append('{');
		long n=count();
		for (long i=0; i<n; i++) {
			MapEntry<K,V> e=entryAt(i);
			K k=e.getKey();
			if (!RT.print(sb,k,limit)) return false;
			sb.append(' ');
			V v=e.getValue();
			if (!RT.print(sb,v,limit)) return false;
			if (i<(n-1)) sb.append(',');
		}
		sb.append('}');
		return sb.check(limit);
	}

	/**
	 * Associate the given map entry into the map. May return null if the map entry is not valid for this map type.
	 * 
	 * @param e A map entry
	 * @return The updated map
	 */
	public abstract AMap<K, V> assocEntry(MapEntry<K, V> e);

	/**
	 * Gets the entry in this map at a specified index, according to the
	 * map-specific order. Caller responsible for bounds check!
	 * 
	 * @param i Index of entry
	 * @return MapEntry at the specified index.
	 */
	public abstract MapEntry<K, V> entryAt(long i);
	
	@Override
	public Ref<MapEntry<K, V>> getElementRef(long index) {
		checkIndex(index);
		return entryAt(index).getRef();
	}
	
	/**
	 * Gets the map entry at the specified position in this Map
	 * 
	 * @param i Index of entry to get
	 * @return map entry
	 */
	@Override
	public final MapEntry<K, V> get(long i) {
		checkIndex(i);
		return entryAt(i);
	}

	/**
	 * Gets the MapEntry for the given key
	 * 
	 * @param k Key to lookup in Map
	 * @return The map entry, or null if the key is not found
	 */
	public abstract MapEntry<K, V> getEntry(ACell k);

	// One entry lookup distinguishes a missing key from a stored nil.
	@Override
	public Iterable<V> getMatches(K key) {
		MapEntry<K,V> entry=getEntry(key);
		return (entry==null) ? Collections.emptyList() : Collections.singletonList(entry.getValue());
	}

	@Override
	public void forEachMatch(K key, Consumer<? super V> visitor) {
		MapEntry<K,V> entry=getEntry(key);
		if (entry!=null) visitor.accept(entry.getValue());
	}
	
	/**
	 * Gets the Value in this map for the given key
	 * 
	 * @param key Key to lookup in the map. Regular Java values will be converted to equivalent CVM type if necessary
	 * @return The Value in the map for this key, or null if the key is not found
	 */
	@Override
	public final V get(Object key) {
		if ((key==null)||(key instanceof ACell)) return (V) get((ACell)key);
		// Note we don't want to do RT.cvm(...) here, because it breaks Map contract
		return null;
	}
	
	public abstract V get(ACell key); 

	/**
	 * Gets the value at a specified key, or returns the fallback value if not found
	 * 
	 * @param key Key to lookup in Map
	 * @param notFound Fallback value to return if key is not present
	 * @return Value for the specified key, or the notFound value.
	 */
	@SuppressWarnings("unchecked")
	public V get(ACell key, ACell notFound) {
		MapEntry<K, V> me = getEntry((K) key);
		if (me == null) {
			return (V) notFound;
		} else {
			return me.getValue();
		}
	}
	
	/**
	 * Finds the position of an entry in a map as indexed by key
	 * @param key BlobLike index value
	 * @return position of next element greater than or equal to key (0..count)
	 */
	public abstract long seek(ABlobLike<?> key);

	/**
	 * Reduce over all values in this map
	 * 
	 * @param <R>     Type of reduction return value
	 * @param func    A function taking the reduction value and a map value
	 * @param initial Initial reduction value
	 * @return The final reduction value
	 */
	public abstract <R> R reduceValues(BiFunction<? super R, ? super V, ? extends R> func, R initial);

	
	/**
	 * Filters all values in this map with the given predicate.
	 * 
	 * @param pred A predicate specifying which elements to retain.
	 * @return The updated map containing those entries where the predicate returned
	 *         true.
	 */
	public AMap<K, V> filterValues(Predicate<V> pred) {
		throw new TODOException();
	}

	/**
	 * Reduce over all map entries in this map
	 * 
	 * @param <R>     Type of reduction return value
	 * @param func    A function taking the reduction value and a map entry
	 * @param initial Initial reduction value
	 * @return The final reduction value
	 */
	public abstract <R> R reduceEntries(BiFunction<? super R, MapEntry<K, V>, ? extends R> func, R initial);

	@SuppressWarnings("unchecked")
	@Override
	public Set<K> keySet() {
		ASet<K> ks=reduceEntries((s,me)->s.conj(me.getKey()), (ASet<K>)(Sets.empty()));
		return ks;
	}
	
	@Override
	public Set<Entry<K, V>> entrySet() {
		int len = size();
		HashSet<Map.Entry<K, V>> h = new HashSet<Map.Entry<K, V>>(len);
		accumulateEntries(h);
		return h;
	}
	
	/**
	 * Gets the map entry with the specified hash
	 * 
	 * @param hash Hash of key to lookup
	 * @return The specified MapEntry, or null if not found.
	 */
	protected abstract MapEntry<K, V> getEntryByHash(Hash hash);

	/**
	 * Adds a new map entry to this map. The argument must be a valid map entry or
	 * length 2 vector.
	 * 
	 * @param x An object that can be cast to a MapEntry
	 * @return Updated map with the specified entry added, or null if the argument
	 *         is not a valid map entry
	 */
	public AMap<K,V> conj(ACell x) {
		MapEntry<K, V> me = RT.ensureMapEntry(x);
		if (me == null) return null;
		return assocEntry(me);
	}

	/**
	 * Gets a vector of all map entries.
	 * 
	 * @return Vector map entries, in map-defined order.
	 */
	public AVector<MapEntry<K, V>> entryVector() {
		return reduceEntries((acc, e) -> acc.conj(e), Vectors.empty());
	}
	
	/**
	 * Merge another map into this map. Replaces existing entries if they are
	 * different.
	 * 
	 * O(n) in size of map to merge. Preserves the type of the current map.
	 * 
	 * @param m A map to merge into this map
	 * @return The updated map, or null if convesrion fails
	 */
	public AMap<K, V> merge(AMap<K, V> m) {
		AMap<K, V> result = this;
		long n = m.count();
		for (int i = 0; i < n; i++) {
			result = result.assocEntry(m.entryAt(i));
			if (result==null) return null;
		}
		return result;
	}

	@Override
	public AMap<K,V> slice(long start) {
		return slice(start,count);
	}
	
	@Override
	public abstract AMap<K,V> empty();

	@Override
	public AMap<K,V> slice(long start, long end) {
		AMap<K,V> r=empty();
 		for (long i=start; i<end; i++) {
			r=(AMap<K, V>) r.conj(get(i));
			if (r==null) return null;
		}
 		return r;
	}

	/**
	 * Gets a vector of keys for this Map. 
	 * O(n) in general, but may admit faster implementations
	 * 
	 * @return Vector of Keys
	 */
	public AVector<K> getKeys() {
		int n=Utils.checkedInt(count);
		ACell[] keys=new ACell[n];
		copyKeys(keys,0);
		return Vectors.wrap(keys);
	}

	/**
	 * Copies keys in entry order without loading values. The caller supplies space
	 * for every key, with the total count already checked to fit a Java array.
	 * Tree implementations override this to visit each node once.
	 * @return First unused array position
	 */
	protected int copyKeys(ACell[] keys, int offset) {
		for (int i=0;i<count;i++) keys[offset++]=entryAt(i).getKey();
		return offset;
	}
	
	/**
	 * Gets the values from this map, in map-determined order
	 */
	@Override
	public AVector<V> values() {
		int len = size();
		ArrayList<V> al = new ArrayList<V>(len);
		accumulateValues(al);
		return Vectors.create(al);
	}

	/**
	 * Visits every changed slot from this map to after. See
	 * {@link #visitDifferences(AMap, AMap, BiConsumer)} for the entry semantics.
	 * @param after Later snapshot of the same map kind
	 * @param visitor Receives each pair of previous and new entries
	 */
	public final void visitDifferences(AMap<K,V> after,BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor) {
		visitDifferences(after,null,visitor);
	}

	/**
	 * Visits each changed slot whose key occurs in selection, once. Compares
	 * whole stored entries as in {@link #mergeThreeWay}. An Index key replaced
	 * by an alias is one change even if the value is unchanged. A null entry
	 * means absence, while a present entry may hold nil.
	 *
	 * <p>Visits immediate entries only, in unspecified order. The selection
	 * guides descent so branches known to be unchanged or outside the selection
	 * can be skipped. Disambiguating a compressed branch may require reading
	 * a descendant to find its prefix. Exceptions propagate
	 * without retry. No result map is built.</p>
	 *
	 * @param after Later snapshot of the same map kind
	 * @param selection Map of the same kind, or null for all keys. Values are ignored.
	 * @param visitor Receives the previous and new entries
	 * @throws IllegalArgumentException For different map kinds
	 * @throws UnsupportedOperationException For maps such as records without structural traversal
	 */
	public void visitDifferences(AMap<K,V> after,AMap<?,?> selection,BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor) {
		throw new UnsupportedOperationException("Difference visits not supported for "+getClass().getSimpleName());
	}

	final boolean sameRoot(AMap<?,?> other) {
		if (this==other) return true;
		Hash a=cachedHash();
		if (a==null) return false;
		Hash b=other.cachedHash();
		return b!=null && a.equals(b);
	}

	/** Ref.equals can hash an entire fresh subtree. Only use evidence already available. */
	static boolean sameBranch(Ref<?> a,Ref<?> b) {
		if (a==b) return true;
		if (a==null || b==null) return false;
		Hash ah=a.cachedHash(),bh=b.cachedHash();
		if (ah==null && a.isDirect()) ah=a.getValue().cachedHash();
		if (bh==null && b.isDirect()) bh=b.getValue().cachedHash();
		return ah!=null && bh!=null && ah.equals(bh);
	}

	/**
	 * Applies the changes from base to own to this destination. Matches entries by
	 * map slot and compares the whole stored entry, including the key. If one side
	 * left a slot unchanged, the other side wins. Only a change on both sides
	 * invokes the function, even for identical changes or two deletions.
	 *
	 * <p>A null entry means absence. A present entry may contain a nil value.
	 * The function must be pure and return an entry for the same slot, or null to
	 * remove it. Returns this object for an unchanged result. Unilateral changes
	 * may reuse entire branches of own. Use an empty base for a union with a
	 * function to resolve collisions.</p>
	 *
	 * @param base Common ancestor, of the same map kind as this map
	 * @param own Edited map, of the same kind
	 * @param merge Resolves concurrent changes given base, own and destination entries
	 * @return Merged map
	 * @throws IllegalArgumentException For different map kinds or a result in another slot
	 * @throws UnsupportedOperationException For maps such as records without structural merge
	 */
	public AMap<K,V> mergeThreeWay(AMap<K,V> base,AMap<K,V> own,ThreeWayMerge<MapEntry<K,V>> merge) {
		throw new UnsupportedOperationException("Three-way merge not supported for "+getClass().getSimpleName());
	}

	/**
	 * A shared first subtree (or Index entry key) proves a common prefix through
	 * the shallowest split, even when the subtree is only a hash. A hash-map
	 * leaf can span several digits, so its first key alone is insufficient.
	 */
	static boolean sharedPrefix(AMap<?,?> base,AMap<?,?> own,AMap<?,?> dest) {
		AMap<?,?> first=base.isEmpty()?own:base;
		return sameStart(first,own) && sameStart(first,dest);
	}

	private static boolean sameStart(AMap<?,?> first,AMap<?,?> next) {
		if (first==next || next.isEmpty()) return true;
		if (first instanceof MapLeaf || next instanceof MapLeaf) return false;
		return first.getRef(0).equals(next.getRef(0));
	}

	/** Called with entries already aligned to a single slot. Keep the destination on ties. */
	final MapEntry<K,V> mergeSlot(MapEntry<K,V> base,MapEntry<K,V> own,
			MapEntry<K,V> dest,ThreeWayMerge<MapEntry<K,V>> merge) {
		if (Utils.equals(base,own)) return dest;
		if (Utils.equals(base,dest)) return own;
		MapEntry<K,V> result=merge.merge(base,own,dest);
		if (result==null || result==dest) return result;
		if (result!=own && result!=base) {
			MapEntry<K,V> slot=(dest!=null)?dest:own!=null?own:base;
			if (!slot.keyEquals(result) && !(this instanceof Index<?,?> && slot.getKey() instanceof ABlobLike<?> a
					&& result.getKey() instanceof ABlobLike<?> b && Index.keyMatch(a,b))) {
				throw new IllegalArgumentException("Merge changed the entry's slot");
			}
		}
		return Utils.equals(dest,result)?dest:result;
	}

	/**
	 * Merge this map with another map, using the given function for each key that
	 * is present in either map and has a different value
	 *
	 * The function is passed null for missing values in either map, and must return
	 * type V.
	 *
	 * If the function returns null, the entry is removed.
	 *
	 * <p>Identity contract: implementations MUST return {@code this} (the exact same
	 * object, with no allocation) whenever the merged result is equal to {@code this}.
	 * In particular a no-op merge returns the receiver by reference identity. Callers
	 * may rely on a {@code result == this} reference check to detect "no change".</p>
	 *
	 * @param b    Other map to merge with
	 * @param func Merge function, returning a new value for each key
	 * @return A merged map, or this map (by reference identity) if no changes occurred
	 */
	public abstract AMap<K, V> mergeDifferences(AMap<K, V> b, MergeFunction<V> func);
	
	// TODO: should be: public abstract <K2, V2> AMap<K2, V2> map(Function<MapEntry<K, V>, MapEntry<K2, V2>> mapper);
	@Override
	public abstract <R extends ACell> ADataStructure<R> map(Function<MapEntry<K,V>, R> mapper);

}
