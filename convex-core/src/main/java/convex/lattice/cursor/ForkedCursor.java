package convex.lattice.cursor;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.store.Persister;
import convex.lattice.Watch;

/**
 * Independent working storage which publishes into a destination by a three-way
 * merge of the value both last agreed on, the working value and the destination's
 * value (see {@link #reconcile}).
 *
 * <p>Sync updates the destination atomically while holding the claim on the whole
 * working root. Working writes are ordered around sync; reads never wait. Failed
 * reconciliation or destination preparation leaves the working value and
 * baseline unchanged. Successful publication requires no further merge.</p>
 *
 * <p>The destination has the same value type as the fork. Compose a cursor view,
 * such as {@link SignedCursor}, for representation changes or write policy.
 * Sync stops at that destination and never publishes it further.</p>
 *
 * <p>Merge and destination write functions must not mutate or sync this fork,
 * or wait for another operation on it.</p>
 *
 * @param <V> Working and destination value type
 */
public final class ForkedCursor<V extends ACell> extends AForkableCursor<V> {

	private final ACursor<V> destination;
	private final Root<V> working;
	/** Last reconciled destination value or MISSING. Only sync changes presence. */
	private final AtomicReference<Object> baseline;

	private ForkedCursor(ACursor<V> destination) {
		this.destination=Objects.requireNonNull(destination,"Destination must not be null");
		// A fork can prepare a new entry; no destination state is created here.
		Object initial=destination.readValue();
		this.baseline=new AtomicReference<>(initial);
		this.working=new Root<>(CursorValues.orNull(initial));
	}

	/**
	 * Creates an independent working copy of the destination.
	 * @param <V> Value type
	 * @param destination Cursor the copy publishes into
	 * @return Working copy initialised from the destination
	 */
	public static <V extends ACell> ForkedCursor<V> create(ACursor<V> destination) {
		return new ForkedCursor<>(destination);
	}

	/**
	 * Reconciles and publishes through one atomic destination update. Its cursor
	 * handles CAS retries and any signing or stamping. Concurrent working writes
	 * wait until publication and adoption of the result are complete. Each retry
	 * uses the same baseline and working value with the latest destination.
	 * A fork started at an absent entry can create it. If an existing entry
	 * was removed, a changed fork cannot recreate it by syncing.
	 * @param merge Total reconciliation of base, working and destination values (see
	 *        {@link ThreeWayMerge}); must be retry-safe and must not mutate either cursor
	 * @return Published value, or null for nil or an entry left absent
	 * @throws MissingValueException If a changed fork lost its lazy entry before publication
	 */
	@Override
	public V reconcile(ThreeWayMerge<V> merge) {
		Objects.requireNonNull(merge,"Merge function must not be null");
		try (Claim claim=working.claim()) {
			Object installed=destination.updateLocation(new Publication<>(baseline.get(),working.get(),merge),true);
			V published=CursorValues.orNull(installed);
			// The destination's cells, even where they only equal the working value: they
			// may be persisted, and one copy is then held, not two.
			working.set(published);
			baseline.set(installed);
			return published;
		}
	}

	/**
	 * Persists the working value as any cursor does, then the reconciled baseline,
	 * so the fork keeps no copy the persister has made redundant. Saving the destination,
	 * as a host sync does, leaves this fork's cells as they were, so a long-lived fork
	 * needs this to release memory.
	 * This takes no claim, so it never waits for a transaction. The baseline is replaced
	 * only if no sync has moved it meanwhile; a moved baseline waits for the next persist.
	 */
	@Override
	public V persist(Persister persister) throws IOException {
		V persisted=working.persist(persister);
		V previous=CursorValues.orNull(baseline.get());
		if (previous!=null) baseline.compareAndSet(previous,persister.persist(previous));
		return persisted;
	}

	// ===== Working storage =====

	@Override Watch onChange(BiConsumer<Object,Object> callback) {
		return working.onChange(callback);
	}

	/** The working root already shares the fork's claim and has no destination. */
	@Override
	public AForkableCursor<V> workingView() {
		return working;
	}

	@Override
	protected Claim claim() {
		return working.claim();
	}

	/** Reads the working value without waiting; a read during sync sees the value from before it. */
	@Override
	public V get() {
		return working.get();
	}

	@Override
	public void set(V newValue) {
		working.set(newValue);
	}

	@Override
	public V getAndSet(V newValue) {
		return working.getAndSet(newValue);
	}

	@Override
	public boolean compareAndSet(V expected,V newValue) {
		return working.compareAndSet(expected,newValue);
	}

	@Override
	public V getAndUpdate(UnaryOperator<V> updateFunction) {
		return working.getAndUpdate(updateFunction);
	}

	@Override
	public V updateAndGet(UnaryOperator<V> updateFunction) {
		return working.updateAndGet(updateFunction);
	}

	@Override
	public V getAndAccumulate(V x,BinaryOperator<V> accumulatorFunction) {
		return working.getAndAccumulate(x,accumulatorFunction);
	}

	@Override
	public V accumulateAndGet(V x,BinaryOperator<V> accumulatorFunction) {
		return working.accumulateAndGet(x,accumulatorFunction);
	}
}
