package convex.lattice;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.util.Utils;
import convex.lattice.generic.AValueLattice;

/**
 * Whole-record ordering for replication, with a projection for local authors.
 * Only the timestamp extractor runs on delivery. It must return an integer
 * in the signed 64-bit range, or null to reject the record. All functions
 * must be pure and safe to retry.
 *
 * @param <R> Complete record covered by the signature
 * @param <V> Working value of the child component
 */
public final class TimestampedFormat<R extends ACell,V extends ACell> extends AValueLattice<R> {

	/** Builds a complete record. Preserve unrelated fields of the previous record, if any. */
	@FunctionalInterface
	public interface Publisher<R,V> {
		R publish(R previous,V value,CVMLong timestamp);
	}

	private enum Mode { IDENTITY, EXISTING, PROJECTED }
	private final Mode mode;
	private final Function<R,? extends ACell> timestamp;
	private final Function<R,V> projection;
	private final Publisher<R,V> publisher;

	private TimestampedFormat(Mode mode,Function<R,? extends ACell> timestamp,Function<R,V> read,Publisher<R,V> publish) {
		this.mode=mode;
		this.timestamp=Objects.requireNonNull(timestamp);
		this.projection=Objects.requireNonNull(read);
		this.publisher=Objects.requireNonNull(publish);
	}

	/** The child edits the record itself. No enclosing container is added. */
	public static <R extends ACell> TimestampedFormat<R,R> identity(Function<R,? extends ACell> timestamp,
			BiFunction<R,CVMLong,R> stamp) {
		Objects.requireNonNull(stamp);
		return new TimestampedFormat<>(Mode.IDENTITY,timestamp,Function.identity(),(previous,value,time) -> stamp.apply(value,time));
	}

	/** The child maintains its own timestamp. Publication uses the record unchanged. */
	public static <R extends ACell> TimestampedFormat<R,R> existing(Function<R,? extends ACell> timestamp) {
		return new TimestampedFormat<>(Mode.EXISTING,timestamp,Function.identity(),(previous,value,time) -> value);
	}

	/** A child editing a projection of a larger record. An absent record supplies nil. */
	public static <R extends ACell,V extends ACell> TimestampedFormat<R,V> create(
			Function<R,? extends ACell> timestamp,Function<R,V> read,Publisher<R,V> publish) {
		return new TimestampedFormat<>(Mode.PROJECTED,timestamp,read,publish);
	}

	/** The ordering field, or null for a missing or invalid record. */
	public AInteger timestamp(R record) {
		if (record==null) return null;
		try {
			ACell time=timestamp.apply(record);
			return AInteger.isLong(time)?(AInteger)time:null;
		} catch (ClassCastException | IndexOutOfBoundsException e) {
			// A foreign record can have a different type or be shorter than expected.
			return null;
		}
	}

	/** Extracts a working value from an accepted record. */
	public V value(R record) { return record==null?null:projection.apply(record); }

	boolean projected() { return mode==Mode.PROJECTED; }
	boolean selfStamped() { return mode==Mode.EXISTING; }

	/** Builds a record for a changed edit. Nil clears local storage. */
	public R publish(R previous,V value,CVMLong time) {
		if (value==null) return null;
		if (!selfStamped()) Objects.requireNonNull(time,"Timestamp must not be null");
		R record=publisher.publish(previous,value,time);
		AInteger actual=timestamp(record);
		if (actual==null || (!selfStamped() && actual.longValue()!=time.longValue())) {
			throw new IllegalArgumentException("Invalid publication timestamp");
		}
		if (projected() && !Utils.equals(value,value(record))) {
			throw new IllegalArgumentException("Published record changed the projected value");
		}
		return record;
	}

	@Override public boolean checkForeign(R record) { return timestamp(record)!=null; }

	@Override public R merge(R own,R other) {
		AInteger incoming=timestamp(other);
		if (incoming==null) return own;
		AInteger held=timestamp(own);
		return held==null || incoming.longValue()>held.longValue()?other:own;
	}

	@Override public R zero() { return null; }
}
