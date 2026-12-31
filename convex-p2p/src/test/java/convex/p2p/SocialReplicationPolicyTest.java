package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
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
import convex.lattice.cursor.Root;
import convex.social.PublicRooms;
import convex.social.Social;
import convex.social.SocialLattice;

class SocialReplicationPolicyTest {

	@Test void directoryAndIdentityCoexistWithIndependentSocialVersions() {
		var venue=AKeyPair.createSeeded(7819);
		var node=AKeyPair.createSeeded(7820);
		var principal=DID.forKey(venue.getAccountKey());
		var agent=principal.append(":u:alice:g:scout");
		var identity=P2PLattice.createIdentity(Strings.create("Venue"),Vectors.of(node.getAccountKey()),null,500);
		var info=P2PLattice.createNodeInfo(Vectors.empty(),Strings.create("Node"),Strings.create("test"),null,600);
		var directory=Index.<Keyword,ACell>of(Keywords.ID,P2PLattice.createSignedIdentity(venue,identity),
			Keywords.P2P,Index.of(Keywords.NODES,P2PLattice.createSignedEntry(node,info)));

		// Each publisher starts from the same complete graph and changes just one section.
		var base=Social.create((did,value) -> venue.signData(value),() -> CVMLong.create(100));
		base.user(agent).profile().setName("Original");
		base.user(agent).feed().post("First");
		base.user(agent).follows().follow(principal);
		var feed=Social.create((did,value) -> venue.signData(value),() -> CVMLong.create(200));
		var follows=Social.create((did,value) -> venue.signData(value),() -> CVMLong.create(300));
		var profile=Social.create((did,value) -> venue.signData(value),() -> CVMLong.create(400));
		for (var publisher:List.of(feed,follows,profile)) publisher.merge(base.value());
		var post=feed.user(agent).feed().post("Second");
		follows.user(agent).follows().unfollow(principal);
		profile.user(agent).profile().setName("Scout");

		var left=application();
		var right=application();
		left.pinSocial(agent);
		right.pinSocial(agent);
		var withDirectory=directory.assoc(Social.KEY_SOCIAL,profile.value());
		left.merge(withDirectory);
		left.mergeAt(follows.value().get(agent),Social.KEY_SOCIAL,agent);
		left.mergeAt(feed.user(agent).feed().value(),Social.KEY_SOCIAL,agent,SocialLattice.KEY_FEED);
		right.mergeAt(feed.value(),Social.KEY_SOCIAL);
		right.mergeAt(follows.value(),Social.KEY_SOCIAL);
		right.merge(withDirectory);
		assertEquals(left.value(),right.value());

		var received=left.social().user(agent);
		assertEquals(Strings.create("Scout"),received.profile().name());
		assertTrue(received.follows().getActive().isEmpty());
		assertNotNull(received.feed().getPost(post));
		assertEquals(200,received.feed().timestamp());
		assertEquals(profile.value().get(agent).get(SocialLattice.KEY_PROFILE),received.value().get(SocialLattice.KEY_PROFILE));
		assertEquals(follows.value().get(agent).get(SocialLattice.KEY_FOLLOWING),received.value().get(SocialLattice.KEY_FOLLOWING));
		assertEquals(feed.user(agent).feed().value(),received.feed().value());
		assertEquals(identity,left.identity(venue.getAccountKey()).getIdentity());
		assertTrue(left.directory().records().containsKey(node.getAccountKey()));
		assertFalse(left.social().user(principal).exists());
	}

	@Test void privateContactsAndPublicFollowsUseTheSameExactDIDIndependently() {
		var alice=AKeyPair.createSeeded(7821);
		var venue=AKeyPair.createSeeded(7822);
		var principal=DID.forKey(venue.getAccountKey());
		var agent=principal.append(":u:bob:g:scout");
		var book=AddressBook.bind(new Root<>());
		var app=application();
		var follows=app.social(alice).user(alice.getAccountKey()).follows();
		book.put(agent,Maps.of(Keywords.NAME,"My research contact"));
		assertFalse(app.policy().desiredOwners().contains(agent));
		assertNull(book.get(principal));

		follows.follow(agent);
		assertEquals(Maps.empty(),follows.get(agent));
		assertTrue(app.policy().desiredOwners().contains(agent));
		assertFalse(app.policy().desiredOwners().contains(principal));
		var publisher=Social.create(venue);
		publisher.user(agent).profile().setName("Scout");
		app.mergeAt(publisher.value(),Social.KEY_SOCIAL);
		assertEquals(Strings.create("Scout"),app.social().user(agent).profile().name());
		follows.unfollow(agent);
		assertNull(RT.getIn(app.project(app.value()),Social.KEY_SOCIAL,agent));
		assertEquals(Strings.create("My research contact"),book.get(agent).get(Keywords.NAME));
	}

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
