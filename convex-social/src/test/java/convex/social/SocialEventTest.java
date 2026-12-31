package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.CVMEncoder;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Blob;
import convex.core.data.Format;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBigInteger;
import convex.core.data.prim.CVMLong;
import convex.lattice.MergeConflictException;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;

class SocialEventTest {
	private final AKeyPair alice=AKeyPair.createSeeded(941);
	private final AKeyPair bob=AKeyPair.createSeeded(942);
	private final DIDKeyAuthorizer direct=DIDKeyAuthorizer.CONVEX;

	private AHashMap<Keyword,ACell> fields() {
		return Maps.of(Keywords.TYPE,SocialEvent.POST,SocialEvent.AUTHOR,DID.forKey(alice.getAccountKey()),
			SocialEvent.TS,0x010203040506L,SocialPost.TEXT,"Hello");
	}

	@Test void draftTransactionsAndForksPreserveEarlierPublications() {
		var draft=SocialEvent.draft(DID.forKey(alice.getAccountKey()),1,"first");
		var snapshot=draft.snapshot();
		var edit=draft.fork();
		edit.setText("second");
		draft.execute(e -> {
			e.setClassification(7);
			e.setTimestamp(2);
		});
		edit.sync();
		assertEquals(Strings.create("first"),snapshot.get(SocialEvent.TEXT));
		assertEquals(Strings.create("second"),draft.get(SocialEvent.TEXT));
		assertEquals(CVMLong.create(7),draft.get(SocialEvent.CLASSIFICATION));
		assertEquals(CVMLong.create(2),draft.get(SocialEvent.TS));
		var published=draft.sign(alice);
		assertSame(draft.value(),published.event().value());
		assertThrows(ReadOnlyCursorException.class,() -> published.event().setText("changed"));
		var next=published.event().fork();
		next.exclusive().execute(e -> e.setText("third"));
		assertNotEquals(published.indexKey(),next.sign(alice,direct).indexKey());
		assertEquals(Strings.create("second"),published.event().get(SocialEvent.TEXT));
		var conflict=draft.fork();
		conflict.setText("competing");
		draft.setText("changed");
		assertThrows(MergeConflictException.class,conflict::sync);
		assertEquals(Strings.create("changed"),draft.get(SocialEvent.TEXT));
	}

	@Test void signedDraftDefersSigningUntilPublicationAndBindsTheAuthor() {
		var destination=new Root<SignedData<AHashMap<ACell,ACell>>>();
		var author=DID.forKey(alice.getAccountKey());
		var signatures=new AtomicInteger();
		var draft=SocialEvent.draft(destination,author,direct,fields -> {
			signatures.incrementAndGet();
			return alice.signData(fields);
		});
		draft.execute(tx -> {
			var event=tx.component();
			event.put(SocialEvent.AUTHOR,author);
			event.put(Keywords.TYPE,SocialEvent.POST);
			event.setTimestamp(42);
			event.setText("draft");
		});
		draft.component().execute(e -> e.setText("ready"));
		assertNull(destination.get());
		assertEquals(0,signatures.get());
		draft.sync();
		var published=destination.get();
		assertEquals(1,signatures.get());
		assertEquals(Strings.create("ready"),published.getValue().get(SocialEvent.TEXT));
		assertEquals(SignedSocialEvent.indexKey(published),SignedSocialEvent.verifiedKey(published,direct));
		draft.component().put(SocialEvent.AUTHOR,DID.forKey(bob.getAccountKey()));
		assertThrows(IllegalArgumentException.class,draft::sync);
		assertSame(published,destination.get());
		assertEquals(1,signatures.get());
	}

