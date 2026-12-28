package convex.lattice;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.DefaultCursor;
import convex.lattice.cursor.StampedCursor;
import convex.lattice.generic.LWWLattice;

/**
 * Base for a component whose whole value is one timestamped record. The standard
 * formats use a hash map or an index with a {@code :timestamp} integer in the
 * 64-bit range, merged whole by last write wins, as
 * <a href="https://docs.convex.world/docs/cad/lattice_apps">CAD045</a> specifies.
 * Subclasses add the record's domain operations over {@link #cursor()}.
 *
 * <p>By default changed edits through {@link #cursor()} stamp the record from the clock;
 * edits that change nothing keep its timestamp, and leave absent storage absent. An
 * absent record reads as the empty record given at construction. Clearing the record
 * to null removes it locally but is not replicated; a stamped empty record is.</p>
 *
 * <p>Supply a {@link TimestampOrder} for other record layouts. Use
 * {@link #draft} for a child whose private edits should stamp only at publication.</p>
 *
 * @param <V> Complete record type
 */
public abstract class ATimestampedComponent<V extends ACell> extends ALatticeComponent<V> {

	public static final Keyword TIMESTAMP=LWWLattice.KEY_TIMESTAMP;

	private static final TimestampOrder<AHashMap<Keyword,ACell>> MAP=
		new TimestampOrder<>(record -> record.get(TIMESTAMP));
	private static final TimestampOrder<Index<Keyword,ACell>> INDEX=
		new TimestampOrder<>(record -> record.get(TIMESTAMP));

	private final TimestampOrder<V> order;
	private final AForkableCursor<V> unstamped;
	private final AForkableCursor<V> edits;

	/**
	 * Binds the record's storage, stamping its edits from the clock.
	 *
	 * @param storage Storage of the record, bound as this component's own
	 * @param empty The record read while the storage is absent, an empty hash map or index,
	 *        which also sets which of the two this component's records are
	 * @param clock Supplies the {@code :timestamp} for each changed edit
	 */
	protected ATimestampedComponent(AForkableCursor<V> storage,V empty,Supplier<CVMLong> clock) {
		this(storage,empty,standard(empty),clock,ATimestampedComponent::stampMap);
	}

	@SuppressWarnings("unchecked")
	private static <V extends ACell> TimestampOrder<V> standard(V empty) {
		if (empty instanceof AHashMap) return (TimestampOrder<V>)MAP;
		if (empty instanceof Index) return (TimestampOrder<V>)INDEX;
		throw new IllegalArgumentException("A standard timestamped record is a hash map or an index");
	}

	// The standard constructor has checked the record type before installing this writer.
	@SuppressWarnings("unchecked")
	private static <R extends ACell> R stampMap(R record,CVMLong time) {
		return (R)stamp((AMap<Keyword,ACell>)record,time);
	}

	/** Binds a live record whose domain operations already supply the timestamp. */
	protected ATimestampedComponent(AForkableCursor<V> storage,V empty,TimestampOrder<V> order) {
		this(storage,empty,order,order::requireTimestamp);
	}

	/** Stamps changed live records using the supplied clock and application writer. */
	protected ATimestampedComponent(AForkableCursor<V> storage,V empty,TimestampOrder<V> order,
			Supplier<CVMLong> clock,BiFunction<V,CVMLong,V> stamp) {
		this(storage,empty,order,stamping(order,clock,stamp));
	}

	private ATimestampedComponent(AForkableCursor<V> storage,V empty,TimestampOrder<V> order,UnaryOperator<V> prepare) {
		super(storage);
		this.order=Objects.requireNonNull(order);
		unstamped=empty==null?storage:DefaultCursor.create(storage,empty);
		edits=StampedCursor.create(unstamped,prepare);
	}

	/** The stamped editing view of the record; an absent record reads as the empty record. */
	@Override
	protected AForkableCursor<V> cursor() {
		return edits;
	}

	/**
	 * Keeps the newer of the held record and a received one by timestamp, and
	 * the held one on a tie, without reading the clock or re-stamping. A held record
	 * without a timestamp, such as the empty one, gives way to any received record. A
	 * value that is not a record of this component's kind, or that has no timestamp in
	 * the 64-bit range, changes nothing.
	 */
	@SuppressWarnings("unchecked")
	@Override
	public V merge(ACell incoming) {
		V record=(V)incoming;
		return unstamped.updateAndGet(own -> order.merge(own,record));
	}

	/**
	 * Accepts a complete record at this level only. A delivery below the record changes
	 * nothing: part of a record carries no timestamp to order it by.
	 */
	@Override
	public V mergeAt(ACell incoming,ACell... path) {
		return path.length==0?merge(incoming):unstamped.getOrDefault(null);
	}

	/**
	 * Returns the record with its {@code :timestamp} set to the given time.
	 *
	 * @param <R> Record type
	 * @param record Record to stamp
	 * @param time Timestamp to set
	 * @return The stamped record
	 */
	@SuppressWarnings("unchecked")
	public static <R extends AMap<Keyword,ACell>> R stamp(R record,CVMLong time) {
		return (R)record.assoc(TIMESTAMP,Objects.requireNonNull(time,"Timestamp must not be null"));
	}

	/** The merge of hash-map records, for boundaries that hold such records, such as an owner's signed slot. */
	public static ALattice<AHashMap<Keyword,ACell>> lattice() {
		return MAP;
	}

	/** Standard hash-map records with the timestamp directly in the map. */
	public static TimestampOrder<AHashMap<Keyword,ACell>> mapOrder() { return MAP; }

	/** Standard index records with the timestamp directly in the index. */
	public static TimestampOrder<Index<Keyword,ACell>> indexOrder() { return INDEX; }

	/** A local writer for records that need a timestamp at publication. */
	public static <R extends ACell> UnaryOperator<R> stamping(TimestampOrder<R> order,
			Supplier<CVMLong> clock,BiFunction<R,CVMLong,R> stamp) {
		Objects.requireNonNull(order);
		Objects.requireNonNull(clock);
		Objects.requireNonNull(stamp);
		return record -> {
			CVMLong time=Objects.requireNonNull(clock.get(),"Timestamp must not be null");
			R result=stamp.apply(record,time);
			var actual=order.timestamp(result);
			if (actual==null || actual.longValue()!=time.longValue()) {
				throw new IllegalArgumentException("Invalid publication timestamp");
			}
			return result;
		};
	}

	/** Bind a child to a private record over an unsigned destination. */
	public static <R extends ACell,C extends ALatticeComponent<R>> TimestampedDraft<R,C> draft(
			AForkableCursor<R> destination,UnaryOperator<R> prepare,Function<AForkableCursor<R>,C> factory) {
		return new TimestampedDraft<>(destination,prepare,factory);
	}
}
