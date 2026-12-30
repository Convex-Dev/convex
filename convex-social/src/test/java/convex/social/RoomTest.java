package convex.social;

import static org.junit.jupiter.api.Assertions.*;
import static convex.social.RoomLattice.POSTS;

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
		assertEquals(Strings.create("convex-social-room-create-v1"),creation.get(Keywords.TYPE));
		assertEquals(16,((Blob)creation.get(RoomLattice.NONCE)).count());
		assertEquals(room.initialName(),creation.get(Keywords.NAME));
		assertFalse(creation.containsKey(RoomLattice.CREATOR));
		assertFalse(creation.containsKey(Keywords.SOURCE));
		assertEquals(DID.forKey(alice.getAccountKey()),room.creatorDID());
		assertNull(room.sourceDID());
	}

	@Test void explicitCreatorAndSourceAreIndependentOfWritersAndLocalMetadata() {
		var creator=Strings.create("did:convex:13");
		var source=DID.forKey(bob.getAccountKey());
		var genesis=RoomLattice.createGenesis(alice,"Research",creator,source);
		assertEquals(creator,genesis.getValue().get(RoomLattice.CREATOR));
		assertEquals(source,genesis.getValue().get(Keywords.SOURCE));
		assertThrows(IllegalArgumentException.class,() -> new RoomLattice(genesis,(actor,key) -> true));
		DIDKeyAuthorizer creators=(did,key) -> creator.equals(did) && alice.getAccountKey().equals(key);
		var named=new RoomLattice(genesis,creators,(actor,key) -> false);
		var local=new Room(new Root<>(),named);
		var manager=new Room(new Root<>(),named);
		manager.updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("New name"))
			.assoc(Keywords.SOURCE,creator).assoc(RoomLattice.CREATOR,source));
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
		for (var invalid:List.of(creation.assoc(Keywords.SOURCE,url),creation.assoc(RoomLattice.CREATOR,Blob.EMPTY),
				creation.assoc(Keywords.SOURCE,null),creation.assoc(RoomLattice.CREATOR,DID.forKey(bob.getAccountKey())))) {
			assertThrows(IllegalArgumentException.class,() -> new RoomLattice(alice.signData(invalid),(a,k) -> true));
		}
	}

	@Test void previousVectorGenesisKeepsItsSignatureAndPosts() {
		var fields=RoomLattice.createGenesis(alice).getValue();
		var old=Vectors.create(fields.get(Keywords.TYPE),fields.get(RoomLattice.NONCE));
		for (var payload:List.of(old,old.append(Strings.create("Research")))) {
			var genesis=alice.signData(payload);
			var legacy=new RoomLattice(genesis,(a,k) -> true);
			assertEquals(genesis,legacy.genesis());
			assertEquals(genesis.getSignature().slice(48,64),legacy.roomID());
			assertEquals(payload.count()==3?payload.get(2):null,legacy.initialName());
			assertEquals(DID.forKey(alice.getAccountKey()),legacy.creatorDID());
			assertNull(legacy.sourceDID());
			var left=new Room(new Root<>(),legacy);
			var id=left.post(alice,"hello");
			var right=new Room(new Root<>(),legacy);
			right.merge(left.value());
			assertEquals(left.get(id),right.get(id));
		}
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
		local.mergeAt(manager.entriesBefore(null,1),POSTS);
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
		assertEquals(16,rule.roomID().count());
		assertEquals(rule.genesis().getSignature().slice(48,64),rule.roomID());
		assertEquals(rule.genesis(),room.value().get(Keywords.GENESIS));
		assertEquals(Index.none(),room.value().get(POSTS));
		var other=replica();
		other.merge(room.value());
		assertEquals(room.value(),other.value());
		var id=room.post(alice,"first");
		room.initialise();
		assertNotNull(room.get(id));
		var wrong=room.value().assoc(Keywords.GENESIS,RoomLattice.createGenesis(alice));
		other.merge(wrong);
		other.merge(room.value().dissoc(Keywords.GENESIS));
		other.merge(room.value().assoc(POSTS,Blob.EMPTY));
		assertEquals(rule.zero(),other.value());
		var misbound=new Room(Root.create(wrong),rule);
		assertThrows(IllegalStateException.class,misbound::count);
		assertThrows(IllegalStateException.class,() -> misbound.post(alice,"another"));
		assertSame(wrong,misbound.value());
	}

	@Test void roomIDUsesTheSignatureSuffixWithoutHashingTheGenesis() {
		var genesis=RoomLattice.createGenesis(alice);
		var encoding=genesis.getEncoding();
		assertNull(encoding.cachedContentHash());
		var opened=new RoomLattice(genesis,DIDKeyAuthorizer.CONVEX::safeAuthorises);
		assertNull(encoding.cachedContentHash());
		var legacy=new Room(Root.create(opened.zero().dissoc(Keywords.METADATA)),opened);
		assertNull(legacy.name());
		assertTrue(legacy.metadata().isEmpty());
		var expected=genesis.getSignature().slice(48,64);
		assertEquals(expected,opened.payload(DID.forKey(alice.getAccountKey()),10,"hello",null).get(1));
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
		b.mergeAt(a.envelope(first),POSTS,first);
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
		copy.mergeAt(relay.entriesBefore(null,2),POSTS);
		copy.mergeAt(relay.entriesBefore(page.getLast().id(),2),POSTS);
		assertEquals(relay.value(),copy.value());
	}

	@Test void venueAttestsToAnAgentAndReplyCanArriveFirst() {
		var agent=Strings.create("research-agent");
		var writers=new RoomLattice(rule.genesis(),(actor,key) ->
			agent.equals(actor)?bob.getAccountKey().equals(key):DIDKeyAuthorizer.CONVEX.safeAuthorises(actor,key));
		var a=new Room(new Root<>(),writers,time::get);
		var question=a.post(alice,"result?");
		var answer=a.post(agent,bob::signData,"42",question);
		var b=new Room(new Root<>(),writers);
		b.mergeAt(a.envelope(answer),POSTS,answer);
		assertNull(b.get(question));
		assertEquals(new Room.Post(answer,agent,bob.getAccountKey(),10,Strings.create("42"),question),b.get(answer));
		b.merge(a.value());
		assertEquals(a.value(),b.value());
		assertThrows(IllegalArgumentException.class,() -> a.post(agent,alice::signData,"no",null));
		assertThrows(IllegalStateException.class,() -> a.post(agent,v -> bob.signData(v.assoc(5,Strings.create("changed"))),"ok",null));
		assertThrows(IllegalStateException.class,() -> a.post(agent,v -> null,"ok",null));
		assertEquals(2,a.count());
	}

	@Test void untrustedEntryNeverDisplacesValidHistory() {
		var a=replica();
		var id=a.post(alice,"ok");
		var signed=a.envelope(id);
		var forged=SignedData.create(bob.getAccountKey(),signed.getSignature(),Ref.get(signed.getValue()));
		var badID=RoomLattice.postID(10,forged);
		var wrongRoom=new Room(new Root<>(),new RoomLattice(RoomLattice.createGenesis(alice),(actor,key) -> true));
		wrongRoom.merge(a.value());
		wrongRoom.mergeAt(signed,POSTS,id);
		assertEquals(0,wrongRoom.count());
		var restricted=new Room(new Root<>(),new RoomLattice(rule.genesis(),(actor,key) -> false));
		restricted.merge(a.value());
		assertEquals(0,restricted.count());
		var b=replica();
		assertNull(b.merge(signed));
		var malformed=alice.signData(Vectors.of("not a post"));
		var malformedID=RoomLattice.postID(10,malformed);
		var wrongTime=RoomLattice.postID(11,signed);
		b.mergeAt(Index.of(id,signed,badID,forged,malformedID,malformed,wrongTime,signed,Blob.EMPTY,signed),POSTS);
		b.mergeAt(malformed,POSTS,id);
		b.mergeAt(signed,POSTS,wrongTime);
		assertEquals(a.value(),b.value());
		assertThrows(IllegalArgumentException.class,() -> b.post(alice," "));
		assertThrows(IllegalArgumentException.class,() -> b.post(alice,"x".repeat(Room.MAX_TEXT_BYTES+1)));
		assertEquals(a.value(),b.value());
	}

	@Test void signedClaimsMustPassTheSameRulesAtEveryBoundary() {
		var a=replica();
		var actor=DID.forKey(alice.getAccountKey());
		var post=rule.payload(actor,10,"hello",null);
		var incoming=List.of(bob.signData(post),alice.signData(post.assoc(0,Strings.create("another domain"))),
			alice.signData(post.assoc(5,Strings.create(" "))),alice.signData(post.assoc(6,Blob.EMPTY)));
		for (var bad:incoming) {
			var id=RoomLattice.postID(10,bad);
			assertFalse(rule.path(POSTS,id).checkForeign(bad));
			a.mergeAt(bad,POSTS,id);
			a.mergeAt(Index.of(id,bad),POSTS);
			assertEquals(0,a.count());
		}
		assertThrows(IllegalArgumentException.class,() -> a.post(actor,bob::signData,"hello",null));
		assertEquals(0,a.count());
	}

	@Test void copyingTheCreationNonceStillRequiresTheAuthorToSignForTheNewRoom() {
		var source=replica();
		var copied=bob.signData(rule.genesis().getValue());
		var targetRule=new RoomLattice(copied,DIDKeyAuthorizer.CONVEX::safeAuthorises);
		assertEquals(rule.genesis().getValue(),targetRule.genesis().getValue());
		assertNotEquals(rule.roomID(),targetRule.roomID());
		var target=new Room(new Root<>(),targetRule);
		var original=rule.payload(DID.forKey(alice.getAccountKey()),10,"hello",null);
		var signed=alice.signData(original);
		var id=RoomLattice.postID(10,signed);
		source.mergeAt(signed,POSTS,id);
		assertNotNull(source.get(id));
		target.merge(source.value());
		target.merge(source.value().assoc(Keywords.GENESIS,copied));
		target.mergeAt(source.entriesBefore(null,1),POSTS);
		target.mergeAt(signed,POSTS,id);
		assertEquals(0,target.count());
		assertNull(target.value());

		var moved=original.assoc(1,targetRule.roomID());
		var altered=SignedData.create(alice.getAccountKey(),signed.getSignature(),Ref.get(moved));
		target.mergeAt(altered,POSTS,RoomLattice.postID(10,altered));
		assertEquals(0,target.count());

		var authorised=alice.signData(moved);
		var movedID=RoomLattice.postID(10,authorised);
		target.mergeAt(authorised,POSTS,movedID);
		assertNotEquals(id,movedID);
		assertEquals(source.get(id).text(),target.get(movedID).text());
		assertNull(target.get(id));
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
			a.mergeAt(b.envelope(earlier),POSTS,earlier);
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
		storage.update(record -> record.assoc(POSTS,rule.entries(record).dissoc(old)));
		draft.sync();
		assertNull(live.get(old));
		assertNotNull(live.get(added));
		assertNotNull(live.get(concurrent));
		assertEquals(live.value(),draft.value());
		// Eviction is local. An explicit later delivery can restore the post.
		live.mergeAt(original,POSTS,old);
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
		live.mergeAt(draft.envelope(shared),POSTS,shared);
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
			assertEquals(restored.genesis().getSignature().slice(48,64),restored.roomID());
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
