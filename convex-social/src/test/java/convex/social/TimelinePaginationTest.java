package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import convex.core.data.SignedData;
import convex.core.crypto.AKeyPair;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Strings;

class TimelinePaginationTest {

	private static final AString ALICE=Strings.intern("did:example:alice");
	private static final AString BOB=Strings.intern("did:example:bob");
	private static final AKeyPair KEY=AKeyPair.createSeeded(835);
	private static final Index<Blob,SignedData<?>> FEED=events(999,1000,1000,1000,1000,1001);
	private static final List<Blob> KEYS=java.util.stream.LongStream.range(0,FEED.count())
		.mapToObj(i -> FEED.entryAt(FEED.count()-1-i).getKey()).toList();

	private static Index<Blob,SignedData<?>> events(long... times) {
		Index<Blob,SignedData<?>> feed=Index.none();
		for (long time:times) {
			var event=SignedSocialEvent.post(KEY,time,"post "+feed.count());
			feed=feed.assoc(event.indexKey(),event.value());
		}
		return feed;
	}

	@Test void everyPageSizeVisitsEachPositionOnceRegardlessOfAuthorIterationOrder() {
		var expected=new ArrayList<TimelinePosition>();
		for (Blob key:KEYS) {
			expected.add(new TimelinePosition(key,BOB));
			expected.add(new TimelinePosition(key,ALICE));
		}
		for (var authors:List.of(List.of(ALICE,BOB),List.of(BOB,ALICE))) {
			var feeds=new LinkedHashMap<AString,Index<Blob,SignedData<?>>>();
			for (AString author:authors) feeds.put(author,FEED);
			var all=SocialHelpers.buildTimeline(feeds,null,100);
			assertTrue(all.stream().allMatch(e -> e.author().equals(convex.auth.did.DID.forKey(KEY.getAccountKey()))));
			assertEquals(expected,all.stream().map(TimelineEntry::position).toList());
			for (int i=1;i<all.size();i++) assertTrue(all.get(i-1).compareTo(all.get(i))>0);
			for (int pageSize=1;pageSize<=expected.size();pageSize++) {
				var visited=new ArrayList<TimelineEntry>();
				TimelinePosition before=null;
				// Bounded independently of the implementation, so a broken continuation cannot hang.
				for (int page=0;page<=expected.size();page++) {
					var entries=SocialHelpers.buildTimeline(feeds,before,pageSize);
					if (entries.isEmpty()) break;
					visited.addAll(entries);
					before=entries.getLast().position();
				}
				assertEquals(all,visited,"Pagination must partition the visible timeline at page size "+pageSize);
			}
		}
	}

	@Test void prefixesDeliberatelyExcludeTheirWholeGroup() {
		var feeds=Map.of(ALICE,FEED,BOB,FEED);
		var key=KEYS.get(3);
		var exact=SocialHelpers.buildTimeline(feeds,new TimelinePosition(key,BOB),100);
		assertEquals(new TimelinePosition(key,ALICE),exact.getFirst().position());
		var keyOnly=SocialHelpers.buildTimeline(feeds,new TimelinePosition(key),100);
		assertEquals(KEYS.get(4),keyOnly.getFirst().postKey());
		var timestamp=SocialHelpers.buildTimeline(feeds,TimelinePosition.atTimestamp(1000),100);
		assertEquals(2,timestamp.size());
		assertTrue(timestamp.stream().allMatch(entry -> entry.timestamp()==999));
		assertEquals(timestamp,SocialHelpers.buildTimeline(feeds,1000L,100));
		assertTrue(SocialHelpers.buildTimeline(feeds,new TimelinePosition(Blob.EMPTY),100).isEmpty());
	}

	@Test void continuationSurvivesRemovalOfItsEntryAndInsertionAboveIt() {
		var original=FEED;
		var first=SocialHelpers.buildTimeline(Map.of(ALICE,original),null,3);
		var before=first.getLast().position();
		var expected=SocialHelpers.buildTimeline(Map.of(ALICE,original),before,100);
		var event=SignedSocialEvent.post(KEY,1005,"new");
		var changed=original.dissoc(before.postKey()).assoc(event.indexKey(),event.value());
		assertEquals(expected,SocialHelpers.buildTimeline(Map.of(ALICE,changed),before,100));
	}

	@Test void boundsInGapsAndOutsideFeedsLocateTheCorrectEntries() {
		var feeds=Map.of(ALICE,events(100,300),BOB,events(200,400));
		var gap=TimelinePosition.atTimestamp(250);
		assertEquals(List.of(200L,100L),SocialHelpers.buildTimeline(feeds,gap,10)
			.stream().map(TimelineEntry::timestamp).toList());
		assertEquals(4,SocialHelpers.buildTimeline(feeds,TimelinePosition.atTimestamp(500),10).size());
		assertTrue(SocialHelpers.buildTimeline(feeds,TimelinePosition.atTimestamp(50),10).isEmpty());
	}

	@Test void textProjectionSkipsOtherTypesBeforeApplyingTheLimit() {
		var opening=SignedSocialEvent.fromSigned(RoomLattice.createGenesis(KEY,"Opening"),convex.auth.did.DIDKeyAuthorizer.CONVEX);
		var feeds=Map.of(ALICE,FEED.assoc(opening.indexKey(),opening.value()));
		assertEquals(opening.indexKey(),SocialHelpers.buildTimeline(feeds,null,1).getFirst().postKey());
		assertEquals(KEYS.getFirst(),SocialHelpers.buildPostTimeline(feeds,null,1).getFirst().postKey());
	}
}
