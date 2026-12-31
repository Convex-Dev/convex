package convex.social;

import static org.junit.jupiter.api.Assertions.*;
import static convex.social.RoomLattice.EVENTS;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Ref;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.util.LatestUpdateQueue;
import convex.etch.EtchStore;
import convex.lattice.LatticeHost;
import convex.lattice.MergeConflictException;
import convex.lattice.cursor.Root;

class RoomTest {
	private final AKeyPair alice=AKeyPair.createSeeded(921);
	private final AKeyPair bob=AKeyPair.createSeeded(922);
	private final AtomicLong time=new AtomicLong(10);
	private final RoomLattice rule=new RoomLattice(RoomLattice.createGenesis(alice,"Research"),DIDKeyAuthorizer.CONVEX::safeAuthorises);

	private Room replica() { return new Room(new Root<>(),rule,time::get); }

	@Test void initialNameIsSignedAndRenamingPreservesTheConversation() {
		var room=replica();
		assertEquals(Strings.create("Research"),room.initialName());
		assertEquals(room.initialName(),room.name());
		assertTrue(room.metadata().isEmpty());
		assertNull(room.value());
		assertThrows(IllegalArgumentException.class,() -> RoomLattice.createGenesis(alice,"  "));
		var genesis=rule.genesis();
		var payload=(AHashMap<?,?>)genesis.getValue();
		var changed=payload.assoc(Keywords.NAME,Strings.create("Changed"));
		var tampered=SignedData.create(alice.getAccountKey(),genesis.getSignature(),Ref.get(changed));
		assertThrows(IllegalArgumentException.class,() -> new RoomLattice(tampered,(a,k) -> true));
		var invalid=alice.signData(payload.assoc(Keywords.NAME,Strings.create(" ")));
		assertThrows(IllegalArgumentException.class,() -> new RoomLattice(invalid,(a,k) -> true));

		var id=room.post(bob,"hello");
		var before=room.snapshot();
		room.updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Research group")));
		assertEquals(Strings.create("Research group"),room.name());
		assertEquals(before.name(),room.initialName());
		assertEquals(genesis,room.value().get(Keywords.GENESIS));
		assertSame(before.envelope(id),room.envelope(id));
		assertThrows(IllegalArgumentException.class,() -> room.updateMetadata(m -> m.assoc(Keywords.NAME,Blob.EMPTY)));
		room.updateMetadata(m -> m.dissoc(Keywords.NAME));
		assertEquals(before.value(),room.value());
	}

	@Test void creationMapDefaultsToSignerAndNoSource() {
		var room=replica();
		var creation=(AHashMap<?,?>)rule.genesis().getValue();
		assertEquals(RoomLattice.ROOM,creation.get(Keywords.TYPE));
		assertEquals(16,((Blob)creation.get(RoomLattice.NONCE)).count());
		assertEquals(room.initialName(),creation.get(Keywords.NAME));
		assertEquals(room.creatorDID(),creation.get(SocialEvent.AUTHOR));
		assertFalse(creation.containsKey(Keywords.SOURCE));
		assertEquals(DID.forKey(alice.getAccountKey()),room.creatorDID());
		assertNull(room.sourceDID());
	}

