package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.Maps;
import convex.core.data.prim.CVMLong;

class FeedComponentTest {
	@Test void repostRetainsOriginalEnvelopeAndIsIndependentOfWithdrawal() {
		var alice=AKeyPair.createSeeded(484);
		var bob=AKeyPair.createSeeded(485);
		var feeds=Social.create((did,value) ->
			(did.equals(DID.forKey(alice.getAccountKey()))?alice:bob).signData(value),() -> CVMLong.ONE);
		var a=feeds.user(alice.getAccountKey()).feed();
		var b=feeds.user(bob.getAccountKey()).feed();
		var id=a.post("Hello");
		var original=a.events().get(id);
		assertEquals(id,b.events().include(original));
		a.events().remove(id);
		assertNull(a.getPost(id));
		assertSame(original,b.events().get(id));
		assertEquals(alice.getAccountKey(),original.getAccountKey());
		assertEquals(bob.getAccountKey(),b.value().getAccountKey());
	}

	@Test void signerCannotSubstituteAnotherPost() {
		var alice=AKeyPair.createSeeded(486);
		var social=Social.create((did,value) -> alice.signData(value.assoc(SocialEvent.TEXT,convex.core.data.Strings.create("changed"))),
			() -> CVMLong.ONE);
		assertThrows(IllegalArgumentException.class,() -> social.user(alice.getAccountKey()).feed().post("requested"));
		assertEquals(Maps.empty(),social.value());
	}
}
