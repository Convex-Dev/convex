package convex.core.data;

import java.util.Collections;
import java.util.Comparator;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import convex.core.exceptions.InvalidDataException;

/**
 * Persistent ordered tree with one association per comparator-equivalent key.
 * The tree holds a stable comparator supplied by the application. Its stored
 * data consists entirely of cells. Implementations may use different layouts.
 *
 * @param <K> Type of keys
 * @param <V> Type of matching values
 */
public abstract class AOrderedTree<K extends ACell,V extends ACell>
		implements IOrderedIndex<K,V>, ISingleIndex<K,V>, IUniqueIndex<K,V>, IValidated {

	private final Comparator<? super K> order;

	protected AOrderedTree(Comparator<? super K> comparator) {
		order=Objects.requireNonNull(comparator);
	}

	@Override
	public final Comparator<? super K> comparator() {
		return order;
	}

	/**
	 * The cell to persist, embed in another data structure or compare for CAD3
	 * equality. The comparator belongs to the Java view and must be retained
	 * separately to reopen the tree.
	 */
	public abstract ACell getData();

	/**
	 * Checks the entire tree structure and key order under this comparator.
	 * This explicit traversal is intended for tests and externally supplied
	 * roots. It does not check the stored values or their application types.
	 *
	 * @throws InvalidDataException if the structure or ordering is invalid
	 */
	@Override
	public abstract void validate() throws InvalidDataException;

	/** Number of associations. */
	public abstract long count();

	/** Stored entry, or null for a miss. */
	public abstract MapEntry<K,V> getEntry(K key);

	/** Entry at a zero-based position in key order. */
	public abstract MapEntry<K,V> entryAt(long position);

	/** Lower bound in 0..count(), including the insertion point for a missing key. */
	public abstract long seek(K key);

	/**
	 * Size of an initial run of keys. The predicate must be true up to a
	 * single boundary and false thereafter. Trees can descend by separator
	 * instead of repeatedly looking up positions.
	 */
	protected long partitionPoint(Predicate<? super K> before) {
		long lo=0, hi=count();
		while (lo<hi) {
			long mid=(lo+hi)>>>1;
			if (before.test(entryAt(mid).getKey())) lo=mid+1;
			else hi=mid;
		}
		return lo;
	}

	/**
	 * First entry in a contiguous run, or null. The comparison must be
	 * negative before the run, zero throughout it and positive afterwards.
	 */
	protected MapEntry<K,V> firstMatch(ToIntFunction<? super K> comparison) {
		long start=partitionPoint(key->comparison.applyAsInt(key)<0);
		if (start==count()) return null;
		var entry=entryAt(start);
		return comparison.applyAsInt(entry.getKey())==0 ? entry : null;
	}

	/** Returns the updated tree. Replacing a value retains the original key. */
	public abstract AOrderedTree<K,V> assoc(K key,V value);

	/** Returns the tree without the specified key. */
	public abstract AOrderedTree<K,V> dissoc(K key);

	/** Returns the entries at positions [start,end), or null for invalid bounds. */
	public abstract AOrderedTree<K,V> slice(long start,long end);

	/** Value or null. Use getEntry to distinguish a stored nil from a miss. */
	public V get(K key) {
		var entry=getEntry(key);
		return entry==null ? null : entry.getValue();
	}

	@Override
	public Iterable<V> getMatches(K key) {
		var entry=getEntry(key);
		return entry==null ? Collections.emptyList() : Collections.singletonList(entry.getValue());
	}

	@Override
	public void forEachMatch(K key, Consumer<? super V> visitor) {
		var entry=getEntry(key);
		if (entry!=null) visitor.accept(entry.getValue());
	}

	/** Visits all entries in key order. */
	public void forEach(BiConsumer<? super K,? super V> visitor) {
		visit(0,count(),visitor);
	}

	@Override
	public void forEachRange(K lower, K upper, BiConsumer<? super K,? super V> visitor) {
		if (order.compare(lower,upper)>0) throw new IllegalArgumentException("Reversed key range");
		visit(seek(lower),seek(upper),visitor);
	}

	/** Visits a valid half-open positional range in key order. */
	protected abstract void visit(long start,long end,BiConsumer<? super K,? super V> visitor);
}
