package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.LatticeHost;
import convex.social.PublicRooms;
import convex.social.Social;

class SocialReplicationPolicyTest {

	@Test void receivingAndReplayingFollowedOwnerLeavesLocalIntentUnchanged() {
		var alice=AKeyPair.createSeeded(7812);
		var bob=AKeyPair.createSeeded(7813);
		var aliceDid=DID.forKey(alice.getAccountKey());
		var bobDid=DID.forKey(bob.getAccountKey());
		var host=LatticeHost.create();
		var application=host.addApplication(P2PApplication.connect(P2PLattice.NODE_ROOT,host));
		var local=application.social(alice);
		local.user(aliceDid).follows().follow(bobDid);
		var original=local.value().get(aliceDid);
		var publications=new AtomicInteger();
		host.attachPublisher(value -> { publications.incrementAndGet(); return value; });

		var remote=Social.create(bob);
		remote.user(bobDid).feed().post("Hello");
		var envelope=remote.value().get(bobDid);
		Index<Keyword,ACell> incoming=Index.of(Social.KEY_SOCIAL,Maps.of(bobDid,envelope));
		for (int delivery=0;delivery<2;delivery++) {
			application.merge(incoming);
			assertSame(remote.user(bobDid).feed().value(),local.user(bobDid).feed().value());
			// Receiving another owner's data must not re-sign or re-stamp our intent.
			assertSame(original,local.value().get(aliceDid));
			assertEquals(0,publications.get(),"Merge must not publish a local bookkeeping edit");
		}
	}

	/** An application whose clock moves on each reading, so posts keep the order they were made in. */
	private static P2PApplication application() {
		var host=LatticeHost.create();
		var time=new AtomicLong();
		return host.addApplication(P2PApplication.connect(P2PLattice.NODE_ROOT,host,null,null,
			() -> CVMLong.create(time.incrementAndGet()),DIDKeyAuthorizer.CONVEX));
	}

	private static ACell rooms(ACell root) { return RT.getIn(root,Keywords.APP,PublicRooms.KEY); }

	@Test void onlyJoinedRoomsAreAcceptedAndPublished() {
		var alice=AKeyPair.createSeeded(7814);
		var source=application();
		var wanted=source.rooms().create(alice,"Wanted");
		var other=source.rooms().create(alice,"Other");
		wanted.post(alice,"hello");
		assertEquals(Index.none(),rooms(source.project(source.value())),"Holding a room does not share it");
		assertTrue(source.policy().join(wanted.roomID()));
		var published=Index.of(wanted.roomID(),wanted.value());
		assertEquals(published,rooms(source.project(source.value())));

		var target=application();
		target.policy().join(wanted.roomID());
		target.merge(source.value());
		assertEquals(published,rooms(target.value()));
		target.mergeAt(other.value(),Keywords.APP,PublicRooms.KEY,other.roomID());
		assertNull(target.rooms().room(other.roomID()));
		assertThrows(IllegalArgumentException.class,() -> target.policy().join(Blob.EMPTY));
	}

	@Test void hostedAuthorsHaveIndependentProfiles() {
		var alice=AKeyPair.createSeeded(7817);
		var aliceDid=DID.forKey(alice.getAccountKey());
		var agent=aliceDid.append(":g:scout");
		var source=application();
		source.social(alice).user(aliceDid).profile().setName("Alice");
		var room=source.rooms().create(AKeyPair.createSeeded(7818),"Gardening");
		var post=room.post(agent,alice::signData,"Pruning time",null);
		source.policy().join(room.roomID());
		assertTrue(source.policy().desiredOwners().contains(agent));

		var target=application();
		target.policy().join(room.roomID());
		var renamed=RT.assocIn(source.value(),source.policy().social().value().get(aliceDid),Social.KEY_SOCIAL,agent);
		assertNull(RT.getIn(target.project(RT.ensureIndex(renamed)),Social.KEY_SOCIAL,agent));
		target.merge(renamed);
		assertEquals(agent,target.rooms().room(room.roomID()).get(post).actor());
		assertTrue(target.policy().social().value().isEmpty());
		source.social(agent,alice).user(agent).profile().setName("Scout");
		target.merge(source.value());
		assertEquals(Strings.create("Scout"),target.social().user(agent).profile().name());
		assertNull(target.social().user(aliceDid).profile().name());
	}

	/** One delivery can bring a room and the people in it, because the room's posts are judged first. */
	@Test void joiningARoomWantsTheAuthorsOfItsRecentPosts() {
		var alice=AKeyPair.createSeeded(7815);
		var bob=AKeyPair.createSeeded(7816);
		var aliceDid=DID.forKey(alice.getAccountKey());
		var bobDid=DID.forKey(bob.getAccountKey());
		var source=application();
		var social=source.social(alice);
		source.social(bob);
		social.user(aliceDid).profile().setName("Alice");
		social.user(bobDid).profile().setName("Bob");
		var room=source.rooms().create(alice,"Gardening");
		var id=room.roomID();
		source.policy().join(id);
		room.post(bob,"first");
		for (int i=0;i<SocialReplicationPolicy.RECENT_POSTS-1;i++) room.post(alice,"post "+i);

		var target=application();
		target.merge(source.value());
		assertTrue(target.policy().social().value().isEmpty());
		target.policy().join(id);
		target.merge(source.value());
		var people=target.policy().social();
		assertEquals(Strings.create("Alice"),people.user(aliceDid).profile().name());
		assertEquals(Strings.create("Bob"),people.user(bobDid).profile().name());
		assertTrue(target.policy().paths().contains(Vectors.of(Social.KEY_SOCIAL,bobDid)));

		room.post(alice,"one more");
		target.merge(source.value());
		assertFalse(target.policy().desiredOwners().contains(bobDid),"Only recent authors are wanted");
		assertTrue(target.policy().leave(id));
		assertFalse(target.policy().desiredOwners().contains(aliceDid));
	}
}
