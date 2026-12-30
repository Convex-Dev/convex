package convex.core.data;

import java.util.Collections;
import java.util.Comparator;
import java.util.ListIterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import convex.core.exceptions.InvalidDataException;
import convex.core.util.Utils;

/**
 * Persistent ordered tree with one association per comparator-equivalent key.
 * The tree holds a stable comparator supplied by the application. Its stored
 * data consists entirely of cells. Implementations may use different layouts.
 *
 * @param <K> Type of keys
 * @param <V> Type of matching values
 */
public abstract class AOrderedTree<K extends ACell,V extends ACell>
		implements IOrderedIndex<K,V>, ISingleIndex<K,V>, IUniqueIndex<K,V>, IValidated,
			Iterable<MapEntry<K,V>> {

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

	/** Iterates over this snapshot's entries in key order. */
	@Override
	public ListIterator<MapEntry<K,V>> iterator() { return listIterator(0); }

	/** Starts a scan at a zero-based position. */
	public ListIterator<MapEntry<K,V>> iterator(long start) { return listIterator(start); }

	/** Starts a bidirectional scan before the first entry. */
	public ListIterator<MapEntry<K,V>> listIterator() { return listIterator(0); }

	/**
	 * Read-only iterator positioned before the entry at start. Use count()
	 * to scan backwards from the end. Positions are long. As for vectors,
	 * nextIndex() and previousIndex() reject results outside Java's int range.
	 *
	 * @throws IndexOutOfBoundsException if start is outside [0,count()]
	 */
	public ListIterator<MapEntry<K,V>> listIterator(long start) {
		return new EntryIterator(start);
	}

	/** Shares positioning and immutable iterator semantics across tree layouts. */
	protected class EntryIterator implements ListIterator<MapEntry<K,V>> {
		private final long end=count();
		private long position;

		protected EntryIterator(long start) {
			if (start<0 || start>end) throw new IndexOutOfBoundsException(start);
			position=start;
		}

		/** Reads a valid position. Override to retain a traversal path across reads. */
		protected MapEntry<K,V> read(long index) { return entryAt(index); }

		@Override public boolean hasNext() { return position<end; }
		@Override public boolean hasPrevious() { return position>0; }
		@Override public int nextIndex() { return Utils.checkedInt(position); }
		@Override public int previousIndex() { return Utils.checkedInt(position-1); }

		@Override public MapEntry<K,V> next() {
			if (!hasNext()) throw new NoSuchElementException();
			var entry=read(position);
			position++;
			return entry;
		}

		@Override public MapEntry<K,V> previous() {
			if (!hasPrevious()) throw new NoSuchElementException();
			var entry=read(position-1);
			position--;
			return entry;
		}

		@Override public void remove() { throw new UnsupportedOperationException(); }
		@Override public void set(MapEntry<K,V> entry) { throw new UnsupportedOperationException(); }
		@Override public void add(MapEntry<K,V> entry) { throw new UnsupportedOperationException(); }
	}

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

	/** Visit all changed slots in key order. See {@link #visitDifferences(AOrderedTree,AOrderedTree,BiConsumer)}. */
	public final void visitDifferences(AOrderedTree<K,V> after,BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor) {
		visitDifferences(after,null,visitor);
	}

	/**
	 * Visit each changed slot once, in key order. All trees must use the same
	 * ordering. A non-null selection restricts visits to its keys, ignoring
	 * its values. Compare whole stored entries, including a change of key
	 * representative within a comparator equivalence class. A null entry
	 * means absence, distinct from a present entry holding nil. Exceptions
	 * from the visitor propagate without retry.
	 */
	public void visitDifferences(AOrderedTree<K,V> after,AOrderedTree<K,?> selection,
			BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor) {
		if (this==after) return;
		if (selection!=null) {
			for (var slot:selection) {
				var a=getEntry(slot.getKey());
				var b=after.getEntry(slot.getKey());
				if (!Objects.equals(a,b)) visitor.accept(a,b);
			}
			return;
		}
		var left=iterator();
		var right=after.iterator();
		var a=left.hasNext() ? left.next() : null;
		var b=right.hasNext() ? right.next() : null;
		while (a!=null || b!=null) {
			int cmp=a==null ? 1 : b==null ? -1 : order.compare(a.getKey(),b.getKey());
			if (cmp!=0 || !a.equals(b)) visitor.accept(cmp>0 ? null : a,cmp<0 ? null : b);
			if (cmp<=0) a=left.hasNext() ? left.next() : null;
			if (cmp>=0) b=right.hasNext() ? right.next() : null;
		}
	}

	/** Visits all entries in key order. */
	public void forEach(BiConsumer<? super K,? super V> visitor) {
		visit(0,count(),visitor);
	}

	/**
	 * Visits positions [start,end) in key order without constructing a slice.
	 * @throws IndexOutOfBoundsException if the range is reversed or outside [0,count()]
	 */
	public void forEach(long start,long end,BiConsumer<? super K,? super V> visitor) {
		Objects.checkFromToIndex(start,end,count());
		visit(start,end,visitor);
	}

	@Override
	public void forEachRange(K lower, K upper, BiConsumer<? super K,? super V> visitor) {
		if (order.compare(lower,upper)>0) throw new IllegalArgumentException("Reversed key range");
		visit(seek(lower),seek(upper),visitor);
	}

	/** Visits a valid half-open positional range in key order. */
	protected void visit(long start,long end,BiConsumer<? super K,? super V> visitor) {
		if (start==end) return;
		var entries=iterator(start);
		for (long i=start;i<end;i++) {
			var entry=entries.next();
			visitor.accept(entry.getKey(),entry.getValue());
		}
	}
}
