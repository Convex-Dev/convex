package convex.lattice;

import java.io.IOException;

import convex.core.data.ACell;
import convex.core.data.Cells;
import convex.core.data.MapEntry;
import convex.core.store.Persister;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ALazyCursor;

/**
 * Atomic operations on a single-key index with at most one value per key.
 * Subclasses choose which operations to expose. The cursor holds the immutable
 * storage cell, which can have a different API from the index it represents.
 * No merge or publication policy is implied.
 *
 * @param <K> Key type
 * @param <V> Entry value type
 * @param <S> Stored representation
 */
public abstract class AIndexComponent<K extends ACell,V extends ACell,S extends ACell>
		extends ALatticeComponent<S> {

	protected AIndexComponent(AForkableCursor<S> cursor) { super(cursor); }

	/** Check the storage representation without traversing it. Return null for absence. */
	protected abstract S requireContainer(ACell stored);

	/**
	 * Creates a container for a write to absent storage. Return a non-null container
	 * (which may contain initial entries), or throw to forbid creation. This hook
	 * must be pure: atomic updates may retry it. Reads, removals and clear never
	 * call it, and incompatible existing storage is rejected before creation. A write
	 * through an {@link #entry} view calls it whenever the index is absent, including a
	 * write that changes nothing, and is refused if it throws.
	 */
	protected abstract S createContainer();

	// These hooks operate on a single non-null snapshot and may be retried.
	protected abstract MapEntry<K,V> findEntry(S container,K key);
	protected abstract long entryCount(S container);
	protected abstract ACell emptyContainer(S container);
	protected abstract ACell dissoc(S container,K key);

	/** Associate the supplied object, even when persisting an equal value in different cells. */
	protected abstract ACell assoc(S container,K key,V value);

	/** Keep equal values on ordinary writes. A representation may do this in one descent. */
	protected ACell putValue(S container,K key,V value) {
		var entry=findEntry(container,key);
		if (entry!=null && Cells.equals(entry.getValue(),value)) return container;
		return assoc(container,key,value);
	}

	// Check foreign storage before a generic cursor read can cast it to S.
	@SuppressWarnings("unchecked")
	private AForkableCursor<ACell> values() {
		return (AForkableCursor<ACell>)(AForkableCursor<?>)cursor();
	}

	/** Returns an immutable storage snapshot, or null for absent storage. */
	protected S get() { return requireContainer(values().getOrDefault(null)); }
	protected V get(K key) { return valueAt(get(),key); }
	protected boolean containsKey(K key) { return entryAt(get(),key)!=null; }
	protected long size() { S data=get(); return data==null?0:entryCount(data); }
	protected boolean isEmpty() { return size()==0; }

	private MapEntry<K,V> entryAt(S data,K key) {
		return data==null?null:findEntry(data,key);
	}

	private V valueAt(S data,K key) {
		var entry=entryAt(data,key);
		return entry==null?null:entry.getValue();
	}

	private ACell associate(ACell stored,K key,V value) {
		S data=requireContainer(stored);
		ACell result=putValue(data==null?createContainer():data,key,value);
		if (result==null) throw new IllegalArgumentException("Key is not supported by this index");
		return result;
	}

	/** Associates a value atomically, returning the previous value. Nil is a stored value. */
	protected V put(K key,V value) {
		ACell before=values().getAndUpdate(stored -> associate(stored,key,value));
		return valueAt(requireContainer(before),key);
	}

	/** Removes a key, returning its previous value. Absent storage stays absent. */
	protected V remove(K key) {
		ACell before=values().getAndUpdate(stored -> {
			S data=requireContainer(stored);
			return data==null?stored:dissoc(data,key);
		});
		return valueAt(requireContainer(before),key);
	}

	/** Empties an existing index without materialising absent storage. */
	protected void clear() {
		values().update(stored -> {
			S data=requireContainer(stored);
			return data==null || entryCount(data)==0?stored:emptyContainer(data);
		});
	}

	/**
	 * A shared view of one entry, for binding a child component within this
	 * component's own value. A missing key is absent, as on a path: a required read
	 * throws, and a stored nil is present. A changed write inserts the key, using
	 * {@link #createContainer()} when the containing index is absent. Where the index is
	 * absent and {@link #createContainer()} throws, every write is refused with its
	 * exception, whatever the value. A write that changes nothing creates nothing;
	 * setting an absent entry to null is such a write, and {@link #put} inserts a nil value.
	 * The caller declares the entry type for a heterogeneous index; this does not
	 * validate the entry's representation. The child component owns that check.
	 * @param <T> Entry type expected by the child
	 * @param key Entry key
	 * @return Shared entry cursor
	 */
	@SuppressWarnings("unchecked")
	protected <T extends V> AForkableCursor<T> entry(K key) {
		return (AForkableCursor<T>)new Entry(values(),key);
	}

	/** One entry, read through the index's storage check and constructed with its creation policy. */
	private final class Entry extends ALazyCursor<V> {
		private final K key;

		Entry(AForkableCursor<ACell> values,K key) {
			super(values,null);
			this.key=key;
		}

		@Override protected WatchKey watchKey() { return new WatchKey(key,AIndexComponent.this); }

		@Override protected Object locate(ACell stored) {
			var entry=entryAt(requireContainer(stored),key);
			return entry==null?MISSING:entry.getValue();
		}

		@Override protected ACell construct(ACell stored,V value) { return associate(stored,key,value); }

		// Persist the value under the original stored key, even when the lookup
		// key has a different representation but selects the same entry.
		@Override protected ACell persistIn(ACell stored,Persister persister) throws IOException {
			S data=requireContainer(stored);
			var entry=entryAt(data,key);
			if (entry==null) return stored;
			V value=entry.getValue();
			if (value==null) return stored;
			V persisted=persister.persist(value);
			return persisted==value?stored:AIndexComponent.this.assoc(data,entry.getKey(),persisted);
		}
	}
}
