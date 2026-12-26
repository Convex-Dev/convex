package convex.lattice.cursor;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.lattice.Watch;

/**
 * A read-only view, a computation, or a fixed {@link ImmutableCursor}.
 * Every write is refused with {@link ReadOnlyCursorException} before an edit
 * function runs, even for an unchanged value. Persisting is a write too.
 * Paths, defaults and transformed views over this cursor write through it, so they
 * are read-only as well. A fork is ordinary writable working storage: its sync
 * publishes through this view and is refused, leaving the fork's edits in place.
 * Syncing this view itself is refused too, since it can publish nothing: a component
 * bound to it fails rather than appearing to publish its source. Paths and views over
 * it keep the ordinary sync, which only reads.
 *
 * @param <V> Value type
 */
public abstract sealed class ReadOnlyCursor<V extends ACell> extends AForkableCursor<V>
		permits ReadOnlyCursor.Live, ReadOnlyCursor.Computed, ImmutableCursor {

	ReadOnlyCursor() {}

	/**
	 * Read a present value on demand, e.g. an expensive export of an immutable
	 * view. Each read calls the supplier. Only a supplier over fixed inputs
	 * gives a stable value. Calling snapshot() evaluates it once.
	 */
	public static <V extends ACell> ReadOnlyCursor<V> computed(Supplier<V> read) {
		return new Computed<>(read);
	}

	static final class Computed<V extends ACell> extends ReadOnlyCursor<V> {
		private final Supplier<V> read;
		Computed(Supplier<V> read) { this.read=Objects.requireNonNull(read); }
		@Override public V get() { return read.get(); }
		@Override protected Claim claim() { throw new ReadOnlyCursorException(); }
	}

	static final class Live<V extends ACell> extends ReadOnlyCursor<V> {
		private final AForkableCursor<V> source;

		Live(AForkableCursor<V> source) {
			this.source=Objects.requireNonNull(source);
		}

		@Override public V get() { return source.get(); }
		@Override protected Object readValue() { return source.readValue(); }
		@Override Watch onChange(BiConsumer<Object,Object> callback) { return source.onChange(callback); }
		@Override protected Claim claim() { return source.claim(); }
	}

	@Override public final boolean isReadOnly() { return true; }
	@Override public AForkableCursor<V> readOnly() { return this; }

	@Override public V getAndSet(V newValue) { throw new ReadOnlyCursorException(); }
	@Override public boolean compareAndSet(V expected,V newValue) { throw new ReadOnlyCursorException(); }
	@Override public void set(V newValue) { throw new ReadOnlyCursorException(); }
	@Override public V getAndUpdate(UnaryOperator<V> updateFunction) { throw new ReadOnlyCursorException(); }
	@Override public V updateAndGet(UnaryOperator<V> updateFunction) { throw new ReadOnlyCursorException(); }
	@Override public V getAndAccumulate(V x,BinaryOperator<V> accumulatorFunction) { throw new ReadOnlyCursorException(); }
	@Override public V accumulateAndGet(V x,BinaryOperator<V> accumulatorFunction) { throw new ReadOnlyCursorException(); }
	@Override public V reconcile(ThreeWayMerge<V> merge) { throw new ReadOnlyCursorException(); }
}
