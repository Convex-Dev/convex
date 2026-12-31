package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.CVMEncoder;
import convex.core.cvm.Keywords;
import convex.core.data.AString;
import convex.core.data.Format;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;

class SocialAppTest {
	private final AKeyPair key=AKeyPair.createSeeded(883);
	private final AString owner=DID.forKey(key.getAccountKey());
	private final AString agent=owner.append(":u:alice:g:scout");
	private final AtomicInteger signatures=new AtomicInteger();
	private final Social social=Social.create((did,value) -> {
		signatures.incrementAndGet();
		return key.signData(value);
	},() -> CVMLong.create(10));
	private final SocialUser user=social.user(agent);

	@Test void eachSectionBindsItsTypeSubjectAndPublicationTime() throws Exception {
		social.execute(graph -> {
			var draft=graph.user(agent);
			draft.feed().post("Hi");
			draft.profile().setName("Scout");
			draft.follows().follow(owner);
			assertTrue(social.value().isEmpty());
		});
		assertEquals(4,signatures.get());
		assertEquals(3,user.value().count());
		for (var kind:Declaration.KINDS) {
			var signed=(SignedData<?>)user.value().get(kind.key);
			assertTrue(signed.checkSignature());
			assertEquals(key.getAccountKey(),signed.getAccountKey());
			var data=(convex.core.data.AHashMap<?,?>)signed.getValue();
			assertEquals(agent,data.get(Keywords.OWNER));
			assertEquals(kind.type,data.get(Keywords.TYPE));
			assertEquals(CVMLong.create(10),data.get(SocialEvent.TS));
			assertNotNull(data.get(kind.payload));
		}
		var encoded=Format.encodeMultiCell(social.value(),true);
		var replica=Social.create(null,() -> CVMLong.ZERO);
		replica.merge(CVMEncoder.INSTANCE.decodeMultiCell(encoded));
		assertEquals(social.value(),replica.value());
		assertEquals(Set.of(owner),replica.user(agent).follows().getActive());
		assertEquals(Strings.create("Scout"),replica.user(agent).profile().name());
		assertEquals(1,replica.user(agent).feed().count());
		assertNull(user.getOwnerKey());
		assertEquals(key.getAccountKey(),social.user(owner).getOwnerKey());
	}

	@Test void sameMillisecondPostsAreDistinctAndRepliesAreSigned() {
		var feed=user.feed();
		var first=feed.post("repeat");
		var second=feed.post("repeat");
		assertNotEquals(first,second);
		assertTrue(SignedSocialEvent.validID(first));
		assertEquals(11,feed.timestamp());
		assertEquals(CVMLong.create(10),feed.getPost(second).get(SocialEvent.TS));
		var reply=social.user(owner).feed().reply("answer",first,agent);
		var event=social.user(owner).feed().getPost(reply);
		assertEquals(first,event.get(SocialEvent.REPLY_TO));
		assertEquals(agent,event.get(SocialEvent.REPLY_DID));
		assertEquals(owner,event.get(SocialEvent.AUTHOR));
		assertThrows(IllegalArgumentException.class,() -> feed.post(" "));
		assertThrows(IllegalArgumentException.class,() -> feed.reply("answer",first.slice(0,5),agent));
		assertEquals(2,feed.count());
	}

	@Test void followsPreserveMetadataAndUnfollowWithdrawsTheEdge() {
		var follows=user.follows();
		var friend=owner.append(":u:bob");
		var relationship=Maps.of(Keyword.intern("label"),"gardening");
		follows.follow(owner);
		follows.execute(draft -> {
			draft.follow(friend);
			assertEquals(Maps.empty(),draft.get(friend));
			draft.put(friend,relationship);
			draft.follow(owner);
		});
		assertEquals(2,signatures.get());
		follows.follow(friend);
		assertEquals(relationship,follows.get(friend));
		assertEquals(Set.of(owner,friend),follows.getActive());
		assertTrue(follows.isFollowing(key.getAccountKey()));
		var prior=social.value();
		follows.unfollow(friend);
		follows.unfollow(key.getAccountKey());
		assertEquals(Maps.empty(),follows.value());
		social.merge(prior);
		assertEquals(Set.of(),follows.getActive());
		assertFalse(follows.isFollowing(friend));
	}

	@Test void invalidEditsAndFailedTransactionsPublishNothing() {
		assertThrows(IllegalArgumentException.class,() -> user.follows().follow(owner.append("/path")));
		assertThrows(IllegalArgumentException.class,() -> user.follows().put(owner,null));
		assertThrows(IllegalArgumentException.class,() -> social.execute(graph -> {
			var draft=graph.user(agent);
			draft.feed().post("Rolled back");
			draft.profile().setName(" ");
		}));
		assertTrue(social.value().isEmpty());
	}

	@Test void updatesDoNotResignSiblings() {
		user.profile().setName("Scout");
		var profile=user.value().get(SocialLattice.KEY_PROFILE);
		user.feed().post("hello");
		var feed=user.feed().value();
		user.follows().follow(owner);
		assertSame(feed,user.feed().value());
		assertSame(profile,user.value().get(SocialLattice.KEY_PROFILE));
		assertEquals(4,signatures.get());
	}

	@Test void explicitEmptyDeclarationsAreDistinctFromAbsence() {
		user.profile().clear();
		user.follows().clear();
		user.feed().events().clear();
		assertEquals(3,user.value().count());
		assertEquals(Set.of(),user.follows().getActive());
		assertEquals(Maps.empty(),user.profile().value());
		assertEquals(0,user.feed().count());
		assertEquals(3,signatures.get());
	}
}
