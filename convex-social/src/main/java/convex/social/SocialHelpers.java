package convex.social;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.MapEntry;
import convex.core.data.SignedData;

/** Timeline queries over immutable, admitted event indexes. */
public final class SocialHelpers {
	private SocialHelpers() {}

	/**
	 * Builds a merged timeline from multiple user feeds, newest first.
	 *
	 * <p>This coarse bound excludes every post at the timestamp. For exact
	 * continuation, pass the last entry's {@link TimelineEntry#position()} to
	 * {@link #buildTimeline(Map, TimelinePosition, int)}.</p>
	 *
	 * @param feeds Map of owner → feed index
	 * @param beforeTimestamp Only include posts before this timestamp (0 for no limit)
	 * @param limit Maximum number of entries to return
	 * @return List of timeline entries, newest first
	 */
	public static List<TimelineEntry> buildTimeline(
			Map<AString, Index<Blob,SignedData<?>>> feeds,
			long beforeTimestamp, int limit) {
		return buildTimeline(feeds,beforeTimestamp>0?TimelinePosition.atTimestamp(beforeTimestamp):null,limit);
	}

	/**
	 * Builds a timeline in descending feed-key order, breaking ties by owner DID.
	 * A repost retains its original author and appears once per selecting feed.
	 *
	 * <p>Pass the last returned entry's position for exact continuation, or a
	 * key-prefix position to skip a whole group. The bound need not exist in the
	 * feeds. Pagination over the same immutable feeds has no gaps or duplicates;
	 * changing feeds between calls does not provide snapshot isolation.</p>
	 *
	 * @param feeds Map of owner DID to feed index
	 * @param before Exclusive position bound, or null to start at the newest entry
	 * @param limit Maximum number of entries to return
	 * @return Timeline entries in descending position order, or null if feeds is null
	 */
	public static List<TimelineEntry> buildTimeline(
			Map<AString, Index<Blob,SignedData<?>>> feeds,
			TimelinePosition before, int limit) {
		return timeline(feeds,before,limit,false);
	}

	/** Same order and continuation as buildTimeline, counting only authored text posts. */
	public static List<TimelineEntry> buildPostTimeline(Map<AString,Index<Blob,SignedData<?>>> feeds,
			TimelinePosition before,int limit) {
		return timeline(feeds,before,limit,true);
	}

	@SuppressWarnings("unchecked")
	private static List<TimelineEntry> timeline(Map<AString,Index<Blob,SignedData<?>>> feeds,
			TimelinePosition before,int limit,boolean textOnly) {

		if (limit<0) throw new IllegalArgumentException("Timeline limit must not be negative");
		if (feeds==null) return null;
		if (feeds.isEmpty() || limit == 0) {
			return Collections.emptyList();
		}

		// Use exactly the same total order for selection and continuation.
		PriorityQueue<FeedCursor> heap = new PriorityQueue<>((a, b) ->
			b.order.compareTo(a.order));

		// Seek each feed directly to the bound instead of revisiting all newer posts.
		for (Map.Entry<AString, Index<Blob,SignedData<?>>> e : feeds.entrySet()) {
			AString owner = e.getKey();
			Index<Blob,SignedData<?>> feed = e.getValue();
			if (feed == null || feed.isEmpty()) continue;

			long start=before==null?feed.count()-1:Math.min(feed.seek(before.postKey()),feed.count()-1);
			// Keep the lower-bound entry as a candidate: an equal key with an earlier
			// owner is below the full position. previousEntry applies that final test.
			FeedCursor first=previousEntry(owner,feed,start,before);
			if (first!=null) heap.offer(first);
		}

		// Pull entries from the heap
		List<TimelineEntry> result = new ArrayList<>(Math.min(limit, 64));
		while (!heap.isEmpty() && result.size() < limit) {
			FeedCursor cursor = heap.poll();

			var post=(AHashMap<Keyword,ACell>)cursor.entry.getValue().getValue();
			if (!textOnly || SocialEvent.POST.equals(post.get(Keywords.TYPE))) {
				result.add(new TimelineEntry((AString)post.get(SocialEvent.AUTHOR),cursor.order.owner(),
					cursor.order.postKey(),SocialEvent.time(post),post));
			}

			if (result.size()==limit) break;

			// Advance cursor to previous entry
			FeedCursor previous=previousEntry(cursor.order.owner(),cursor.feed,cursor.position-1,null);
			if (previous!=null) heap.offer(previous);
		}

		return result;
	}

	/** Finds the previous entry below the bound, requiring timestamp-prefixed blob keys. */
	private static FeedCursor previousEntry(AString owner,Index<Blob,SignedData<?>> feed,long position,TimelinePosition before) {
		for (long i=position;i>=0;i--) {
			MapEntry<Blob,SignedData<?>> entry=feed.entryAt(i);
			ACell rawKey=entry.getKey();
			if (!(rawKey instanceof Blob key) || !SignedSocialEvent.validID(key)) {
				throw new IllegalArgumentException("Feed key must be a timestamp-prefixed blob");
			}
			TimelinePosition order=new TimelinePosition(key,owner);
			if (before!=null && order.compareTo(before)>=0) continue;
			return new FeedCursor(order,feed,i,entry);
		}
		return null;
	}

	/**
	 * Internal cursor for tracking position in a feed during K-way merge.
	 */
	private record FeedCursor(
		TimelinePosition order,
		Index<Blob,SignedData<?>> feed,
		long position,
		MapEntry<Blob,SignedData<?>> entry
	) {}
}
