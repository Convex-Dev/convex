package convex.lattice;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.ImmutableCursor;

/**
 * Experimental local history. The entire stored value is a vector of immutable
 * values in append order. Equal values at different positions are distinct
 * events. Keep this vector outside the state being captured so each entry
 * shares unchanged data without embedding earlier history.
 *
 * <p>Appends to one working cursor are atomic. A fork uses the default
 * reconciliation policy: concurrent changes on both sides conflict. There
 * is no incoming merge or automatic retention policy.</p>
 *
 * @param <V> Value at the boundary being recorded
 */
public final class History<V extends ACell> extends ALatticeComponent<AVector<V>> {

	/** Bind an existing vector location, initially empty for a new history. */
	public History(AForkableCursor<AVector<V>> cursor) {
		super(cursor);
	}

	/** Create an empty, independent history. */
	public static <V extends ACell> History<V> create() {
		return new History<>(Cursors.root(Vectors.empty()));
	}

	/** Number of recorded versions. */
	public long size() { return value().count(); }

	/** Append a value, including nil, and return its zero-based position. */
	public long append(V value) {
		// Only the successful update knows the position under contention.
		return cursor().getAndUpdate(versions -> versions.append(value)).count();
	}

	/**
	 * Read the source's working value once, then append it. A missing source
	 * fails before the append. Capture requests no sync, signature or persistence
	 * from the source. The destination's usual write policy applies.
	 * For a single atomic boundary, bind both components to the same transaction draft.
	 *
	 * @return Zero-based position in this history
	 */
	public long capture(ALatticeComponent<? extends V> source) {
		return append(source.value());
	}

	/**
	 * A fixed cursor for one version, suitable for {@code component.rebind(history.at(i))}.
	 * @throws IndexOutOfBoundsException if the position does not exist
	 */
	public ImmutableCursor<V> at(long position) {
		return Cursors.immutable(value().get(position));
	}

	/**
	 * A read-only history of the first {@code length} versions. For a version
	 * at position i, {@code prefix(i)} is the history immediately before its append.
	 * @throws IndexOutOfBoundsException if the length is negative or exceeds the size
	 */
	public History<V> prefix(long length) {
		AVector<V> prefix=value().slice(0,length);
		if (prefix==null) throw new IndexOutOfBoundsException("History length: "+length);
		return rebind(Cursors.immutable(prefix));
	}

	@Override public History<V> rebind(AForkableCursor<AVector<V>> cursor) {
		return new History<>(cursor);
	}

	@Override public History<V> snapshot() { return rebind(storage.snapshot()); }

	@Override public History<V> fork() { return rebind(storage.fork()); }
}
