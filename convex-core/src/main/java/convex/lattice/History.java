package convex.lattice;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.ToLongFunction;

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
	private final ToLongFunction<? super V> order;

	/** Bind an existing vector location, initially empty for a new history. */
	public History(AForkableCursor<AVector<V>> cursor) {
		this(cursor,null);
	}

	/**
	 * Bind a vector with an optional timestamp reader, such as {@link TimestampOrder}.
	 * The reader must be pure and stable and reject invalid entries by throwing.
	 * Binding does not read the vector.
	 * All writers must maintain the same order. Use {@link #validateOrder()}
	 * once when admitting an existing vector of unknown order.
	 */
	public History(AForkableCursor<AVector<V>> cursor,ToLongFunction<? super V> order) {
		super(cursor);
		this.order=order;
	}

	/** Create an empty, independent history. */
	public static <V extends ACell> History<V> create() {
		return new History<>(Cursors.root(Vectors.empty()));
	}

	/** Create an empty history requiring non-decreasing timestamps. */
	public static <V extends ACell> History<V> create(ToLongFunction<V> order) {
		return new History<>(Cursors.root(Vectors.empty()),Objects.requireNonNull(order));
	}

	/** Number of recorded versions. */
	public long size() { return value().count(); }

	/**
	 * Append a value and return its zero-based position. Unordered histories
	 * accept any value, including nil. Ordered histories retain ties in append order.
	 * @throws IllegalArgumentException for an invalid or decreasing timestamp
	 */
	public long append(V value) {
		// Only the successful update knows the position under contention.
		if (order==null) return cursor().getAndUpdate(versions -> versions.append(value)).count();
		long time=order.applyAsLong(value);
		return cursor().getAndUpdate(versions -> {
			// A competing append can change the tail on every retry.
			if (!versions.isEmpty()) checkOrder(order.applyAsLong(versions.get(versions.count()-1)),time);
			return versions.append(value);
		}).count();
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
	 * Bind typed children on demand over one read-only snapshot of the history.
	 * Later appends are invisible. For example, {@code history.versions(document::rebind)}.
	 */
	public <C extends ALatticeComponent<?>> AVectorComponent<V,C> versions(Function<AForkableCursor<V>,C> factory) {
		return new VectorComponent<>(Cursors.immutable(value()),factory);
	}

	private ToLongFunction<? super V> requireOrder() {
		if (order==null) throw new IllegalStateException("History has no timestamp order");
		return order;
	}

	private static void checkOrder(long previous,long next) {
		if (next<previous) throw new IllegalArgumentException("History timestamps must be non-decreasing");
	}

	/**
	 * Check every timestamp in one snapshot against the configured order.
	 * @throws IllegalArgumentException for an invalid or decreasing timestamp
	 * @throws IllegalStateException if no order was configured
	 */
	public void validateOrder() {
		var reader=requireOrder();
		long previous=Long.MIN_VALUE;
		for (V version:value()) {
			long next=reader.applyAsLong(version);
			checkOrder(previous,next);
			previous=next;
		}
	}

	/**
	 * The last version at or before the given time, or a fixed absent cursor.
	 * @throws IllegalStateException if no order was configured
	 */
	public ImmutableCursor<V> asOf(long time) {
		return asOf(time,requireOrder());
	}

	/**
	 * Search one snapshot using an explicit timestamp reader. The vector must
	 * already be ordered by this reader. The search probes only logarithmically
	 * many entries and does not change the policy for future appends.
	 * @return A fixed cursor at the last qualifying append, absent if none qualify
	 */
	public ImmutableCursor<V> asOf(long time,ToLongFunction<? super V> reader) {
		Objects.requireNonNull(reader);
		AVector<V> versions=value();
		long end=upperBound(versions,time,reader);
		return end==0?Cursors.absent():Cursors.immutable(versions.get(end-1));
	}

	/**
	 * A fixed history through the last append at or before the given time,
	 * empty if none qualify. Both the cutoff and the prefix use one snapshot.
	 * @throws IllegalStateException if no order was configured
	 */
	public History<V> prefixAsOf(long time) {
		var reader=requireOrder();
		AVector<V> versions=value();
		return rebind(Cursors.immutable(versions.slice(0,upperBound(versions,time,reader))));
	}

	private static <V extends ACell> long upperBound(AVector<V> versions,long time,ToLongFunction<? super V> reader) {
		// Upper bound includes every tie and works even at Long.MAX_VALUE.
		long low=0, high=versions.count();
		while (low<high) {
			long mid=low+((high-low)>>>1);
			if (reader.applyAsLong(versions.get(mid))<=time) low=mid+1;
			else high=mid;
		}
		return low;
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
		return new History<>(cursor,order);
	}

	@Override public History<V> snapshot() { return rebind(storage.snapshot()); }

	@Override public History<V> fork() { return rebind(storage.fork()); }
}
