package convex.core.data;

import java.util.Collection;
import java.util.HashMap;

import convex.core.lang.RT;

/**
 * Utility class for map functions
 *
 */
public class Maps {
	private static final AMap<?, ?> EMPTY_MAP = Cells.intern(MapLeaf.emptyMap());
	
	public static final Ref<AMap<?, ?>> EMPTY_REF = EMPTY_MAP.getRef();

	@SuppressWarnings("unchecked")
	public static <K extends ACell, V extends ACell, R extends AHashMap<K, V>> R empty() {
		return (R) EMPTY_MAP;
	}

	@SuppressWarnings("unchecked")
	public static <K extends ACell, V extends ACell, R extends AMap<K, V>> Ref<R> emptyRef() {
		return (Ref<R>) EMPTY_REF;
	}

	public static <K extends ACell, V extends ACell> MapLeaf<K, V> create(K k, V v) {
		return MapLeaf.create(MapEntry.create(k, v));
	}

	/**
	 * Constructs a map with the given keys and values. If keys are repeated, later keys will
	 * overwrite earlier ones. Performs conversion to CVM types.
	 * @param <R> Map type
	 * @param <K> Key type
	 * @param <V> Value type
	 * @param keysAndValues Keys and values to include
	 * @return Map with given keys and values
	 */
	@SuppressWarnings("unchecked")
	public static <R extends AHashMap<K, V>, K extends ACell, V extends ACell> R of(Object... keysAndValues) {
		int n = keysAndValues.length >> 1;
		if (keysAndValues.length != n * 2)
			throw new IllegalArgumentException("Even number of values need for key-value pairs");

		AMap<K, V> result = Maps.empty();
		for (int i = 0; i < n; i++) {
			K key = (K) RT.cvm(keysAndValues[i * 2]);
			V value = (V) RT.cvm(keysAndValues[i * 2 + 1]);
			result = result.assoc(key, value);
		}
		return (R) result;
	}
	
	/**
	 * Constructs a map with the given keys and values. If keys are repeated, later keys will
	 * overwrite earlier ones. Performs conversion to CVM types.
	 * @param <R> Map type
	 * @param <K> Key type
	 * @param <V> Value type
	 * @param keysAndValues Keys and values to include
	 * @return Map with given keys and values
	 */
	@SuppressWarnings("unchecked")
	public static <R extends AHashMap<K, V>, K extends ACell, V extends ACell> R create(ACell[] keysAndValues) {
		int n = keysAndValues.length >> 1;
		if (keysAndValues.length != n * 2)
			throw new IllegalArgumentException("Even number of values need for key-value pairs");

		AMap<K, V> result = Maps.empty();
		for (int i = 0; i < n; i++) {
			K key = (K) keysAndValues[i * 2];
			V value = (V) keysAndValues[i * 2 + 1];
			result = result.assoc(key, value);
		}
		return (R) result;
	}

	@SuppressWarnings("unchecked")
	public static <K, V> HashMap<K, V> hashMapOf(Object... keysAndValues) {
		int n = keysAndValues.length >> 1;
		HashMap<K, V> result = new HashMap<>(n);
		if (keysAndValues.length != n * 2)
			throw new IllegalArgumentException("Even number of values need for key-value pairs");
		for (int i = 0; i < n; i++) {
			K key = (K) keysAndValues[i * 2];
			V value = (V) keysAndValues[i * 2 + 1];
			result.put(key, value);
		}
		return result;
	}

	/**
	 * Create a map with a collection of entries.
	 * 
	 * @param <K> Key type
	 * @param <V> Value type
	 * @param entries Entries to include
	 * @return AHashMap instance
	 */
	public static <K extends ACell, V extends ACell> AHashMap<K, V> create(java.util.List<MapEntry<K, V>> entries) {
		return createWithShift(0, entries);
	}

