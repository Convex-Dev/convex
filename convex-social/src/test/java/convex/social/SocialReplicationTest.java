package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.AString;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;

class SocialReplicationTest {
	private final AKeyPair key=AKeyPair.createSeeded(883);
	private final AString owner=DID.forKey(key.getAccountKey());
	private final Social source=Social.create((did,value) -> key.signData(value),() -> CVMLong.ONE);
	private final SocialUser user=source.user(owner);

	@Test void completeDeclarationsWithdrawAndSurviveOutOfOrderDelivery() {
		user.profile().setName("Alice");
		user.follows().follow(owner);
		var post=user.feed().post("Withdraw me");
		var old=source.value();
		user.feed().events().remove(post);
		user.follows().unfollow(owner);
		user.profile().clear();
		var latest=source.value();
		for (boolean reverse:new boolean[]{true,false}) {
			var replica=Social.create((did,value) -> { throw new AssertionError("Delivery cannot sign"); },() -> CVMLong.ZERO);
			replica.merge(reverse?latest:old);
			replica.merge(reverse?old:latest);
			assertEquals(latest,replica.value());
			var held=replica.value();
			replica.merge(old);
			assertSame(held,replica.value());
			assertEquals(0,replica.user(owner).feed().count());
			assertTrue(replica.user(owner).follows().getActive().isEmpty());
			assertNull(replica.user(owner).profile().name());
		}
	}

	@Test void equalTimestampKeepsDestinationAndAcceptsMissingSiblings() {
		user.profile().setName("Held");
		var other=Social.create((did,value) -> key.signData(value),() -> CVMLong.ONE);
		other.user(owner).profile().setName("Different");
		other.user(owner).feed().post("new section");
		source.merge(other.value());
		assertEquals(Strings.create("Held"),user.profile().name());
		assertSame(other.user(owner).feed().value(),user.feed().value());
	}
}
