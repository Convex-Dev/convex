package convex.core.data;

import java.util.Comparator;
import java.util.Objects;

/**
 * Lexicographic order for vectors, with a stable comparator per position.
 * A shorter vector sorts before all its extensions. Two vectors are equivalent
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

	void checkLength(long n) {
		if (n>columns.length) throw new IllegalArgumentException("Too many vector components");
	}

	@Override
	public int compare(AVector<?> a,AVector<?> b) {
		int cmp=comparePrefix(a,b);
		return cmp!=0 ? cmp : Long.compare(a.count(),b.count());
	}

	/**
	 * Compares the leading components of a vector with a sequence. Returns
	 * zero when the entire prefix matches, even if the vector continues.
	 * Otherwise the first differing component decides the sign. A vector
	 * that ends before an otherwise matching prefix compares lower.
	 *
	 * @throws IllegalArgumentException if either input exceeds the configured length
	 */
	@SuppressWarnings("unchecked")
	public int comparePrefix(AVector<?> vector,ASequence<?> prefix) {
		checkLength(vector.count());
		checkLength(prefix.count());
		long n=Math.min(vector.count(),prefix.count());
		for (int i=0;i<n;i++) {
			// Different positions may accept different cell types.
			int cmp=((Comparator<ACell>)columns[i]).compare(vector.get(i),prefix.get(i));
			if (cmp!=0) return cmp;
		}
		return vector.count()<prefix.count() ? -1 : 0;
	}
}
