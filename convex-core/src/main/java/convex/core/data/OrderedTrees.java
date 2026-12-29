package convex.core.data;

import java.util.function.BiConsumer;

/** Searches over immutable ordered tree snapshots. */
public final class OrderedTrees {
	private OrderedTrees() {}

	private static VectorComparator requireOrder(AOrderedTree<? extends AVector<?>,?> tree,ASequence<?> prefix) {
		if (!(tree.comparator() instanceof VectorComparator order)) {
			throw new IllegalArgumentException("Prefix searches require a VectorComparator");
		}
		order.checkLength(prefix.count());
		return order;
	}

	/**
	 * Zero-based lower bound of the prefix, as for {@link AOrderedTree#seek}.
	 * Returns the insertion position on a miss, including the tree's count
	 * if the prefix follows all stored keys. An empty prefix starts at zero.
	 */
	public static long seekPrefix(AOrderedTree<? extends AVector<?>,?> tree,ASequence<?> prefix) {
		return lowerBound(requireOrder(tree,prefix),tree,prefix);
	}

	/**
	 * Position just past the matching run, equal to seekPrefix on a miss.
	 * Subtract seekPrefix to count matches without visiting the entries.
	 */
	public static long seekAfterPrefix(AOrderedTree<? extends AVector<?>,?> tree,ASequence<?> prefix) {
		return upperBound(requireOrder(tree,prefix),tree,prefix);
	}

	private static long lowerBound(VectorComparator order,AOrderedTree<? extends AVector<?>,?> tree,ASequence<?> prefix) {
		return prefix.count()==0 ? 0 : tree.partitionPoint(key->order.comparePrefix(key,prefix)<0);
	}

	private static long upperBound(VectorComparator order,AOrderedTree<? extends AVector<?>,?> tree,ASequence<?> prefix) {
		return prefix.count()==0 ? tree.count() : tree.partitionPoint(key->order.comparePrefix(key,prefix)<=0);
	}

	/**
	 * Returns the first stored entry in tree order matching the prefix, or null
	 * for a miss. An empty prefix selects the first entry in the whole tree.
	 * The search needs neither the end of the run nor the values of other entries.
	 */
	public static <K extends AVector<?>,V extends ACell> MapEntry<K,V> firstEntryWithPrefix(
			AOrderedTree<K,V> tree,ASequence<?> prefix) {
		var order=requireOrder(tree,prefix);
		if (prefix.count()==0) return tree.count()==0 ? null : tree.entryAt(0);
		return tree.firstMatch(key->order.comparePrefix(key,prefix));
	}

	/**
	 * Visits complete keys and values in the contiguous run matching the prefix.
	 * Uses the tree's own component orders, including their equivalence rules.
	 * An empty prefix visits all entries. A BTree uses two logarithmic searches
	 * and one traversal of the matching range.
	 *
	 * @throws IllegalArgumentException for another tree order or an overlong prefix
	 */
	public static <K extends AVector<?>,V extends ACell> void forEachPrefix(
			AOrderedTree<K,V> tree,ASequence<?> prefix,BiConsumer<? super K,? super V> visitor) {
		var order=requireOrder(tree,prefix);
		if (prefix.count()==0) {
			tree.forEach(visitor);
			return;
		}
		long start=lowerBound(order,tree,prefix);
		long end=upperBound(order,tree,prefix);
		tree.visit(start,end,visitor);
	}
}
