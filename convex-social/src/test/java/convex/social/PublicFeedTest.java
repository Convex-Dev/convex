package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.CVMEncoder;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.Blob;
import convex.core.data.Format;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;

class PublicFeedTest {
	private static final Keyword EVENTS=Keyword.intern("events");
	private final AKeyPair alice=AKeyPair.createSeeded(951);
	private final AKeyPair bob=AKeyPair.createSeeded(952);
	private final SignedSocialEvent first=SignedSocialEvent.post(alice,10,"first");
	private final SignedSocialEvent second=SignedSocialEvent.post(bob,20,"second");
	private final AtomicInteger signatures=new AtomicInteger();
	private final PublicFeed feed=new PublicFeed(new Root<>(),DID.forKey(alice.getAccountKey()),DIDKeyAuthorizer.CONVEX,
		value -> { signatures.incrementAndGet(); return alice.signData(value); },() -> 100);
	private final PublicFeed replica=PublicFeed.replica(feed.ownerDID(),DIDKeyAuthorizer.CONVEX);

	@Test void repostKeepsTheOriginalSignatureAndOneOwnerSignsTheBatch() throws Exception {
		feed.events().execute(draft -> {
			assertEquals(second.indexKey(),draft.include(second.value()));
			draft.include(first.value());
			assertNull(feed.value());
			assertEquals(0,signatures.get());
		});
		var declaration=feed.value();
		assertEquals(1,signatures.get());
		assertEquals(100,feed.timestamp());
		assertTrue(declaration.checkSignature());
		assertEquals(alice.getAccountKey(),declaration.getAccountKey());
		assertEquals(feed.ownerDID(),declaration.getValue().get(Keywords.OWNER));
		assertEquals(first.indexKey(),feed.events().value().entryAt(0).getKey());
		assertEquals(Index.create(second.indexKey(),second.value()),feed.events().entriesBefore(null,1));
		assertEquals(Index.create(first.indexKey(),first.value()),feed.events().entriesBefore(second.indexKey(),5));
		assertSame(second.value(),feed.events().get(second.indexKey()));
		feed.events().include(second.value());
		assertSame(declaration,feed.value());
		assertEquals(1,signatures.get());

		var decoded=CVMEncoder.INSTANCE.decodeMultiCell(Format.encodeMultiCell(declaration,true));
		assertSame(decoded,replica.merge(decoded));
		assertEquals(2,replica.events().count());
		var repost=replica.events().get(second.indexKey());
		assertEquals(bob.getAccountKey(),repost.getAccountKey());
		assertEquals(second.indexKey(),SignedSocialEvent.verifiedKey(repost,DIDKeyAuthorizer.CONVEX));
		assertThrows(ReadOnlyCursorException.class,() -> replica.events().remove(first.indexKey()));
		assertSame(decoded,replica.merge(declaration));
	}

	@Test void anEmptyDeclarationIsDifferentFromSilenceAndSupersedesTheWholeSet() {
		assertNull(feed.value());
		assertEquals(-1,feed.timestamp());
		feed.events().clear();
		var empty=feed.value();
		assertNotNull(empty);
		assertTrue(empty.checkSignature());
		assertSame(empty,replica.merge(empty));
		feed.events().include(second.value());
		var published=feed.value();
		assertEquals(101,feed.timestamp());
		replica.merge(published);
		var snapshot=replica.snapshot();
		feed.events().remove(second.indexKey());
		assertEquals(102,feed.timestamp());
		assertSame(feed.value(),replica.merge(feed.value()));
		assertEquals(0,replica.events().count());
		assertEquals(1,snapshot.events().count());
		assertSame(feed.value(),replica.merge(published));
		assertSame(feed.value(),replica.merge(empty));
		assertSame(feed.value(),replica.merge(null));
		assertEquals(0,replica.events().count());
		assertEquals(3,signatures.get());
	}

	@Test void subsetsAndMismatchedOwnersCannotClaimCompleteness() {
		feed.events().include(first.value());
		feed.events().include(second.value());
		var all=feed.value();
		var subset=all.getValue().assoc(EVENTS,Index.create(first.indexKey(),first.value()));
		var tampered=SignedData.create(alice.getAccountKey(),all.getSignature(),Ref.get(subset));
		assertNull(replica.merge(tampered));
		assertNull(replica.merge(subset));
		assertNull(replica.merge(first.value()));
		assertNull(replica.mergeAt(first.value(),EVENTS,first.indexKey()));
		assertNull(replica.merge(bob.signData(all.getValue())));
		assertNull(replica.merge(alice.signData(all.getValue().assoc(Keywords.OWNER,DID.forKey(bob.getAccountKey())))));
		assertNull(replica.merge(alice.signData(all.getValue().dissoc(EVENTS))));
		assertNull(replica.merge(alice.signData(all.getValue().assoc(Keywords.TYPE,SocialEvent.POST))));
		assertNull(replica.merge(alice.signData(all.getValue().assoc(SocialEvent.TS,CVMLong.create(-1)))));
		assertSame(all,replica.merge(all));
	}

