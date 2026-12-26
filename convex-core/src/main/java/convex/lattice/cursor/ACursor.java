package convex.lattice.cursor;

import java.io.IOException;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.exceptions.StoreException;
import convex.core.lang.RT;
import convex.core.store.Persister;
import convex.lattice.Watch;

/**
 * Atomic access to one immutable CVM value. Paths address existing entries.
 * Components supply the policies for creating missing storage, signing,
 * stamping and reconciling changes. See {@link Transactions} for atomic
 * operations on a private draft.
 *
 * @param <V> Value type
 */
public abstract class ACursor<V extends ACell> {

	/** Internal absence marker. Never a CVM value and never written to storage. */
	protected static final Object MISSING=new Object();

	/**
	 * Whether this binding rules out writes. A live read-only view can still
	 * change through its source. A false result does not guarantee that a
	 * particular operation will succeed.
	 */
	public boolean isReadOnly() { return false; }

	/**
	 * Reads one snapshot, returning a cell (including nil) or {@link #MISSING}.
	 * Roots and total views always hold a value. Partial views override this hook
	 * and preserve source absence without throwing or allocating a result wrapper.
	 */
	protected Object readValue() { return get(); }

	/** Both arguments use readValue's representation, including MISSING. */
	Watch onChange(BiConsumer<Object,Object> callback) {
		throw new UnsupportedOperationException("No observable working root for "+getClass().getSimpleName());
	}

	/**
	 * Captures this location in one read. Preserves absence and stored nil
	 * separately. The result holds only the observed value, with no link to
	 * the source cursor or its publication boundary.
	 *
	 * @return A fixed, read-only cursor
	 */
	public ImmutableCursor<V> snapshot() {
		// Checking exists() and then get() could observe different versions.
		return new ImmutableCursor<>(readValue());
	}

	/** Whether this location holds a value, including nil. Unresolvable paths are absent. */
	public boolean exists() { return readValue()!=MISSING; }

	/**
	 * Returns the value, or the supplied fallback for an absent location. A stored
	 * nil stays nil. Unresolvable paths use the fallback. Presence and value come from
	 * one snapshot; expected absence does not construct an exception.
	 */
	@SuppressWarnings("unchecked")
	public V getOrDefault(V notFound) {
		Object value=readValue();
		return value==MISSING?notFound:(V)value;
	}

	/** Reads a nested path from one snapshot, with an explicit fallback for absence. */
	public ACell getOrDefault(ACell notFound,ACell... path) {
		Object value=CursorValues.at(readValue(),path);
		return value==MISSING?notFound:(ACell)value;
	}

	// ===== Exclusive transactions =====

	/**
	 * Reserves the nearest {@link BoundaryCursor} or, if none intervenes,
	 * the root holding this value. Paths and transforms forward the request
	 * to their source. Other threads must wait before claiming the same
	 * boundary or changing the value through it. Writes that bypass the
	 * boundary can still change the underlying state.
	 *
	 * <p>The owning thread may claim the boundary again. The reservation
	 * lasts until that thread closes its outermost claim.</p>
	 *
	 * @return The claim, to be closed by the calling thread
	 */
	protected Claim claim() {
		throw new UnsupportedOperationException(getClass().getSimpleName()+" has no root to claim");
	}

	// ===== Reads =====

	/**
	 * Returns the current value at this cursor location.
	 *
	 * <p>The returned value reflects all prior writes to this cursor.
	 * For path cursors, returns the value at the path within the parent.</p>
	 *
	 * @return Current value (may be null when nil is stored)
	 * @throws MissingValueException If the location is absent
	 */
	public abstract V get();

	/**
	 * Returns a value at a nested path within this cursor's value.
	 *
	 * <p>Does not create a path cursor;
	 * use {@link #path(ACell...)} for that.</p>
	 * <p>The nested value may have a different type from this cursor's value.
	 * Callers must explicitly cast or validate it when a narrower type is required.</p>
	 *
	 * @param path Keys to navigate through nested data structures
	 * @return Value at the path, including a stored nil
	 * @throws MissingValueException If the path is absent
	 */
	public ACell get(ACell... path) {
		return CursorValues.require(CursorValues.at(readValue(),path));
	}

