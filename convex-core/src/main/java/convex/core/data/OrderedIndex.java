package convex.core.data;

import java.util.Comparator;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Read-only snapshot backed by a persistent tree. Use {@link BTree#create}
 * directly for updates, positional access and access to the stored root.
 */
public final class OrderedIndex<K extends ACell,V extends ACell>
		implements IOrderedIndex<K,V>, ISingleIndex<K,V>, IUniqueIndex<K,V> {

	private final AOrderedTree<K,V> tree;

	private OrderedIndex(AOrderedTree<K,V> tree) {
		this.tree=tree;
	}

	/** Builds a persistent snapshot, rejecting keys that compare equal. */
	public static <K extends ACell,V extends ACell> OrderedIndex<K,V> create(
			Map<? extends K,? extends V> source, Comparator<? super K> comparator) {
		return new OrderedIndex<>(BTree.create(source,comparator));
	}

	@Override
	public Comparator<? super K> comparator() {
		return tree.comparator();
	}

	@Override
	public Iterable<V> getMatches(K key) {
		return tree.getMatches(key);
	}

	@Override
	public void forEachMatch(K key, Consumer<? super V> visitor) {
		tree.forEachMatch(key,visitor);
	}

	@Override
	public void forEachRange(K lower,K upper,BiConsumer<? super K,? super V> visitor) {
		tree.forEachRange(lower,upper,visitor);
	}
}
