package convex.lattice;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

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
 * <p>Changed edits through {@link #cursor()} stamp the whole record from the clock;
 * edits that change nothing keep its timestamp, and leave absent storage absent. An
 * absent record reads as the empty record given at construction. Clearing the record
 * to null removes it locally but is not replicated; a stamped empty record is.</p>
 *
 * <p>Supply a {@link TimestampedFormat} for other record layouts. Use
 * {@link #draft} for a child whose private edits should stamp only at publication.</p>
 *
 * @param <V> Complete record type
 */
public abstract class ATimestampedComponent<V extends ACell> extends ALatticeComponent<V> {

	public static final Keyword TIMESTAMP=LWWLattice.KEY_TIMESTAMP;

	private static final TimestampedFormat<AHashMap<Keyword,ACell>,AHashMap<Keyword,ACell>> MAP=
		TimestampedFormat.identity(record -> record.get(TIMESTAMP),ATimestampedComponent::stamp);
	private static final TimestampedFormat<Index<Keyword,ACell>,Index<Keyword,ACell>> INDEX=
		TimestampedFormat.identity(record -> record.get(TIMESTAMP),ATimestampedComponent::stamp);

	private final TimestampedFormat<V,V> format;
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
		this(storage,empty,clock,standard(empty));
	}

	@SuppressWarnings("unchecked")
	private static <V extends ACell> TimestampedFormat<V,V> standard(V empty) {
		if (empty instanceof AHashMap) return (TimestampedFormat<V,V>)MAP;
		if (empty instanceof Index) return (TimestampedFormat<V,V>)INDEX;
		throw new IllegalArgumentException("A standard timestamped record is a hash map or an index");
	}

	/** Binds a live record with a custom identity format. A nil default leaves absence visible. */
	protected ATimestampedComponent(AForkableCursor<V> storage,V empty,Supplier<CVMLong> clock,TimestampedFormat<V,V> format) {
		super(storage);
		if (format.projected()) throw new IllegalArgumentException("Use a timestamped draft for a projected child");
		this.format=format;
		unstamped=empty==null?storage:DefaultCursor.create(storage,empty);
		edits=StampedCursor.create(unstamped,format.selfStamped()?() -> null:clock,
			(record,time) -> format.publish(null,record,time));
	}

	/** The stamped editing view of the record; an absent record reads as the empty record. */
	@Override
	protected AForkableCursor<V> cursor() {
		return edits;
	}

	/**
	 * Keeps the newer of the held record and a received one by the format's timestamp, and
	 * the held one on a tie, without reading the clock or re-stamping. A held record
	 * without a timestamp, such as the empty one, gives way to any received record. A
	 * value that is not a record of this component's kind, or that has no timestamp in
	 * the 64-bit range, changes nothing.
	 */
	@SuppressWarnings("unchecked")
	@Override
	public V merge(ACell incoming) {
		V record=(V)incoming;
		return unstamped.updateAndGet(own -> format.merge(own,record));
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
	public static TimestampedFormat<AHashMap<Keyword,ACell>,AHashMap<Keyword,ACell>> mapFormat() { return MAP; }

	/** Standard index records with the timestamp directly in the index. */
	public static TimestampedFormat<Index<Keyword,ACell>,Index<Keyword,ACell>> indexFormat() { return INDEX; }

	/** Bind an arbitrary child to private storage over an unsigned record destination. */
	public static <R extends ACell,T extends ACell,C extends ALatticeComponent<T>> TimestampedDraft<R,T,C> draft(
			AForkableCursor<R> destination,TimestampedFormat<R,T> format,Supplier<CVMLong> clock,
			Function<AForkableCursor<T>,C> factory) {
		return new TimestampedDraft<>(destination,format,clock,factory);
	}
}