	/**
	 * Returns a value at a nested path within this cursor's value.
	 *
	 * <p>Convenience overload that accepts Java objects (converted via {@link RT#cvm}).</p>
	 * <p>The nested value may have a different type from this cursor's value.
	 * Callers must explicitly cast or validate it when a narrower type is required.</p>
	 *
	 * @param path Keys to navigate through nested data structures
	 * @return Value at the path, including a stored nil
	 * @throws MissingValueException If the path is absent
	 */
	public ACell get(Object... path) {
		ACell[] keys=new ACell[path.length];
		for (int i=0; i<path.length; i++) keys[i]=RT.cvm(path[i]);
		return get(keys);
	}

	// ===== Writes =====

	/**
	 * Atomically associates a value at a single key within this cursor's value.
	 *
	 * <p>The current value must be an existing container.</p>
	 *
	 * @param key Key to write at
	 * @param value Value to associate
	 * @throws convex.lattice.PathWriteException If the container is absent or cannot hold the key
	 */
	@SuppressWarnings("unchecked")
	public void assoc(ACell key, ACell value) {
		getAndUpdate(bv -> (V) PathCursor.assocExisting(bv, value, key));
	}

	/**
	 * Atomically associates a value at a nested path within this cursor's value.
	 *
	 * <p>All intermediate containers must already exist. Components which need to
	 * create them can supply an explicit update function or a {@link ProjectionCursor}.</p>
	 *
	 * @param value Value to set at the end of the path
	 * @param keys Path of keys to navigate
	 * @throws convex.lattice.PathWriteException If a container is absent or cannot hold its key
	 */
	@SuppressWarnings("unchecked")
	public void assocIn(ACell value, ACell... keys) {
		getAndUpdate(bv -> (V) PathCursor.assocExisting(bv, value, keys));
	}

	/**
	 * Atomically sets the cursor to the new value and returns the old value.
	 * Uses the same replacement rule as {@link #set(ACell)}.
	 *
	 * @param newValue New value to set
	 * @return Previous value before the update
	 */
	public abstract V getAndSet(V newValue);

	/**
	 * Tests whether a CAS matches or an update can keep its input. A view may
	 * match by value if reads can produce fresh objects. Paths inherit the rule
	 * for any cells reached through their source.
	 */
	protected boolean matches(ACell actual,ACell expected) {
		return actual==expected;
	}

	/**
	 * Atomically writes {@code newValue} if the current value matches {@code expected}.
	 * Roots, forks and paths into them compare the reference by {@code ==}.
	 * Persistence may replace that reference while preserving its value.
	 * Computed views and paths through them compare by CVM value by default.
	 * For a caller-defined condition use {@link #updateAndGet}.
	 *
	 * @param expected Expected value at this location
	 * @param newValue Value to write
	 * @return Whether the comparison matched
	 * @throws ReadOnlyCursorException If this cursor is read-only
	 * @throws convex.lattice.PathWriteException If this cursor has nowhere to write
	 */
	public boolean compareAndSet(V expected, V newValue) {
		V before=getAndUpdate(current -> matches(current,expected)?newValue:current);
		return matches(before,expected);
	}

	/**
	 * Atomically sets the cursor to the supplied value. Roots, forks and paths
	 * into their storage install a distinct reference even when it is equal.
	 * Computed views may keep an equal value to avoid repeating a write.
	 *
	 * <p>The write is immediately visible to subsequent reads. For concurrent
	 * updates where you need to read-modify-write, use {@link #updateAndGet}
	 * or {@link #compareAndSet} instead.</p>
	 *
	 * @param newValue New value to set (may be null)
	 */
	public abstract void set(V newValue);

	/**
	 * Sets the cursor value after converting from a Java object.
	 *
	 * <p>If the object is already an {@link ACell}, it's used directly.
	 * Otherwise, it's converted via {@link RT#cvm(Object)}.</p>
	 *
	 * @param o Value to convert and set
	 */
	@SuppressWarnings("unchecked")
	public void set(Object o) {
		if (o instanceof ACell cell) {
			set((V)cell);
		} else {
			set(RT.cvm(o));
		}
	}

	/**
	 * Atomically updates the value and returns the value seen by the successful
	 * attempt. The same callback rules apply as for {@link #updateAndGet}.
	 *
	 * @param updateFunction Function to compute new value from current value
	 * @return Value before the update was applied
	 */
	public abstract V getAndUpdate(UnaryOperator<V> updateFunction);

