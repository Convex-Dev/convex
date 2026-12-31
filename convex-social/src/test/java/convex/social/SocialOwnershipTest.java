package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;

/** Owner-aware capabilities are shared by every view, independently of authority. */
public class SocialOwnershipTest {

	private static final AKeyPair ALICE=AKeyPair.createSeeded(8471);
	private static final AKeyPair BOB=AKeyPair.createSeeded(8472);
	private static final AString A=Strings.create("did:convex:101");
	private static final AString B=Strings.create("did:convex:102");

	@Test void oneSignerServesMultipleDIDsAcrossForksTransactionsAndRotation() {
		var keys=new ConcurrentHashMap<ACell,AKeyPair>();
		keys.put(A,ALICE);
		keys.put(B,BOB);
		var time=new AtomicReference<>(CVMLong.create(100));
		DIDKeyAuthorizer authority=(did,key) -> keys.containsKey(did) && keys.get(did).getAccountKey().equals(key);
		var social=Social.create(authority,(owner,value) -> {
			var key=keys.get(owner);
			return key==null?null:key.signData(value);
		},time::get);
		for (var did:List.of(A,B)) social.user(did).feed().post("baseline");
		var aView=social.user(A);
		var fork=social.fork();
		time.set(CVMLong.create(200));
		for (var did:List.of(A,B)) fork.user(did).feed().post("draft");
		time.set(CVMLong.create(300));
		for (var did:List.of(A,B)) social.user(did).feed().post("concurrent");
		fork.sync();
		for (var did:List.of(A,B)) {
			assertEquals(2,social.user(did).feed().count());
			var envelope=social.user(did).feed().value();
			assertEquals(keys.get(did).getAccountKey(),envelope.getAccountKey());
			assertTrue(envelope.checkSignature());
		}

		// Rotation changes the resolver, not the existing component tree.
		keys.put(A,BOB);
		aView.feed().post("rotated");
		assertEquals(BOB.getAccountKey(),aView.feed().value().getAccountKey());
		// A transaction view retains the same owner-aware signer and clock.
		time.set(CVMLong.create(400));
		social.execute(draft -> {
			var post=draft.user(B).feed().post("transaction view");
			assertEquals(time.get(),draft.user(B).feed().getPost(post).get(SocialEvent.TS));
			assertEquals(2,social.user(B).feed().count());
		});
		assertEquals(3,social.user(B).feed().count());
		keys.remove(A);
		var before=social.value();
		assertThrows(IllegalStateException.class,() -> aView.feed().post("unavailable"));
		assertSame(before,social.value());
	}

	@Test void relayAndWrongSignerCannotAuthorButCanSelectExistingEnvelopes() {
		DIDKeyAuthorizer authority=(did,key) -> A.equals(did) && ALICE.getAccountKey().equals(key);
		var left=Social.create(authority,(owner,value) -> ALICE.signData(value),() -> CVMLong.create(100));
		var right=Social.create(authority,(owner,value) -> ALICE.signData(value),() -> CVMLong.create(200));
		left.user(A).feed().post("left");
		right.user(A).feed().post("right");
		var relay=Social.create(authority,null,() -> CVMLong.ZERO);
		relay.merge(left.value());
		var before=relay.value();
		relay.merge(right.value());
		assertEquals(right.value(),relay.value());
		assertThrows(IllegalStateException.class,() -> relay.user(A).feed().post("no authority"));
		var wrong=Social.create(authority,(owner,value) -> BOB.signData(value),() -> CVMLong.ZERO);
		wrong.merge(before);
		wrong.merge(right.value());
		assertEquals(right.value(),wrong.value());
		assertThrows(IllegalArgumentException.class,() -> wrong.user(A).feed().post("wrong key"));
		assertSame(right.user(A).feed().value(),relay.user(A).feed().value());
	}

	@Test void failedSigningDuringReconciliationIsAtomic() {
		var fail=new AtomicBoolean();
		var social=Social.create((owner,value) -> {
			if (fail.get()) throw new IllegalStateException("Unavailable key service");
			return ALICE.signData(value);
		},() -> CVMLong.ONE);
		var feed=social.user(ALICE.getAccountKey()).feed();
		feed.post("live");
		var fork=feed.events().fork();
		fork.include(SignedSocialEvent.post(BOB,20,"draft").value());
		var live=social.value();
		var draft=fork.value();
		fail.set(true);
		assertThrows(IllegalStateException.class,fork::sync);
		assertSame(live,social.value());
		assertSame(draft,fork.value());
		fail.set(false);
		fork.sync();
		assertEquals(2,feed.count());
	}
}
