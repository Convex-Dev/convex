package convex.core.data;

import java.util.Comparator;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

import convex.core.data.type.AType;
import convex.core.data.type.Types;
import convex.core.data.util.BlobBuilder;

/**
 * Abstract base class for Indexes: a sorted radix-tree map of Blobs to Values.
 * 
 * Primary benefits: - Provide sorted orderings for indexes - Support Schedule
 * data structure
 * 
 * @param <K> Type of Index keys
 * @param <V> Type of Index values
 */
public abstract class AIndex<K extends ABlobLike<?>, V extends ACell> extends AMap<K, V> implements IOrderedIndex<K,V> {
	protected AIndex(long count) {
		super(count);
	}

	/** CAD003 compares only the first 255 bytes, regardless of the stored key type. */
	static final Comparator<ABlobLike<?>> KEY_ORDER=(a,b)->{
		long an=Math.min(a.count(),Index.MAX_DEPTH/2);
		long bn=Math.min(b.count(),Index.MAX_DEPTH/2);
		long limit=Math.min(an,bn);
		for (int i=0;i<limit;i++) {
			int cmp=Byte.compareUnsigned(a.byteAtUnchecked(i),b.byteAtUnchecked(i));
			if (cmp!=0) return cmp;
		}
		return Long.compare(an,bn);
	};

	@Override
	public Comparator<ABlobLike<?>> comparator() {
		return KEY_ORDER;
	}

	@Override
	public void forEachRange(K lower, K upper, BiConsumer<? super K,? super V> visitor) {
		if (comparator().compare(lower,upper)>0) throw new IllegalArgumentException("Reversed key range");
		slice(seek(lower),seek(upper)).forEach(visitor);
	}

	@SuppressWarnings("unchecked")
	@Override
	public final V get(ACell key) {
		if (key instanceof ABlobLike k) {
			return get((K)k);
		}
		return null;
	}

	@SuppressWarnings("unchecked")
	@Override
	public boolean containsKey(ACell key) {
		if (key instanceof ABlobLike k) {
			return (getEntry((K)k) != null);
			
		}
		return false;
	}

	/**
	 * Gets the map entry for a given Blob
	 * 
	 * @param key Key to lookup up
	 * @return The value specified by the given blob key or null if not present.
	 */
	public abstract V get(K key);

	@Override
	public Set<Entry<K, V>> entrySet() {
		return new IndexEntrySet<>(this);
	}
	
	@Override
	public boolean print(BlobBuilder sb, long limit) {
		sb.append("#Index ");
		return super.print(sb, limit);
	}

	@Override
	public abstract int getRefCount();

	@Override
	public abstract <R extends ACell> Ref<R> getRef(int i);

	@Override
	public boolean isCanonical() {
		return true;
	}
	
	@Override
	public AType getType() {
		return Types.INDEX;
	}

	/**
	 * Associates a blob key with a value in this data structure.
	 * 
	 * Returns null if the key is not a valid Index key
	 */
	@Override
	public abstract AIndex<K, V> assoc(ACell key, ACell value);

	/**
	 * Updates the value for a key, as {@link AMap#update(ACell, BiFunction, Object)}.
	 *
	 * Returns null if the key is not a valid Index key
	 */
	@SuppressWarnings("unchecked")
	@Override
	public final <A> AIndex<K, V> update(ACell key, BiFunction<? super V, ? super A, ? extends V> function, A arg) {
		if (key instanceof ABlobLike) return update((K)key,function,arg);
		return null;
	}

	/**
	 * Updates the value for a key, as {@link AMap#update(ACell, UnaryOperator)}.
	 *
	 * Returns null if the key is not a valid Index key
	 */
	@SuppressWarnings("unchecked")
	@Override
	public final AIndex<K, V> update(ACell key, UnaryOperator<V> function) {
		if (key instanceof ABlobLike) return update((K)key,function);
		return null;
	}

	public abstract <A> AIndex<K, V> update(K key, BiFunction<? super V, ? super A, ? extends V> function, A arg);

	public abstract AIndex<K, V> update(K key, UnaryOperator<V> function);

	@SuppressWarnings("unchecked")
	@Override
	public final AIndex<K, V> dissoc(ACell key) {
		if (key instanceof ABlobLike) {
			return dissoc((K)key);
		}
		return this;
	}
	
	public abstract AIndex<K, V> dissoc(K key);

	@Override
	public MapEntry<K, V> getKeyRefEntry(Ref<ACell> ref) {
		return getEntry(ref.getValue());
	}

	@Override
	public abstract MapEntry<K, V> entryAt(long i);

	@SuppressWarnings("unchecked")
	public MapEntry<K, V> getEntry(ACell key) {
		if (key instanceof ABlobLike) return getEntry((K)key);
		return null;
	}
	
	public abstract MapEntry<K, V> getEntry(K key);

}