	/**
	 * Atomically updates the value and returns the result at this location.
	 *
	 * <p>The caller can test a condition and compute a replacement in one function.
	 * Return the input to leave it unchanged. Storage installs a distinct result
	 * even when equal. Transformed views can retain an equal value.
	 * The function may run again on a fresh snapshot, including after persistence,
	 * so it should be side-effect free. An absent value is passed as null.</p>
	 *
	 * @param updateFunction Function to compute new value from current value
	 * @return Value after the update was applied
	 */
	public abstract V updateAndGet(UnaryOperator<V> updateFunction);

	/** An internal atomic update that can distinguish an absent location from stored nil. */
	@FunctionalInterface
	interface LocationUpdate<T extends ACell> extends UnaryOperator<T> {
		/** The input is a cell, nil or MISSING. Returning nil for MISSING leaves it absent. */
		T at(Object location);
		@Override default T apply(T value) { return at(value); }
	}

	/**
	 * Publish through this cursor. A fork needs the installed value (or MISSING)
	 * to adopt as its baseline. Transactions discard it and can skip projecting
	 * the result back through the views.
	 */
	Object updateLocation(LocationUpdate<V> edit,boolean readBack) {
		V installed=updateAndGet(edit);
		return readBack?installed:null;
	}

	/**
	 * Atomically updates the value using the given function.
	 *
	 * <p>Equivalent to {@link #getAndUpdate} but discards the return value.</p>
	 *
	 * @param updateFunction Function to compute new value from current value
	 */
	public void update(UnaryOperator<V> updateFunction) {
		getAndUpdate(updateFunction);
	}

	/**
	 * Atomically accumulates a value and returns the old value.
	 *
	 * @param x Value to accumulate
	 * @param accumulatorFunction Function combining current value with x
	 * @return Value before accumulation
	 */
	public abstract V getAndAccumulate(V x, BinaryOperator<V> accumulatorFunction);

	/**
	 * Atomically accumulates a value and returns the new value.
	 *
	 * @param x Value to accumulate
	 * @param accumulatorFunction Function combining current value with x
	 * @return Value after accumulation
	 */
	public abstract V accumulateAndGet(V x, BinaryOperator<V> accumulatorFunction);

	// ===== Persistence =====

	/** Persisting is worth repeating for an edit that lands, but must not chase writes that never pause. */
	static final int PERSIST_ATTEMPTS=3;

	/**
	 * Replaces the value this cursor holds with the equal value the persister returns,
	 * in one atomic update, so the cells it has stored need not stay in memory. An
	 * edit landing meanwhile makes the update repeat on the edited value, which is
	 * harmless: cells already stored are found, not written again. After three attempts
	 * the cursor keeps the value as it stands, so writes that never pause cannot hold
	 * this up, and a later persist switches what is then held. The cursor knows no
	 * store. Only a cursor that holds a value switches: a {@link Root} and a fork do.
	 * A view holds no value of its own: it persists the value at its own place, and the
	 * cursor holding that value switches to the persisted cells there and nowhere else.
	 *
	 * @param persister Writes cells and returns the equal, persisted value
	 * @return Value now held: persisted unless the attempts ran out; null if the cursor holds none
	 * @throws IOException If the persister fails
	 */
	public V persist(Persister persister) throws IOException {
		int[] attempts={0};
		try {
			return updateAndGet(value -> (attempts[0]++<PERSIST_ATTEMPTS)?persistValue(persister,value):value);
		} catch (StoreException e) {
			if (e.getCause() instanceof IOException cause) throw cause;
			throw e;
		}
	}

	private static <V extends ACell> V persistValue(Persister persister,V value) {
		if (value==null) return null;
		try {
			return persister.persist(value);
		} catch (IOException e) {
			throw new StoreException("Unable to persist cursor value",e);
		}
	}

	@Override
	public String toString() {
		V v=get();
		if (v==null) return "nil";
		return v.toString();
	}

	// ===== Navigation =====

	/**
	 * Creates a cursor navigating into a nested location within this cursor.
	 *
	 * <p>Reading from the path cursor returns the nested value; writing to it
	 * atomically updates this cursor's entire value with the nested change. A write
	 * where the location does not exist fails; components supply any construction logic.</p>
	 *
	 * @param <T> Type of value at the path
	 * @param path Keys to navigate through nested data structures
	 * @return A cursor positioned at the nested path
	 */
	public abstract <T extends ACell> ACursor<T> path(ACell... path);

}
