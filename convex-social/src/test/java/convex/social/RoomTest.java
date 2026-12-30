package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Ref;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.etch.EtchStore;
import convex.lattice.LatticeHost;
import convex.lattice.cursor.Root;

class RoomTest {
	private final AKeyPair alice=AKeyPair.createSeeded(921);
	private final AKeyPair bob=AKeyPair.createSeeded(922);
	private final AtomicLong time=new AtomicLong(10);
	private final RoomLattice rule=new RoomLattice(RoomLattice.newID(),DIDKeyAuthorizer.CONVEX::safeAuthorises);

	private Room replica() { return new Room(new Root<>(),rule,time::get); }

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
		b.mergeAt(a.envelope(first),first);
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
		copy.merge(relay.entriesBefore(null,2));
		copy.merge(relay.entriesBefore(page.getLast().id(),2));
		assertEquals(relay.value(),copy.value());
	}

	@Test void venueAttestsToAnAgentAndReplyCanArriveFirst() {
		var agent=Strings.create("research-agent");
		var writers=new RoomLattice(rule.roomID(),(actor,key) ->
			agent.equals(actor)?bob.getAccountKey().equals(key):DIDKeyAuthorizer.CONVEX.safeAuthorises(actor,key));
		var a=new Room(new Root<>(),writers,time::get);
		var question=a.post(alice,"result?");
		var answer=a.post(agent,bob::signData,"42",question);
		var b=new Room(new Root<>(),writers);
		b.mergeAt(a.envelope(answer),answer);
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
		var wrongRoom=new Room(new Root<>(),new RoomLattice(RoomLattice.newID(),(actor,key) -> true));
		wrongRoom.merge(a.value());
		wrongRoom.mergeAt(signed,id);
		assertEquals(0,wrongRoom.count());
		var restricted=new Room(new Root<>(),new RoomLattice(rule.roomID(),(actor,key) -> false));
		restricted.merge(a.value());
		assertEquals(0,restricted.count());
		var b=replica();
		assertNull(b.merge(signed));
		var malformed=alice.signData(Vectors.of("not a post"));
		var malformedID=RoomLattice.postID(10,malformed);
		var wrongTime=RoomLattice.postID(11,signed);
		b.merge(Index.of(id,signed,badID,forged,malformedID,malformed,wrongTime,signed,Blob.EMPTY,signed));
		b.mergeAt(malformed,id);
		b.mergeAt(signed,wrongTime);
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
			assertFalse(rule.path(id).checkForeign(bad));
			a.mergeAt(bad,id);
			a.merge(Index.of(id,bad));
			assertEquals(0,a.count());
		}
		assertThrows(IllegalArgumentException.class,() -> a.post(actor,bob::signData,"hello",null));
		assertEquals(0,a.count());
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
			a.mergeAt(b.envelope(earlier),earlier);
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
		var storage=new Root<Index<Blob,ACell>>();
		var live=new Room(storage,rule);
		var old=live.post(alice,"old");
		var original=live.envelope(old);
		var draft=live.fork();
		var added=draft.post(alice,"from draft");
		var concurrent=live.post(bob,"concurrent");
		storage.update(index -> index.dissoc(old));
		draft.sync();
		assertNull(live.get(old));
		assertNotNull(live.get(added));
		assertNotNull(live.get(concurrent));
		assertEquals(live.value(),draft.value());
		// Eviction is local. An explicit later delivery can restore the post.
		live.mergeAt(original,old);
		assertNotNull(live.get(old));
	}

	@Test void reconciliationDoesNotRepeatAdmission() {
		var checks=new AtomicInteger();
		var live=new Room(new Root<>(),new RoomLattice(rule.roomID(),(actor,key) -> {
			checks.incrementAndGet();
			return DIDKeyAuthorizer.CONVEX.safeAuthorises(actor,key);
		}));
		var draft=live.fork();
		var shared=draft.post(alice,"same entry on both sides");
		live.mergeAt(draft.envelope(shared),shared);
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
			id=room.post(alice,"a".repeat(9000));
			host.checkpoint();
		}
		try (var store=EtchStore.create(file);
				var host=LatticeHost.open(rule.zero(),store)) {
			var saved=new Room(host.cursor(),rule);
			var other=replica();
			other.merge(saved.value());
			assertEquals(DID.forKey(alice.getAccountKey()),other.get(id).actor());
			assertEquals(9000,other.get(id).text().count());
		}
	}
}
