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
	 * @return held if the values agree, otherwise target itself unless some
	 *         unchanged refs need replacing
	 */
	@SuppressWarnings("unchecked")
	public static <T extends ACell> T preferRepresentation(T held,T target) {
		if (Cells.equals(held,target)) return held;
		if (held instanceof AMap<?,?> a && target instanceof AMap<?,?> b && comparableMaps(a,b)) {
			return (T)preferMaps(a,b);
		}
		return target;
	}

	/**
	 * Follow a single edit iteratively, without allocating traversal state or
	 * resolving identical refs. Also check small batches on the Java stack.
	 * Return the remaining allowance for side paths, or -1 if we need to
	 * substitute a ref or switch to the memoised walk. Charge each side path
	 * against the same allowance so a shared DAG can't multiply the work.
	 */
	private static int checkSharedRefs(AMap<?,?> held,AMap<?,?> target,int remaining) {
		for (;;) {
			AMap<?,?> nextHeld=null,nextTarget=null;
			int n=target.getRefCount();
			for (int i=0;i<n;i++) {
				Ref<?> old,next;
				if (target instanceof MapLeaf<?,?> leaf) {
					var entry=leaf.entryAt(i>>1);
					var match=matchingEntry(held,entry,i>>1);
					i++; // Key and value form one entry.
					if (match==null || match==entry) continue;
					if (match.getKeyRef()!=entry.getKeyRef()) return -1;
					old=match.getValueRef();
					next=entry.getValueRef();
				} else {
					old=matchingBranch(held,target,i);
					if (old==null) continue;
					next=target.getRef(i);
				}
				if (old==next) continue;
				if (old.equals(next)) return -1;
				if (next.getValue() instanceof AMap<?,?> child && old.getValue() instanceof AMap<?,?> prior
						&& comparableMaps(prior,child)) {
					if (nextTarget==null) {
						nextHeld=prior;
						nextTarget=child;
					} else {
						if (remaining==0) return -1;
						remaining=checkSharedRefs(prior,child,remaining-1);
						if (remaining<0) return -1;
					}
				}
			}
			if (nextTarget==null) return remaining;
			held=nextHeld;
			target=nextTarget;
		}
	}

	private static MapEntry<?,?> matchingEntry(AMap<?,?> held,MapEntry<?,?> entry,int pos) {
		if (held instanceof MapLeaf<?,?> && pos<held.count()) {
			var prior=held.entryAt(pos);
			if (prior==entry || prior.getKeyRef()==entry.getKeyRef()) return prior;
		}
		return held.getKeyRefEntry(entry.getRef(0));
	}

	private static Ref<?> matchingBranch(AMap<?,?> held,AMap<?,?> target,int i) {
		if (target instanceof Index<?,?> index) return index.matchingRef((Index<?,?>)held,i);
		return ((MapTree<?,?>)target).matchingChild((AHashMap<?,?>)held,i);
	}

	// Enough for an edit in every branch of a 16-way node.
	private static final int MAX_SIDE_PATHS=16;

	private static ACell preferMaps(AMap<?,?> held,AMap<?,?> target) {
		if (checkSharedRefs(held,target,MAX_SIDE_PATHS)>=0) return target;

		// updateRefs visits each child in order and rebuilds only changed nodes.
		// One visitor serves the entire edit. The JVM stack holds the parents.
		Rebuild walk=new Rebuild();
		ACell result=walk.rebuild(held,target);
		if (!walk.fallback) return result;
		return preferIterative(held,target);
	}

	/**
	 * Keep stack depth and branching independent. A single edited path takes
	 * no side paths. Bound the latter because repeated pairs in a shared DAG
	 * can generate exponentially many paths even at moderate depth.
	 *
	 * On either limit, unwind and retry only this immutable ref walk. Never
	 * catch an error from hashing or a store read, or repeat a user callback.
	 */
	private static final class Rebuild implements IRefFunction {
		private static final int MAX_DEPTH=32;
		private int depth,sidePaths;
		private boolean descended,fallback;
		private AMap<?,?> held,target;
		private int i;
		private Ref<?> valueRef;

		ACell rebuild(AMap<?,?> held,AMap<?,?> target) {
			var parentHeld=this.held;
			var parentTarget=this.target;
			int parentIndex=i;
			this.held=held;
			this.target=target;
			i=0;
			descended=false;
			depth++;
			ACell result=target.updateRefs(this);
			depth--;
			descended=true; // The parent has now visited at least one child.
			this.held=parentHeld;
			this.target=parentTarget;
			i=parentIndex;
			return result;
		}

		@Override @SuppressWarnings("rawtypes")
		public Ref apply(Ref next) {
			if (fallback) return next;
			Ref<?> old;
			int index=i++;
			if (target instanceof MapLeaf<?,?> leaf) {
				// The key and value are consecutive. Look up the entry once.
				// Consume valueRef before descending into a nested map.
				if ((index&1)==0) {
					int pos=index>>1;
					var entry=matchingEntry(held,leaf.entryAt(pos),pos);
					valueRef=(entry==null)?null:entry.getValueRef();
					return entry==null ? next : entry.getKeyRef();
				}
				old=valueRef;
			} else {
				old=matchingBranch(held,target,index);
			}
			if (old==null || old==next) return next;
			if (old.equals(next)) return old;
			if (next.getValue() instanceof AMap<?,?> child && old.getValue() instanceof AMap<?,?> prior
					&& comparableMaps(prior,child)) {
				if (depth>=MAX_DEPTH || (descended && ++sidePaths>MAX_SIDE_PATHS)) {
					fallback=true;
					return next;
				}
				ACell result=rebuild(prior,child);
				if (result!=child) return result.getRef();
			}
			return next;
		}
	}

	private static ACell preferIterative(AMap<?,?> held,AMap<?,?> target) {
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

	private static final class Frame implements IRefFunction {
		final Frame parent;
		final AMap<?,?> held,target;
		int i,descents;
		MapEntry<?,?> prior;
		int firstIndex;
		Ref<?> first;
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
			if (!(target instanceof MapLeaf<?,?> leaf)) return matchingBranch(held,target,i);
			if ((i&1)==0) prior=matchingEntry(held,leaf.entryAt(i>>1),i>>1);
			return prior==null ? null : prior.getRef(i&1);
		}

		void replace(Ref<?> ref) {
			// Most rebuilt ancestors have just one corrected child. Remember
			// it here and allocate an array only on a second correction.
			if (first==null) {
				first=ref;
				firstIndex=i;
			} else {
				if (refs==null) {
					refs=target.getChildRefs();
					refs[firstIndex]=first;
				}
				refs[i]=ref;
			}
		}

		ACell result() {
			if (first==null) return target;
			i=0;
			return target.updateRefs(this);
		}

		@Override @SuppressWarnings("rawtypes")
		public Ref apply(Ref original) {
			if (refs!=null) return refs[i++];
			return (i++==firstIndex) ? first : original;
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
