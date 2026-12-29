package convex.core.data;

import java.util.Comparator;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Lexicographic order for vector keys, with a stable comparator per position.
 * A shorter vector sorts before all its extensions. Two keys are equivalent
 * only if they have the same length and every corresponding component compares
 * equal. The caller supplies the right cell types and nil policy for each position.
 */
public final class VectorComparator implements Comparator<AVector<?>> {
	private final Comparator<?>[] columns;

	private VectorComparator(Comparator<?>[] columns) {
		this.columns=columns;
	}

	/**
	 * Creates an order for vectors up to the supplied number of components.
	 * For example, a name collation followed by a descending row ID.
	 */
	@SafeVarargs
	public static VectorComparator of(Comparator<? extends ACell>... columns) {
		if (columns.length==0) throw new IllegalArgumentException("Expected at least one component order");
		Comparator<?>[] copy=new Comparator<?>[columns.length];
		for (int i=0;i<copy.length;i++) copy[i]=Objects.requireNonNull(columns[i]);
		return new VectorComparator(copy);
	}

	private void checkLength(long n) {
		if (n>columns.length) throw new IllegalArgumentException("Too many key components");
	}

	@Override
	public int compare(AVector<?> a,AVector<?> b) {
		checkLength(a.count());
		checkLength(b.count());
		int cmp=comparePrefix(a,b);
		return cmp!=0 ? cmp : Long.compare(a.count(),b.count());
	}

	// Zero here covers the whole prefix run. It is not equality in the tree.
	@SuppressWarnings("unchecked")
	private int comparePrefix(AVector<?> key,ASequence<?> prefix) {
		long n=Math.min(key.count(),prefix.count());
		for (int i=0;i<n;i++) {
			// Different positions may accept different cell types.
			int cmp=((Comparator<ACell>)columns[i]).compare(key.get(i),prefix.get(i));
			if (cmp!=0) return cmp;
		}
		return key.count()<prefix.count() ? -1 : 0;
	}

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
		return requireOrder(tree,prefix).lowerBound(tree,prefix);
	}

	private long lowerBound(AOrderedTree<? extends AVector<?>,?> tree,ASequence<?> prefix) {
		return prefix.count()==0 ? 0 : tree.partitionPoint(key->comparePrefix(key,prefix)<0);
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
		long start=order.lowerBound(tree,prefix);
		long end=tree.partitionPoint(key->order.comparePrefix(key,prefix)<=0);
		tree.visit(start,end,visitor);
	}
}