	@Test void keyIncludesTheSignedEnvelopeHashAndOpaqueClassification() {
		var payload=fields().assoc(SocialEvent.CLASSIFICATION,CVMLong.create(0x89ab));
		var signed=alice.signData(payload);
		var event=SignedSocialEvent.fromSigned(signed,direct);
		assertSame(signed,event.value());
		assertEquals(payload,event.fields());
		assertEquals(24,event.indexKey().count());
		assertEquals("010203040506"+signed.getHash().toHexString().substring(0,32)+"89ab",event.indexKey().toHexString());
		var post=SignedSocialEvent.post(alice,0x010203040506L,"Hello");
		assertEquals(fields(),post.fields());
		assertTrue(post.indexKey().toHexString().endsWith("0000"));
		assertEquals(post.indexKey(),SignedSocialEvent.verifiedKey(alice.signData(fields()),direct));
	}

	@Test void bulkAdmissionChecksEveryKeyByteAndHandlesSlicedBlobs() {
		var fields=fields().assoc(SocialEvent.TS,CVMLong.create(0xffff_ffff_ffffL))
			.assoc(SocialEvent.CLASSIFICATION,CVMLong.create(65535));
		var signed=alice.signData(fields);
		var id=SignedSocialEvent.indexKey(signed);
		byte[] padded=new byte[SignedSocialEvent.ID_BYTES+1];
		id.getBytes(padded,1);
		assertTrue(SignedSocialEvent.accepts(Blob.wrap(padded,1,SignedSocialEvent.ID_BYTES),signed,direct));
		assertFalse(SignedSocialEvent.accepts(Blob.EMPTY,signed,direct));
		for (int i=0;i<SignedSocialEvent.ID_BYTES;i++) {
			byte[] bytes=id.getBytes();
			bytes[i]^=1;
			assertFalse(SignedSocialEvent.accepts(Blob.wrap(bytes),signed,direct));
		}
		assertThrows(IllegalArgumentException.class,() ->
			new SignedSocialEvent(new Root<>(signed),SignedSocialEvent.post(alice,0,"other").indexKey(),direct));
	}

	@Test void signedTransactionPublishesOneChangeToTheUnsignedView() {
		var event=SignedSocialEvent.post(alice,123,"visible");
		var slot=new SignedSocialEvent(new Root<>(),event.indexKey(),direct);
		var view=slot.event();
		var changes=new AtomicInteger();
		try (var watch=view.getWatcher().watch((before,after) -> changes.incrementAndGet())) {
			assertNull(view.get());
			slot.execute(tx -> {
				tx.merge(event.value());
				assertNull(view.get());
			});
			assertEquals(event.fields(),view.get());
			assertThrows(ReadOnlyCursorException.class,() -> view.setText("changed"));
			slot.merge(event.value());
			assertEquals(1,changes.get());
		}
	}

	@Test void sameEnvelopeCanBeIndexedTwiceAndLinkedWithoutCopyingTheParent() throws Exception {
		var post=SignedSocialEvent.post(alice,42,"a".repeat(4096));
		var key=post.indexKey();
		var feed=Index.create(key,post.value());
		var room=new Root<>(Index.<Blob,SignedData<?>>create(key,null));
		var slot=new SignedSocialEvent(room.path(key),key,direct);
		var decoded=(SignedData<?>)CVMEncoder.INSTANCE.decodeMultiCell(Format.encodeMultiCell(feed.get(key),true));
		assertEquals(key,SignedSocialEvent.fromSigned(decoded,direct).indexKey());
		slot.merge(decoded);
		assertEquals(feed.get(key),room.get().get(key));
		var link=Keyword.intern("reply-to");
		var reply=SignedSocialEvent.fromSigned(alice.signData(fields().assoc(link,key)),direct);
		assertEquals(key,reply.fields().get(link));
		assertEquals(1,room.get().count());
	}

	@Test void indexOrdersUnsignedTimeThenHash() {
		var first=SignedSocialEvent.post(alice,0,"first");
		var one=SignedSocialEvent.post(alice,1L<<47,"one");
		var two=SignedSocialEvent.post(bob,1L<<47,"two");
		var last=SignedSocialEvent.post(alice,0xffff_ffff_ffffL,"last");
		var entries=Index.<Blob,SignedData<?>>none();
		for (var e:new SignedSocialEvent[]{last,two,first,one}) entries=entries.assoc(e.indexKey(),e.value());
		assertEquals(4,entries.count());
		assertEquals(first.indexKey(),entries.entryAt(0).getKey());
		assertEquals(last.indexKey(),entries.entryAt(3).getKey());
		var smaller=one.value().getHash().compareTo(two.value().getHash())<0?one:two;
		assertEquals(smaller.indexKey(),entries.entryAt(1).getKey());
	}

