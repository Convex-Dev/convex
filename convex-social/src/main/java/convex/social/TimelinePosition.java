package convex.social;

import java.util.Objects;

import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.impl.LongBlob;

/**
 * A timeline position ordered by feed-key bytes, then owner DID.
 * Timelines traverse this order in descending order.
 *
 * <p>A full position resumes strictly below one entry. Omitting the owner
 * places a bound below every owner at that key. A key prefix places it below
 * every key beginning with that prefix, deliberately skipping that group.</p>
 *
 * @param postKey Full post key or an exclusive key-prefix bound
 * @param owner Feed owner DID, or null for a key-only bound
 */
public record TimelinePosition(Blob postKey,AString owner) implements Comparable<TimelinePosition> {

	public TimelinePosition {
		Objects.requireNonNull(postKey);
	}

	/** An exclusive bound below every entry with this key or key prefix. */
	public TimelinePosition(Blob prefix) { this(prefix,null); }

	/** An exclusive bound below all posts at this timestamp. */
	public static TimelinePosition atTimestamp(long timestamp) {
		if (timestamp<0 || timestamp>0xffffffffffffL) throw new IllegalArgumentException("Invalid event time");
		return new TimelinePosition(LongBlob.create(timestamp).toFlatBlob().slice(2,8));
	}

	@Override public int compareTo(TimelinePosition other) {
		int order=postKey.compareTo(other.postKey);
		if (order!=0) return order;
		if (owner==null) return other.owner==null?0:-1;
		return other.owner==null?1:owner.compareTo(other.owner);
	}
}
