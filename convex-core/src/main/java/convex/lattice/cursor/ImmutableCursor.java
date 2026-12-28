package convex.lattice.cursor;

import convex.core.data.ACell;

/**
 * A fixed location, obtained from {@link ACursor#snapshot()} or
 * {@link Cursors#immutable(ACell)}. Shares the immutable cell directly.
 * A fork can edit an independent working copy but cannot publish back.
 *
 * @param <V> Value type
 */
public final class ImmutableCursor<V extends ACell> extends ReadOnlyCursor<V> {

	// The same representation as readValue(): a cell, nil, or MISSING.
	private final Object value;

	ImmutableCursor(Object value) {
		this.value=value;
	}

	@Override protected Object readValue() { return value; }
	@Override public V get() { return CursorValues.require(value); }
	@Override public ImmutableCursor<V> snapshot() { return this; }

	// There is no live source to claim for an exclusive transaction.
	@Override protected Claim claim() { throw new ReadOnlyCursorException(); }
}