	/**
	 * Create a hashmap with the correct shift and given entries.
	 * 
	 * @param <K>     Key type
	 * @param <V>     Value type
	 * @param shift Shift level of map
	 * @param entries Entries to include
	 * @return AHashMap instance
	 */
	public static <K extends ACell, V extends ACell> AHashMap<K, V> createWithShift(int shift, java.util.List<MapEntry<K, V>> entries) {
		int n = entries.size();
		if (n == 0) return empty();
		AHashMap<K, V> result = Maps.empty();
		for (int i=0; i<n; i++) {
			AVector<?> v=entries.get(i);
			@SuppressWarnings("unchecked")
			MapEntry<K,V> e=MapEntry.convertOrNull(v); // Ensure a Map entry
			result = result.assocEntry(e);
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	public static <K extends ACell, V extends ACell, R extends AMap<K, V>> R coerce(AMap<?, ?> m) {
		return (R) m;
	}
	
	/**
	 * Keep the value of a prepared edit, preferring the destination's cells at
	 * unchanged locations. Hash maps and Indexes compare corresponding entries
	 * recursively. Other values are whole replacements. Both inputs must be
	 * usable in the same store.
	 *
	 * @param <T> Value type
	 * @param held Destination, senior wherever the values agree
	 * @param target Selected value, including the exact keys and any explicit nils
	 * @return A value equal to target
	 */
	@SuppressWarnings("unchecked")
	public static <T extends ACell> T preferRepresentation(T held,T target) {
		if (Cells.equals(held,target)) return held;
		if (held instanceof AMap<?,?> a && target instanceof AMap<?,?> b && comparableMaps(a,b)) {
			return (T)preferMaps(a,b);
		}
		return target;
	}

	private static ACell preferMaps(AMap<?,?> held,AMap<?,?> target) {
		// Walk the target bottom up. The explicit stack also handles deeply
		// nested maps and Indexes. Only changed refs need a replacement array.
		Frame frame=new Frame(null,held,target);
		HashMap<Frame,ACell> shared=null;
		for (;;) {
			if (frame.i==frame.target.getRefCount()) {
				ACell result=frame.result();
				if (frame.parent==null) return result;
				// A repeated pair of branching nodes can have exponentially many
				// paths. A single edited path never needs a memo table.
				if (frame.descents>1) {
					if (shared==null) shared=new HashMap<>();
					shared.put(frame,result);
				}
				if (result!=frame.target) frame.parent.replace(result.getRef());
				frame=frame.parent;
				frame.i++;
				continue;
			}
			Ref<?> old=frame.match();
			Ref<?> next=frame.target.getRef(frame.i);
			if (old!=null && old!=next) {
				if (old.equals(next)) {
					frame.replace(old);
				} else if (next.getValue() instanceof AMap<?,?> child
						&& old.getValue() instanceof AMap<?,?> prior && comparableMaps(prior,child)) {
					frame.descents++;
					Frame sub=new Frame(frame,prior,child);
					ACell known=(shared==null)?null:shared.get(sub);
					if (known==null) {
						frame=sub;
						continue;
					}
					if (known!=child) frame.replace(known.getRef());
				}
			}
			frame.i++;
		}
	}

	private static boolean comparableMaps(AMap<?,?> held,AMap<?,?> target) {
		if (held.isEmpty() || target.isEmpty()) return false;
		return (held instanceof AHashMap<?,?> && target instanceof AHashMap<?,?>)
				|| (held instanceof Index<?,?> && target instanceof Index<?,?>);
	}

	private static final class Frame {
		final Frame parent;
		final AMap<?,?> held,target;
		int i,descents;
		MapEntry<?,?> prior;
		Ref<?>[] refs;

		Frame(Frame parent,AMap<?,?> held,AMap<?,?> target) {
			this.parent=parent;
			this.held=held;
			this.target=target;
		}

		// Only the same pair of objects has the same representation choices.
		@Override public boolean equals(Object o) {
			return o instanceof Frame f && f.held==held && f.target==target;
		}

		@Override public int hashCode() {
			return 31*System.identityHashCode(held)+System.identityHashCode(target);
		}

		Ref<?> match() {
			if (target instanceof Index<?,?> index) return index.matchingRef((Index<?,?>)held,i);
			if (target instanceof MapTree<?,?> tree) return tree.matchingChild((AHashMap<?,?>)held,i);
			// Leaf refs alternate keys and values. Compare keys without resolving payloads.
			if ((i&1)==0) {
				int pos=i>>1;
				var entry=target.entryAt(pos);
				prior=(held instanceof MapLeaf<?,?> && pos<held.count() && held.entryAt(pos)==entry)
						? entry : held.getKeyRefEntry(target.getRef(i));
			}
			return prior==null ? null : prior.getRef(i&1);
		}

		void replace(Ref<?> ref) {
			if (refs==null) refs=target.getChildRefs();
			refs[i]=ref;
		}

		ACell result() {
			if (refs==null) return target;
			i=0;
			return target.updateRefs(ref -> refs[i++]);
		}
	}

	public static int MAX_ENCODING_SIZE = Math.max(MapTree.MAX_ENCODING_LENGTH, MapLeaf.MAX_ENCODING_LENGTH);

	public static <K extends ACell, V extends ACell> Hash getFirstHash(AHashMap<K, V> map) {
		return map.getFirstHash();
	}

	public static <K extends ACell, V extends ACell> AMap<K, V> zipMap(AVector<K> keys, AVector<V> values) {
		AMap<K, V> result=empty();
		long n=Math.min(keys.count(),  values.count());
		for (long i=0; i<n; i++) {
			result=result.assoc(keys.get(i), values.get(i));
		}
		return result;
	}

	public static <K extends ACell, V extends ACell> AMap<K, V> fromEntries(Collection<MapEntry<K, V>> entries) {
		AMap<K, V> result=Maps.empty();
		for (MapEntry<K,V> me:entries) {
			result=result.assocEntry(me);
		}
		return result;
	}




}
