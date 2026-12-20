package convex.lattice;

import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.prim.AInteger;
import convex.lattice.generic.AValueLattice;

/**
 * Whole-record last-write-wins ordering. The reader returns a timestamp in
 * the signed 64-bit range, or nil to reject a record. It also checks any
 * application-specific constraints needed for admission. No clock, signing
 * capability or application component is needed to replicate a record.
 *
 * @param <R> Complete record
 */
public final class TimestampOrder<R extends ACell> extends AValueLattice<R> {
	private final Function<R,? extends ACell> timestamp;

	public TimestampOrder(Function<R,? extends ACell> timestamp) {
		this.timestamp=Objects.requireNonNull(timestamp);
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

	/** Checks an already timestamped local record without changing it. */
	public R requireTimestamp(R record) {
		if (!checkForeign(record)) throw new IllegalArgumentException("Invalid publication timestamp");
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