	@Test void malformedAndUnauthorisedEventsCannotFillASlot() {
		var original=SignedSocialEvent.post(alice,10,"original");
		var target=new SignedSocialEvent(new Root<>(),original.indexKey(),direct);
		var forged=SignedData.create(alice.getAccountKey(),original.value().getSignature(),Ref.get(fields()));
		assertNull(SignedSocialEvent.verifiedKey(forged,direct));
		assertNull(SignedSocialEvent.verifiedKey(bob.signData(fields()),direct));
		assertNull(target.merge(fields()));
		assertNull(target.merge(alice.signData(fields())));
		assertNull(target.merge(forged));
		assertNull(target.fields());
		assertThrows(IllegalArgumentException.class,() -> new SignedSocialEvent(new Root<>(),Blob.EMPTY,direct));
		assertThrows(IllegalArgumentException.class,() -> SignedSocialEvent.fromSigned(alice.signData(Blob.EMPTY),direct));
		assertThrows(IllegalArgumentException.class,() -> SignedSocialEvent.post(alice,-1,"past"));
		assertThrows(IllegalArgumentException.class,() -> SignedSocialEvent.post(alice,1L<<48,"future"));
		assertThrows(IllegalArgumentException.class,() -> SignedSocialEvent.post(alice,0," "));
		assertThrows(IllegalArgumentException.class,() -> SignedSocialEvent.post(alice,0,"x".repeat(32769)));
		for (var tag:new ACell[]{null,CVMLong.create(-1),CVMLong.create(65536),Blob.EMPTY}) {
			assertNull(SignedSocialEvent.verifiedKey(alice.signData(fields().assoc(SocialEvent.CLASSIFICATION,tag)),direct));
		}
		assertNotNull(SignedSocialEvent.verifiedKey(alice.signData(fields()
			.assoc(SocialEvent.TS,CVMBigInteger.wrap(BigInteger.ONE))
			.assoc(SocialEvent.CLASSIFICATION,CVMBigInteger.wrap(BigInteger.valueOf(65535)))),direct));
	}

	@Test void venueAuthorityIsIndependentOfTheEventAndItsKey() {
		var agent=Strings.create("did:convex:13");
		var signed=bob.signData(fields().assoc(SocialEvent.AUTHOR,agent));
		DIDKeyAuthorizer venue=(did,key) -> agent.equals(did) && bob.getAccountKey().equals(key);
		var event=SignedSocialEvent.fromSigned(signed,venue);
		assertThrows(IllegalArgumentException.class,() -> SignedSocialEvent.fromSigned(signed,direct));
		assertNull(new SignedSocialEvent(new Root<>(),event.indexKey(),direct).merge(signed));
		assertSame(signed,new SignedSocialEvent(new Root<>(),event.indexKey(),venue).merge(signed));
	}

	@Test void forkAndReplayPreserveTheCompleteEvent() {
		var event=SignedSocialEvent.post(alice,42,"Hello");
		var slot=new SignedSocialEvent(new Root<>(),event.indexKey(),direct);
		var before=slot.snapshot();
		var draft=slot.fork();
		draft.merge(event.value());
		assertNull(slot.fields());
		slot.merge(event.value());
		draft.sync();
		assertNull(before.fields());
		assertSame(event.value(),slot.merge(event.value()));
		var other=SignedSocialEvent.post(bob,42,"Hello");
		assertSame(event.value(),slot.merge(other.value()));
		assertThrows(MergeConflictException.class,() -> slot.reconciler().merge(null,event.value(),other.value()));
	}
}
