package convex.lattice;

import java.util.Comparator;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.BTree;
import convex.core.data.IOrderedIndex;
import convex.core.data.ISingleIndex;
import convex.core.data.IUniqueIndex;
import convex.core.data.MapEntry;
import convex.core.lang.RT;
import convex.lattice.cursor.AForkableCursor;

/**
 * Mutable ordered index over a cursor holding a {@link BTree} root. Each read
 * uses one immutable tree and edits atomically replace the root. Missing storage
 * reads as an empty tree and stays absent until a write changes it.
 *
 * <p>The owner supplies the same stable comparator whenever it reopens the root.
 * Validate foreign roots before binding. Replication policy belongs to the
 * enclosing component. A fork with edits on both sides reports a conflict.
 *
 * @param <K> Key type
 * @param <V> Value type
 */
public class BTreeComponent<K extends ACell,V extends ACell>
		extends AIndexComponent<K,V,AVector<ACell>>
		implements ISingleIndex<K,V>, IUniqueIndex<K,V>, IOrderedIndex<K,V>,
			TransactionalComponent<AVector<ACell>,BTreeComponent<K,V>> {

	private final BTree<K,V> empty;

	/** Binds a vector location without reading or initialising it. */
	public BTreeComponent(AForkableCursor<AVector<ACell>> cursor,Comparator<? super K> comparator) {
		super(cursor);
		empty=BTree.empty(comparator);
	}

	@Override public Comparator<? super K> comparator() { return empty.comparator(); }

	@Override protected AVector<ACell> requireContainer(ACell stored) {
		if (stored==null) return null;
		AVector<ACell> root=RT.ensureVector(stored);
		if (root==null) throw new IllegalStateException("BTree operation requires a vector at this path");
		return root;
	}

	private BTree<K,V> wrap(AVector<ACell> root) {
		return root==null ? empty : BTree.wrap(root,comparator());
	}

	/** Captures the current immutable tree for consistent multi-step reads. */
	public BTree<K,V> tree() { return wrap(get()); }

	@Override protected AVector<ACell> createContainer() { return empty.getData(); }
	@Override protected AVector<ACell> emptyContainer(AVector<ACell> root) { return empty.getData(); }
	@Override protected long entryCount(AVector<ACell> root) { return wrap(root).count(); }
	@Override protected MapEntry<K,V> findEntry(AVector<ACell> root,K key) { return wrap(root).getEntry(key); }
	@Override protected AVector<ACell> assoc(AVector<ACell> root,K key,V value) {
		return wrap(root).assoc(key,value).getData();
	}
	@Override protected AVector<ACell> dissoc(AVector<ACell> root,K key) {
		return wrap(root).dissoc(key).getData();
	}

	@Override public V get(K key) { return super.get(key); }
	@Override public boolean containsKey(K key) { return super.containsKey(key); }
	@Override public long size() { return super.size(); }
	@Override public boolean isEmpty() { return super.isEmpty(); }
	@Override public V put(K key,V value) { return super.put(key,value); }
	@Override public V remove(K key) { return super.remove(key); }
	@Override public void clear() { super.clear(); }

	@Override public Iterable<V> getMatches(K key) { return tree().getMatches(key); }
	@Override public void forEachMatch(K key,Consumer<? super V> visitor) {
		tree().forEachMatch(key,visitor);
	}
	@Override public void forEachRange(K lower,K upper,BiConsumer<? super K,? super V> visitor) {
		tree().forEachRange(lower,upper,visitor);
	}

	@Override public BTreeComponent<K,V> rebind(AForkableCursor<AVector<ACell>> cursor) {
		return new BTreeComponent<>(cursor,comparator());
	}
	@Override public BTreeComponent<K,V> snapshot() { return rebind(storage.snapshot()); }
	@Override public BTreeComponent<K,V> fork() { return rebind(storage.fork()); }
}
