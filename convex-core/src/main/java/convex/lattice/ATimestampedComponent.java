package convex.lattice;

import java.util.Objects;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.store.Persister;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.DefaultCursor;
import convex.lattice.cursor.StampedCursor;
import convex.lattice.generic.LWWLattice;

/**
 * Base for a component whose whole value is one timestamped record: a hash map or
 * an index with keyword keys and a {@code :timestamp} integer in the 64-bit range,
 * merged whole by last write wins, as
 * <a href="https://docs.convex.world/docs/cad/lattice_apps">CAD045</a> specifies.
 * Subclasses add the record's domain operations over {@link #cursor()}.
 *
 * <p>Changed edits through {@link #cursor()} stamp the whole record from the clock;
 * edits that change nothing keep its timestamp, and leave absent storage absent. An
 * absent record reads as the empty record given at construction. Clearing the record
 * to null removes it locally but is not replicated; a stamped empty record is.</p>
 *
 * @param <V> Record type, a hash map or an index with keyword keys
 */
public abstract class ATimestampedComponent<V extends AMap<Keyword,ACell>> extends ALatticeComponent<V> {

	public static final Keyword TIMESTAMP=LWWLattice.KEY_TIMESTAMP;

	private static final ALattice<AHashMap<Keyword,ACell>> ORDER=new ALattice<>() {
		@Override public AHashMap<Keyword,ACell> merge(AHashMap<Keyword,ACell> own,AHashMap<Keyword,ACell> other) {
			return select(own,other);
		}

		@Override public boolean checkForeign(AHashMap<Keyword,ACell> value) {
			return isStamped(value);
		}

		@Override public AHashMap<Keyword,ACell> zero() { return null; }
		@Override public <T extends ACell> ALattice<T> path(ACell key) { return null; }
	};

	private final V empty;
	private final AForkableCursor<V> unstamped;
	private final AForkableCursor<V> edits;

	/**
	 * Binds the record's storage, stamping its edits from the clock.
	 *
	 * @param storage Storage of the record, bound as this component's own
	 * @param empty The record read while the storage is absent, an empty hash map or index,
	 *        which also sets which of the two this component's records are
	 * @param clock Supplies the {@code :timestamp} for each changed edit
	 * @param persister Persists the working state, or null if it is never persisted
	 */
	protected ATimestampedComponent(AForkableCursor<V> storage,V empty,Supplier<CVMLong> clock,Persister persister) {
		super(storage,persister);
		if (!(empty instanceof AHashMap || empty instanceof Index)) {
			throw new IllegalArgumentException("A timestamped record is a hash map or an index");
		}
		this.empty=empty;
		unstamped=DefaultCursor.create(storage,empty);
		edits=StampedCursor.create(unstamped,Objects.requireNonNull(clock,"Clock must not be null"),ATimestampedComponent::stamp);
	}

	/** The stamped editing view of the record; an absent record reads as the empty record. */
	@Override
	protected AForkableCursor<V> cursor() {
		return edits;
	}

	/**
	 * Keeps the newer of the held record and a received one by {@code :timestamp}, and
	 * the held one on a tie, without reading the clock or re-stamping. A held record
	 * without a timestamp, such as the empty one, gives way to any received record. A
	 * value that is not a record of this component's kind, or that has no timestamp in
	 * the 64-bit range, changes nothing.
	 */
	@SuppressWarnings("unchecked")
	@Override
	public V merge(ACell incoming) {
		// A hash map and an index holding the same fields are different records
		if (incoming!=null && !(empty instanceof AHashMap?incoming instanceof AHashMap:incoming instanceof Index)) {
			return unstamped.getOrDefault(null);
		}
		V record=(V)incoming;
		return unstamped.updateAndGet(own -> select(own,record));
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
		return ORDER;
	}

	private static <R extends AMap<Keyword,ACell>> R select(R own,R other) {
		if (!isStamped(other)) return own;
		// An unstamped default container does not compete with an incoming record
		if (!isStamped(own)) return other;
		return timestamp(other)>timestamp(own)?other:own;
	}

	private static boolean isStamped(AMap<Keyword,ACell> record) {
		return record!=null && AInteger.isLong(record.get(TIMESTAMP));
	}

	private static long timestamp(AMap<Keyword,ACell> record) {
		return ((AInteger)record.get(TIMESTAMP)).longValue();
	}
}