	@Test void explicitCreatorAndSourceAreIndependentOfWritersAndLocalMetadata() {
		var creator=Strings.create("did:convex:13");
		var source=DID.forKey(bob.getAccountKey());
		var genesis=RoomLattice.createGenesis(alice,"Research",creator,source);
		assertEquals(creator,genesis.getValue().get(SocialEvent.AUTHOR));
		assertEquals(source,genesis.getValue().get(Keywords.SOURCE));
		assertThrows(IllegalArgumentException.class,() -> new RoomLattice(genesis,(actor,key) -> true));
		DIDKeyAuthorizer creators=(did,key) -> creator.equals(did) && alice.getAccountKey().equals(key);
		var named=new RoomLattice(genesis,creators,(actor,key) -> false);
		var local=new Room(new Root<>(),named);
		var manager=new Room(new Root<>(),named);
		manager.updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("New name"))
			.assoc(Keywords.SOURCE,creator).assoc(SocialEvent.AUTHOR,source));
		local.merge(manager.value());
		assertEquals(local.initialName(),local.name());
		local.adoptMetadata(manager.value());
		assertEquals(manager.name(),local.name());
		assertEquals(creator,local.creatorDID());
		assertEquals(source,local.sourceDID());
		assertThrows(IllegalArgumentException.class,() -> local.post(alice,"creator"));
		assertThrows(IllegalArgumentException.class,() -> local.post(bob,"source"));
		var changed=genesis.getValue().assoc(Keywords.SOURCE,creator);
		var tampered=SignedData.create(alice.getAccountKey(),genesis.getSignature(),Ref.get(changed));
		assertThrows(IllegalArgumentException.class,() -> new RoomLattice(tampered,creators,(a,k) -> true));
	}

	@Test void invalidDIDsAndUnauthorisedCreatorAreRejected() {
		var url=Strings.create("did:convex:13#key");
		assertThrows(IllegalArgumentException.class,() -> RoomLattice.createGenesis(alice,null,null,url));
		assertThrows(IllegalArgumentException.class,() -> RoomLattice.createGenesis(alice,null,url,null));
		var creation=RoomLattice.createGenesis(alice).getValue();
		for (var invalid:List.of(creation.assoc(Keywords.SOURCE,url),creation.assoc(SocialEvent.AUTHOR,Blob.EMPTY),
				creation.assoc(Keywords.SOURCE,null),creation.assoc(SocialEvent.AUTHOR,DID.forKey(bob.getAccountKey())))) {
			assertThrows(IllegalArgumentException.class,() -> new RoomLattice(alice.signData(invalid),(a,k) -> true));
		}
	}

	@Test void openingEventIsSeparateFromHistoryAndDistinctAtTheSameTime() {
		var first=RoomLattice.createGenesis(alice,"Research",null,null,"Discuss X",42);
		var second=RoomLattice.createGenesis(alice,"Research",null,null,"Discuss X",42);
		var one=new Room(new Root<>(),new RoomLattice(first,(a,k) -> false));
		var two=new RoomLattice(second,(a,k) -> false);
		assertNotEquals(one.roomID(),two.roomID());
		assertEquals(SignedSocialEvent.verifiedKey(first,DIDKeyAuthorizer.CONVEX),one.roomID());
		assertEquals(Strings.create("Discuss X"),first.getValue().get(SocialEvent.TEXT));
		one.initialise();
		assertSame(first,one.genesis());
		assertTrue(one.events().isEmpty());
		assertEquals(0,one.count());
		assertTrue(one.history(null,1).isEmpty());
		assertThrows(IllegalArgumentException.class,() -> new RoomLattice(alice.signData(Vectors.of("legacy")),(a,k) -> true));
	}

	@Test void onlyExplicitAdoptionImportsUnsignedMetadata() {
		var manager=replica();
		manager.updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Working group")));
		var id=manager.post(alice,"agenda");
		var local=replica();
		local.merge(manager.value());
		assertNotNull(local.get(id));
		assertEquals(local.initialName(),local.name());
		local.updateMetadata(m -> m.assoc(Keywords.DESCRIPTION,Strings.create("local")));
		var held=local.metadata();
		local.merge(manager.value());
		local.mergeAt(manager.metadata(),Keywords.METADATA);
		local.mergeAt(manager.entriesBefore(null,1),EVENTS);
		assertEquals(held,local.metadata());
		var extra=manager.post(bob,"newer");
		local.adoptMetadata(manager.value());
		assertEquals(manager.metadata(),local.metadata());
		assertNull(local.get(extra));
		assertNotNull(local.get(id));
		var record=manager.value();
		assertThrows(IllegalArgumentException.class,() -> local.adoptMetadata(record.dissoc(Keywords.METADATA)));
		assertThrows(IllegalArgumentException.class,() -> local.adoptMetadata(record.assoc(Keywords.METADATA,Blob.EMPTY)));
		assertThrows(IllegalArgumentException.class,() -> local.adoptMetadata(
			record.assoc(Keywords.GENESIS,RoomLattice.createGenesis(alice,"Research"))));
		assertEquals(manager.metadata(),local.metadata());
		manager.updateMetadata(m -> m.dissoc(Keywords.NAME));
		local.adoptMetadata(manager.value());
		assertEquals(local.initialName(),local.name());
	}

	@Test void metadataReconcilesByFieldAlongsidePosts() {
		var live=replica();
		live.updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Old name")));
		var draft=live.fork();
		draft.updateMetadata(m -> m.dissoc(Keywords.NAME));
		var post=draft.post(bob,"draft");
		live.updateMetadata(m -> m.assoc(Keywords.DESCRIPTION,Strings.create("Updated")));
		draft.sync();
		assertEquals(live.initialName(),live.name());
		assertEquals(Strings.create("Updated"),live.metadata().get(Keywords.DESCRIPTION));
		assertNotNull(live.get(post));
		draft.updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Draft name")));
		live.updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Live name")));
		assertThrows(MergeConflictException.class,draft::sync);
		assertEquals(Strings.create("Live name"),live.name());
	}

	@Test void emptyRoomRetainsItsIdentity() {
		var room=replica();
		assertNull(room.value());
		room.initialise();
		assertEquals(SignedSocialEvent.ID_BYTES,rule.roomID().count());
		assertEquals(SignedSocialEvent.indexKey(rule.genesis()),rule.roomID());
		assertEquals(rule.genesis(),room.value().get(Keywords.GENESIS));
		assertEquals(Index.none(),room.value().get(EVENTS));
		var other=replica();
		other.merge(room.value());
		assertEquals(room.value(),other.value());
		var id=room.post(alice,"first");
		room.initialise();
		assertNotNull(room.get(id));
		var wrong=room.value().assoc(Keywords.GENESIS,RoomLattice.createGenesis(alice));
		other.merge(wrong);
		other.merge(room.value().dissoc(Keywords.GENESIS));
		other.merge(room.value().assoc(EVENTS,Blob.EMPTY));
		assertEquals(rule.zero(),other.value());
		var misbound=new Room(Root.create(wrong),rule);
		assertThrows(IllegalStateException.class,misbound::count);
		assertThrows(IllegalStateException.class,() -> misbound.post(alice,"another"));
		assertSame(wrong,misbound.value());
	}

	@Test void oneEventInRoomAndPublicFeedKeepsItsIDAndSignature() {
		var room=replica();
		var post=room.post(alice,"hello");
		var event=room.envelope(post);
		var feed=PublicFeed.create(bob);
		assertEquals(post,feed.events().include(event));
		assertEquals(room.roomID(),feed.events().include(room.genesis()));
		assertSame(event,feed.events().get(post));
		var copy=replica();
		assertEquals(post,copy.include(feed.events().get(post)));
		assertEquals(room.value(),copy.value());
		var unlinked=SignedSocialEvent.post(alice,10,"hello");
		feed.events().include(unlinked.value());
		assertThrows(IllegalArgumentException.class,() -> copy.include(unlinked.value()));
		copy.mergeAt(unlinked.value(),EVENTS,unlinked.indexKey());
		copy.mergeAt(feed.events().value(),EVENTS);
		copy.merge(rule.zero().assoc(EVENTS,feed.events().value()));
		assertEquals(room.value(),copy.value());
	}

	@Test void genesisRequiresCreatorSignatureAndRoomCreationPayload() {
		var genesis=rule.genesis();
		var forged=SignedData.create(bob.getAccountKey(),genesis.getSignature(),Ref.get(genesis.getValue()));
		var creation=(AHashMap<?,?>)genesis.getValue();
		var wrongDomain=alice.signData(creation.assoc(Keywords.TYPE,Strings.create("another domain")));
		var wrongNonce=alice.signData(creation.assoc(RoomLattice.NONCE,Blob.EMPTY));
		for (var bad:List.of(forged,wrongDomain,wrongNonce,alice.signData(Blob.EMPTY))) {
			assertThrows(IllegalArgumentException.class,() -> new RoomLattice(bad,(actor,key) -> true));
		}
		var closed=new Room(new Root<>(),new RoomLattice(genesis,(actor,key) -> false));
		assertThrows(IllegalArgumentException.class,() -> closed.post(alice,"creator"));
	}

	@Test void timestampThenEnvelopeHashOrdersEveryReplicaAndPage() {
		var a=replica();
		var b=replica();
		time.set(256);
		var x=a.post(alice,"x");
		var y=b.post(bob,"y");
		time.set(65536);
		var last=b.post(bob,"last");
		time.set(255);
		var first=a.post(alice,"first");
		boolean xFirst=a.envelope(x).getHash().compareTo(b.envelope(y).getHash())<0;
		var order=List.of(first,xFirst?x:y,xFirst?y:x,last);
		var original=a.value();
		a.merge(b.value());
		b.merge(original);
		assertEquals(a.value(),b.value());
		var index=rule.entries(a.value());
		for (int i=0;i<order.size();i++) assertEquals(order.get(i),index.entryAt(i).getKey());
		var page=b.history(null,2);
		var next=b.history(page.getLast().id(),2);
		assertEquals(order.reversed(),List.of(page.getFirst().id(),page.getLast().id(),
			next.getFirst().id(),next.getLast().id()));
	}

	@Test void independentWritersAndSameTimePosts() {
		var a=replica();
		var b=replica();
		var first=a.post(alice,"hello");
		var second=b.post(alice,"hello");
		var third=b.post(bob,"hello");
		assertNotEquals(first,second);
		var relay=replica();
		relay.merge(b.value());
		relay.merge(a.value());
		a.merge(b.value());
		b.mergeAt(a.envelope(first),EVENTS,first);
		assertEquals(a.value(),b.value());
		assertEquals(a.value(),relay.value());
		assertSame(a.envelope(first),relay.envelope(first));
		assertEquals(3,relay.count());
		assertEquals(bob.getAccountKey(),relay.get(third).signer());
		var page=relay.history(null,2);
		var more=relay.history(page.getLast().id(),2);
		assertEquals(relay.history(null,3),List.of(page.get(0),page.get(1),more.getFirst()));
		assertTrue(relay.history(more.getFirst().id(),1).isEmpty());
		var copy=replica();
		copy.mergeAt(relay.entriesBefore(null,2),EVENTS);
		copy.mergeAt(relay.entriesBefore(page.getLast().id(),2),EVENTS);
		assertEquals(relay.value(),copy.value());
	}

	@Test void venueAttestsToAnAgentAndReplyCanArriveFirst() {
		var agent=Strings.create("did:convex:13");
		var writers=new RoomLattice(rule.genesis(),(actor,key) ->
			agent.equals(actor)?bob.getAccountKey().equals(key):DIDKeyAuthorizer.CONVEX.safeAuthorises(actor,key));
		var a=new Room(new Root<>(),writers,time::get);
		var question=a.post(alice,"result?");
		var answer=a.post(agent,bob::signData,"42",question);
		var b=new Room(new Root<>(),writers);
		b.mergeAt(a.envelope(answer),EVENTS,answer);
		assertNull(b.get(question));
		assertEquals(new Room.Post(answer,agent,bob.getAccountKey(),10,Strings.create("42"),question),b.get(answer));
		b.merge(a.value());
		assertEquals(a.value(),b.value());
		assertThrows(IllegalArgumentException.class,() -> a.post(agent,alice::signData,"no",null));
		assertThrows(IllegalStateException.class,() -> a.post(agent,v -> bob.signData(v.assoc(SocialEvent.TEXT,Strings.create("changed"))),"ok",null));
		assertThrows(IllegalStateException.class,() -> a.post(agent,v -> null,"ok",null));
		assertEquals(2,a.count());
	}

	@Test void untrustedEntryNeverDisplacesValidHistory() {
		var a=replica();
		var id=a.post(alice,"ok");
		var signed=a.envelope(id);
		var forged=SignedData.create(bob.getAccountKey(),signed.getSignature(),Ref.get(signed.getValue()));
		var badID=SignedSocialEvent.indexKey(forged);
		var wrongRoom=new Room(new Root<>(),new RoomLattice(RoomLattice.createGenesis(alice),(actor,key) -> true));
		wrongRoom.merge(a.value());
		wrongRoom.mergeAt(signed,EVENTS,id);
		assertEquals(0,wrongRoom.count());
		var restricted=new Room(new Root<>(),new RoomLattice(rule.genesis(),(actor,key) -> false));
		restricted.merge(a.value());
		assertEquals(0,restricted.count());
		var b=replica();
		assertNull(b.merge(signed));
		var malformed=alice.signData(Vectors.of("not a post"));
		var malformedID=SignedSocialEvent.post(alice,10,"another").indexKey();
		var wrongTime=SignedSocialEvent.post(alice,11,"ok").indexKey();
		b.mergeAt(Index.of(id,signed,badID,forged,malformedID,malformed,wrongTime,signed,Blob.EMPTY,signed),EVENTS);
		b.mergeAt(malformed,EVENTS,id);
		b.mergeAt(signed,EVENTS,wrongTime);
		assertEquals(a.value(),b.value());
		assertThrows(IllegalArgumentException.class,() -> b.post(alice," "));
		assertThrows(IllegalArgumentException.class,() -> b.post(alice,"x".repeat(Room.MAX_TEXT_BYTES+1)));
		assertEquals(a.value(),b.value());
	}

	@Test void signedClaimsMustPassTheSameRulesAtEveryBoundary() {
		var a=replica();
		var actor=DID.forKey(alice.getAccountKey());
		var post=SocialEvent.post(actor,10,"hello").assoc(RoomLattice.ROOM,rule.roomID());
		var incoming=List.of(bob.signData(post),alice.signData(post.assoc(Keywords.TYPE,Strings.create("another domain"))),
			alice.signData(post.assoc(SocialEvent.TEXT,Strings.create(" "))),alice.signData(post.assoc(RoomLattice.REPLY_TO,Blob.EMPTY)));
		for (var bad:incoming) {
			var id=SignedSocialEvent.indexKey(bad);
			assertFalse(rule.path(EVENTS,id).checkForeign(bad));
			a.mergeAt(bad,EVENTS,id);
			a.mergeAt(Index.of(id,bad),EVENTS);
			assertEquals(0,a.count());
		}
		assertThrows(IllegalArgumentException.class,() -> a.post(actor,bob::signData,"hello",null));
		assertEquals(0,a.count());
	}

	@Test void copyingTheCreationNonceStillRequiresTheAuthorToSignForTheNewRoom() {
		var source=replica();
		var opening=(AHashMap<?,?>)rule.genesis().getValue();
		var copied=bob.signData(opening.assoc(SocialEvent.AUTHOR,DID.forKey(bob.getAccountKey())));
		var targetRule=new RoomLattice(copied,DIDKeyAuthorizer.CONVEX::safeAuthorises);
		assertEquals(opening.get(RoomLattice.NONCE),copied.getValue().get(RoomLattice.NONCE));
		assertNotEquals(rule.roomID(),targetRule.roomID());
		var target=new Room(new Root<>(),targetRule);
		var original=SocialEvent.post(DID.forKey(alice.getAccountKey()),10,"hello").assoc(RoomLattice.ROOM,rule.roomID());
		var signed=alice.signData(original);
		var id=SignedSocialEvent.indexKey(signed);
		source.mergeAt(signed,EVENTS,id);
		assertNotNull(source.get(id));
		target.merge(source.value());
		target.merge(source.value().assoc(Keywords.GENESIS,copied));
		target.mergeAt(source.entriesBefore(null,1),EVENTS);
		target.mergeAt(signed,EVENTS,id);
		assertEquals(0,target.count());
		assertNull(target.value());

		var moved=original.assoc(RoomLattice.ROOM,targetRule.roomID());
		var altered=SignedData.create(alice.getAccountKey(),signed.getSignature(),Ref.get(moved));
		target.mergeAt(altered,EVENTS,SignedSocialEvent.indexKey(altered));
		assertEquals(0,target.count());

		var authorised=alice.signData(moved);
		var movedID=SignedSocialEvent.indexKey(authorised);
		target.mergeAt(authorised,EVENTS,movedID);
		assertNotEquals(id,movedID);
		assertEquals(source.get(id).text(),target.get(movedID).text());
		assertNull(target.get(id));
	}

	@Test void repostIsANewSignedReferenceAndChatSkipsNonPosts() {
		var external=new Rooms(new Root<>()).create(bob,"Private").room();
		var target=external.post(bob,"private text");
		var room=replica();
		var before=room.snapshot();
		var first=room.post(alice,"first");
		assertEquals(1,room.count());
		time.incrementAndGet();
		var repost=room.repost(alice,target);
		assertNotEquals(target,repost);
		var signed=room.envelope(repost);
		assertEquals(repost,SignedSocialEvent.verifiedKey(signed,DIDKeyAuthorizer.CONVEX));
		var fields=(AHashMap<?,?>)signed.getValue();
		assertEquals(SocialEvent.REPOST,fields.get(Keywords.TYPE));
		assertEquals(DID.forKey(alice.getAccountKey()),fields.get(SocialEvent.AUTHOR));
		assertEquals(room.roomID(),fields.get(RoomLattice.ROOM));
		assertEquals(target,fields.get(Keywords.TARGET));
		assertFalse(fields.containsKey(RoomLattice.REPLY_TO));
		assertFalse(fields.containsKey(SocialEvent.TEXT));
		assertThrows(IllegalArgumentException.class,() -> room.repost(alice,Blob.EMPTY));
		assertNull(room.get(repost));
		assertNull(room.envelope(target));
		assertEquals(1,room.count());
		assertEquals(2,room.events().count());
		time.incrementAndGet();
		var last=room.post(bob,"last");
		assertEquals(2,room.count());
		assertEquals(0,before.count());
		assertEquals(List.of(room.get(last),room.get(first)),room.history(null,2));
		assertEquals(List.of(room.get(first)),room.history(last,1));
		var posts=new ArrayList<Room.Post>();
		room.visitNewPosts(before,posts::add);
		assertEquals(List.of(room.get(first),room.get(last)),posts);
		var ids=new ArrayList<Blob>();
		room.visitNewEvents(before,(id,event) -> ids.add(id));
		assertEquals(List.of(first,repost,last),ids);
		var copy=replica();
		copy.mergeAt(room.entriesBefore(null,3),EVENTS);
		assertEquals(room.value(),copy.value());
		assertEquals(2,copy.count());
		assertNull(copy.envelope(target));
	}

	@Test void snapshotAndWatchCatchPostsAcrossTheReadWaitGap() {
		var live=replica();
		var offline=replica();
		var delayed=offline.post(bob,"offline");
		time.set(20);
		var latest=live.post(alice,"online");
		var read=live.snapshot();
		// A post arrives after the read, before the consumer registers its wait.
		live.merge(offline.value());
		var refresh=new LatestUpdateQueue<Boolean>();
		var changes=new ArrayList<Blob>();
		try (var watch=live.getWatcher().watch((before,after) -> refresh.offer(true))) {
			assertNull(refresh.poll());
			var current=live.snapshot();
			assertEquals(latest,current.history(null,1).getFirst().id());
			current.visitNewPosts(read,p -> changes.add(p.id()));
			assertEquals(List.of(delayed),changes);

			// Coalesced notifications only signal a refresh. Compare the two snapshots.
			time.set(15);
			var earlier=offline.post(bob,"also offline");
			live.merge(offline.value());
			live.updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("New name")));
			time.set(30);
			var newer=live.post(alice,"next");
			assertEquals(Boolean.TRUE,refresh.poll());
			assertNull(refresh.poll());
			var refreshed=live.snapshot();
			changes.clear();
			refreshed.visitNewPosts(current,p -> changes.add(p.id()));
			assertEquals(2,changes.size());
			assertTrue(changes.containsAll(List.of(earlier,newer)));
			live.merge(offline.value());
			assertNull(refresh.poll());
		}
	}

	@Test void liveChangesIncludeLatePostsAndIgnoreReplay() {
		var a=replica();
		var b=replica();
		var earlier=b.post(bob,"offline");
		time.set(20);
		var later=a.post(alice,"online");
		var snapshot=a.snapshot();
		var changes=new ArrayList<Room.Post>();
		try (var watch=a.getWatcher().watch((before,after) -> after.visitNewPosts(before,changes::add))) {
			a.merge(b.value());
			a.mergeAt(b.envelope(earlier),EVENTS,earlier);
			a.merge(b.value());
		}
		assertEquals(List.of(a.get(earlier)),changes);
		assertEquals(List.of(a.get(later)),snapshot.history(null,10));
		assertEquals(List.of(a.get(later),a.get(earlier)),a.history(null,10));
		var draft=a.fork();
		draft.post(alice,"fork");
		a.post(bob,"live");
		draft.sync();
		assertEquals(4,a.count());
		assertEquals(1,changes.size());
	}

	@Test void forkPublishesOnlyItsChangesAndPreservesLocalEviction() {
		var storage=new Root<AHashMap<Keyword,ACell>>();
		var live=new Room(storage,rule);
		var old=live.post(alice,"old");
		var original=live.envelope(old);
		var draft=live.fork();
		var added=draft.post(alice,"from draft");
		var concurrent=live.post(bob,"concurrent");
		storage.update(record -> record.assoc(EVENTS,rule.entries(record).dissoc(old)));
		draft.sync();
		assertNull(live.get(old));
		assertNotNull(live.get(added));
		assertNotNull(live.get(concurrent));
		assertEquals(live.value(),draft.value());
		// Eviction is local. An explicit later delivery can restore the post.
		live.mergeAt(original,EVENTS,old);
		assertNotNull(live.get(old));
	}

	@Test void reconciliationDoesNotRepeatAdmission() {
		var checks=new AtomicInteger();
		var live=new Room(new Root<>(),new RoomLattice(rule.genesis(),(actor,key) -> {
			checks.incrementAndGet();
			return DIDKeyAuthorizer.CONVEX.safeAuthorises(actor,key);
		}));
		var draft=live.fork();
		var shared=draft.post(alice,"same entry on both sides");
		live.mergeAt(draft.envelope(shared),EVENTS,shared);
		live.post(bob,"other");
		draft.post(alice,"own");
		int before=checks.get();
		draft.sync();
		assertEquals(before,checks.get());
		assertEquals(3,live.count());
	}

	@Test void transactionAndForkShareTheRoomReconciler() {
		var live=replica();
		var draft=live.fork();
		var own=draft.post(alice,"offline");
		var other=live.transact(room -> room.post(bob,"online"));
		var expected=live.reconciler().merge(null,draft.value(),live.value());
		assertSame(live.value(),live.reconciler().merge(null,null,live.value()));
		assertSame(draft.value(),live.reconciler().merge(null,draft.value(),null));
		assertEquals(expected,draft.sync());
		assertEquals(live.value(),draft.value());
		assertNotNull(live.get(own));
		assertNotNull(live.get(other));
	}

	@Test void reopenOfflineAndMergeStoredEvidence() throws Exception {
		File file;
		Blob id;
		try (var store=EtchStore.createTemp("room");
				var host=LatticeHost.open(rule.zero(),store)) {
			file=store.getFile();
			var room=new Room(host.cursor(),rule);
			room.updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Stored")));
			id=room.post(alice,"a".repeat(9000));
			host.checkpoint();
		}
		try (var store=EtchStore.create(file);
				var host=LatticeHost.open(rule.zero(),store)) {
			var restored=new RoomLattice((SignedData<?>)host.cursor().get().get(Keywords.GENESIS),
				DIDKeyAuthorizer.CONVEX::safeAuthorises);
			assertEquals(rule.roomID(),restored.roomID());
			assertEquals(SignedSocialEvent.indexKey(restored.genesis()),restored.roomID());
			var saved=new Room(host.cursor(),restored);
			assertEquals(Strings.create("Stored"),saved.name());
			assertEquals(Strings.create("Research"),saved.initialName());
			var other=replica();
			other.merge(saved.value());
			assertEquals(DID.forKey(alice.getAccountKey()),other.get(id).actor());
			assertEquals(9000,other.get(id).text().count());
		}
	}
}