	@Test void aValidFeedSignatureCannotAdmitInvalidEvents() {
		feed.events().include(first.value());
		var before=replica.merge(feed.value());
		feed.events().include(second.value());
		var next=feed.value().getValue();
		var fake=bob.signData(first.fields());
		assertThrows(IllegalArgumentException.class,() -> feed.events().include(fake));
		var fakeKey=SignedSocialEvent.indexKey(fake);
		var entries=feed.events().value();
		for (ACell bad:new ACell[]{entries.assoc(fakeKey,fake),entries.assoc(second.indexKey(),first.value()),
				entries.assoc(Blob.EMPTY,second.value()),entries.assoc(second.indexKey(),null),
				entries.assoc(second.indexKey(),Maps.empty()),Maps.empty()}) {
			assertSame(before,replica.merge(alice.signData(next.assoc(EVENTS,bad))));
			assertEquals(1,replica.events().count());
		}
		assertSame(feed.value(),replica.merge(feed.value()));
	}

	@Test void failedBatchLeavesNoPartialDeclaration() {
		var fake=bob.signData(first.fields());
		assertThrows(IllegalArgumentException.class,() -> feed.events().execute(tx -> {
			tx.include(first.value());
			tx.include(fake);
		}));
		assertNull(feed.value());
		assertEquals(0,signatures.get());
	}

	@Test void conflictingDeclarationsStayWholeThroughTiesAndRelayForks() {
		var device=new PublicFeed(new Root<>(),feed.ownerDID(),DIDKeyAuthorizer.CONVEX,alice::signData,() -> 100);
		feed.events().include(first.value());
		device.events().include(second.value());
		var held=replica.merge(feed.value());
		assertSame(held,replica.merge(device.value()));
		assertNull(replica.events().get(second.indexKey()));
		var fork=replica.fork();
		feed.events().clear();
		fork.merge(feed.value());
		device.events().include(first.value());
		device.events().remove(second.indexKey());
		replica.merge(device.value());
		fork.sync();
		assertSame(device.value(),replica.value());
		var downstream=PublicFeed.replica(feed.ownerDID(),DIDKeyAuthorizer.CONVEX);
		assertSame(device.value(),downstream.merge(replica.value()));
		assertEquals(1,downstream.events().count());
	}

	@Test void unsignedForkReconcilesConcurrentLocalSelectionsBeforeSigning() {
		var draft=feed.events().fork();
		draft.include(first.value());
		feed.events().include(second.value());
		assertEquals(1,signatures.get());
		draft.sync();
		assertEquals(2,feed.events().count());
		assertEquals(2,signatures.get());
		assertSame(feed.value(),replica.merge(feed.value()));
		assertEquals(2,replica.events().count());
	}

	@Test void aNewPublicationOnlyVerifiesChangedEvents() {
		var checks=new AtomicInteger();
		DIDKeyAuthorizer counting=(did,key) -> {
			if (key.equals(bob.getAccountKey())) checks.incrementAndGet();
			return DIDKeyAuthorizer.CONVEX.safeAuthorises(did,key);
		};
		var subscriber=PublicFeed.replica(feed.ownerDID(),counting);
		feed.events().execute(edit -> {
			for (int i=0;i<100;i++) edit.include(SignedSocialEvent.post(bob,1000+i,"post").value());
		});
		subscriber.merge(feed.value());
		assertEquals(100,checks.get());
		feed.events().include(second.value());
		subscriber.merge(feed.value());
		assertEquals(101,checks.get());
		feed.events().remove(second.indexKey());
		subscriber.merge(feed.value());
		assertEquals(101,checks.get());
		assertEquals(100,subscriber.events().count());
	}

	@Test void publishingAsAnIndirectDIDRequiresItsOwnAuthority() {
		var owner=Strings.create("did:convex:13");
		var authority=DIDKeyAuthorizer.CONVEX.or((did,key) -> owner.equals(did) && key.equals(alice.getAccountKey()));
		var publisher=new PublicFeed(new Root<>(),owner,authority,alice::signData,() -> 10);
		publisher.events().include(second.value());
		assertNull(PublicFeed.replica(owner,DIDKeyAuthorizer.CONVEX).merge(publisher.value()));
		assertSame(publisher.value(),PublicFeed.replica(owner,authority).merge(publisher.value()));
		var wrong=new PublicFeed(new Root<>(),owner,authority,bob::signData,() -> 10);
		assertThrows(IllegalStateException.class,() -> wrong.events().include(second.value()));
		assertNull(wrong.value());
	}
}
