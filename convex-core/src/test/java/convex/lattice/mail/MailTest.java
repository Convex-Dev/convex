package convex.lattice.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.ECIES;
import convex.core.crypto.Ed25519Signature;
import convex.core.cvm.CVMEncoder;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.BlobTree;
import convex.core.data.Format;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.exceptions.BadFormatException;
import convex.lattice.LatticeHost;
import convex.lattice.Regions;
import convex.lattice.SingleRegion;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.Root;

/** The mail components: atomic sends, open, receive and hosting. */
public class MailTest {

	@Test void applicationAndMailboxViewsRejectIncompatibleContainersWithoutCreatingState() {
		var root=new Root<ACell>();
		var app=new Regions(root.<Index<Keyword,ACell>>path());
		var mail=app.create(Mail.KEY_MAIL,(AForkableCursor<AHashMap<ACell,Index<ABlob,SignedData<ACell>>>> region) ->
			Mail.connect(region,null));
		var inbox=mail.mailbox(BOB_DID);
		assertTrue(inbox.deposited().isEmpty());
		assertNull(root.get());
		var envelope=MailEnvelope.plain(ALICE,BOB_DID,ALICE_DID,100,Strings.intern("hello"));
		for (ACell bad:List.<ACell>of(Strings.intern("not an index"),Maps.empty(),Index.of(Mail.KEY_MAIL,Index.none()))) {
			root.set(bad);
			assertThrows(IllegalStateException.class,inbox::deposited);
			assertThrows(IllegalStateException.class,() -> mail.send(envelope));
			assertSame(bad,root.get());
		}
		var other=Keyword.intern("other");
		root.set(Index.of(other,Strings.intern("opaque")));
		mail.send(envelope);
		assertEquals(List.of(envelope),inbox.deposited());
		assertEquals(Strings.intern("opaque"),((Index<?,?>)root.get()).get(other));
	}

	@Test void defaultReceiptAuthorityKeepsHostedSubjectsDistinct() {
		var agent=BOB_DID.append(":g:scout");
		var sibling=BOB_DID.append(":g:research");
		var mail=Mail.create((owner,value) -> BOB.signData(value));
		var letter=MailEnvelope.plain(ALICE,agent,ALICE_DID,100,Strings.create("Hello"));
		mail.send(letter);
		mail.mailbox(agent).receive(letter);
		var copy=Mail.create();
		copy.merge(mail.value());
		assertTrue(copy.mailbox(agent).isReceived(letter));
		assertEquals(agent,copy.mailbox(agent).receipts().get(0).did());
		copy.merge(mail.value().assoc(sibling,mail.value().get(agent)));
		assertTrue(copy.mailbox(sibling).receipts().isEmpty());
		var strict=Mail.create(DIDKeyAuthorizer.STRICT,null);
		strict.merge(mail.value());
		assertTrue(strict.mailbox(agent).receipts().isEmpty());
	}

	/** Identity resolution and signing share one explicit mapping, including indirect DIDs. */
	@Test void oneSignerServesMultipleOwnersAcrossForksAndTransactions() {
		var bob=Strings.create("did:convex:42");
		var carol=Strings.create("did:convex:43");
		var keys=Map.of(bob,BOB,carol,CAROL);
		DIDKeyAuthorizer authorizer=(did,key) -> keys.containsKey(did)
			&& keys.get(did).getAccountKey().equals(key);
		var mail=Mail.create(authorizer,(owner,value) -> keys.get(owner).signData(value));
		var first=MailEnvelope.plain(ALICE,bob,ALICE_DID,100,Strings.create("one"));
		var second=MailEnvelope.plain(ALICE,carol,ALICE_DID,101,Strings.create("two"));
		mail.send(first);
		mail.send(second);
		var draft=mail.fork();
		draft.execute(tx -> {
			tx.mailbox(bob).receive(first);
			tx.mailbox(carol).receive(second);
		});
		assertFalse(mail.mailbox(bob).isReceived(first));
		draft.sync();
		assertTrue(mail.mailbox(bob).isReceived(first));
		assertTrue(mail.mailbox(carol).isReceived(second));
		assertEquals(BOB.getAccountKey(),mail.mailbox(bob).receipts().get(0).signed().getAccountKey());
		assertEquals(CAROL.getAccountKey(),mail.mailbox(carol).receipts().get(0).signed().getAccountKey());
	}

	@Test void laterReceiptSigningFailureLeavesTheWholeBatchUnchanged() {
		List<BiFunction<ACell,ACell,SignedData<ACell>>> signers=List.of(
			(owner,value) -> null,
			(owner,value) -> ALICE.signData(value),
			(owner,value) -> BOB.signData(Strings.create("different payload")),
			(owner,value) -> SignedData.create(BOB.getAccountKey(),Ed25519Signature.ZERO,BOB.signData(value).getValueRef()),
			(owner,value) -> { throw new IllegalStateException("Signer unavailable"); });
		for (var signer:signers) {
			var signatures=new AtomicInteger();
			var mail=Mail.create((owner,value) -> signatures.incrementAndGet()==1
				?BOB.signData(value):signer.apply(owner,value));
			var first=MailEnvelope.plain(ALICE,BOB_DID,ALICE_DID,100,Strings.create("one"));
			var second=MailEnvelope.plain(ALICE,BOB_DID,ALICE_DID,101,Strings.create("two"));
			mail.send(first);
			mail.send(second);
			var before=mail.value();
			assertThrows(IllegalStateException.class,() -> mail.mailbox(BOB_DID).receive(first,second));
			assertEquals(2,signatures.get(),"The first receipt was prepared before the second failed");
			assertSame(before,mail.value());
		}
	}

	/** The only visible commit contains the entire batch, even after a competing deposit. */
	@Test void receiptBatchRetriesWithoutResigningAndPreservesConcurrentDeposits() {
		var first=MailEnvelope.plain(ALICE,BOB_DID,ALICE_DID,100,Strings.create("one"));
		var second=MailEnvelope.plain(ALICE,BOB_DID,ALICE_DID,101,Strings.create("two"));
		var concurrent=MailEnvelope.plain(ALICE,BOB_DID,ALICE_DID,102,Strings.create("concurrent"));
		var initial=Index.<ABlob,SignedData<ACell>>of(first.key(),first.signed(),second.key(),second.signed());
		var commits=new AtomicInteger();
		var signatures=new AtomicInteger();
		var root=new Root<>(initial) {
			@Override protected boolean install(Index<ABlob,SignedData<ACell>> held,
					Index<ABlob,SignedData<ACell>> value) {
				assertSame(first.signed(),get().get(first.key()));
				assertSame(second.signed(),get().get(second.key()));
				assertNotNull(MailReceipt.parse(value.get(first.key())));
				assertNotNull(MailReceipt.parse(value.get(second.key())));
				if (commits.incrementAndGet()==1) set(held.assoc(concurrent.key(),concurrent.signed()));
				return super.install(held,value);
			}
		};
		var inbox=new Mailbox(root,BOB_DID,DIDKeyAuthorizer.CONVEX,(owner,value) -> {
			assertSame(initial,root.get(),"All signing precedes the first commit attempt");
			signatures.incrementAndGet();
			return BOB.signData(value);
		});
		var receipts=inbox.receive(first,second);
		assertEquals(2,commits.get());
		assertEquals(2,signatures.get());
		assertSame(receipts.get(0).signed(),root.get().get(first.key()));
		assertSame(receipts.get(1).signed(),root.get().get(second.key()));
		assertEquals(List.of(concurrent),inbox.deposited());
		// Repeated delivery and empty batches perform no commit and retain exact storage.
		var before=root.get();
		var repeated=new Mailbox(root,BOB_DID,DIDKeyAuthorizer.CONVEX,(owner,value) -> BOB.signData(value));
		repeated.receive(first,second);
		assertTrue(repeated.receive(List.of()).isEmpty());
		assertSame(before,root.get());
		assertEquals(2,commits.get());
	}

	@Test void batchReceiptsStayWithinForkAndEnclosingTransactionBoundaries() {
		var mail=Mail.create((owner,value) -> BOB.signData(value));
		var first=MailEnvelope.plain(ALICE,BOB_DID,ALICE_DID,100,Strings.create("one"));
		var second=MailEnvelope.plain(ALICE,BOB_DID,ALICE_DID,101,Strings.create("two"));
		mail.send(first);
		mail.send(second);
		var inbox=mail.mailbox(BOB_DID);
		var before=mail.value();
		assertThrows(IllegalStateException.class,() -> mail.execute(draft -> {
			draft.mailbox(BOB_DID).receive(first,second);
			assertSame(before,mail.value());
			throw new IllegalStateException("Abort enclosing transaction");
		}));
		assertSame(before,mail.value());
		var fork=inbox.fork();
		fork.receive(first,second);
		assertTrue(fork.isReceived(first));
		assertTrue(fork.isReceived(second));
		assertSame(before,mail.value());
		fork.sync();
		assertTrue(inbox.isReceived(first));
		assertTrue(inbox.isReceived(second));
		var absent=new Mailbox(new Root<>(),BOB_DID,DIDKeyAuthorizer.CONVEX,null);
		assertTrue(absent.receive(List.of()).isEmpty());
		assertNull(absent.value());
	}

	static final AKeyPair ALICE=AKeyPair.createSeeded(42001);
	static final AKeyPair BOB=AKeyPair.createSeeded(42002);
	static final AKeyPair CAROL=AKeyPair.createSeeded(42003);

	static final AString ALICE_DID=DID.forKey(ALICE.getAccountKey());
	static final AString BOB_DID=DID.forKey(BOB.getAccountKey());
	static final AString CAROL_DID=DID.forKey(CAROL.getAccountKey());

	static final ECIES.Decryptor BOB_READS=ECIES.createDecryptor(BOB);
	static final ECIES.Decryptor ALICE_READS=ECIES.createDecryptor(ALICE);


	/** An empty standalone region. */
	static Root<AHashMap<ACell,Index<ABlob,SignedData<ACell>>>> region() {
		return Root.create(Maps.empty());
	}

	static MailEnvelope aliceToBob(long issuedAt, String text) {
		return MailEnvelope.seal(ALICE,BOB_DID,BOB.getAccountKey(),ALICE_DID,issuedAt,
			Maps.of(MailEnvelope.CONTENT,Strings.create(text)));
	}

	@SuppressWarnings("unchecked")
	static String content(MailMessage message) {
		return ((AHashMap<Keyword,ACell>)message.payload()).get(MailEnvelope.CONTENT).toString();
	}

	/** A batch send commits all recipient entries together; no send state lives on the draft instance. */
	@Test void sendsCommitTogetherAndSurviveRebinding() {
		var region=region();
		Mail mail=Mail.connect(region,(owner,value) -> ALICE.signData(value));
		var first=aliceToBob(1000,"one");
		var second=MailEnvelope.plain(ALICE,CAROL_DID,ALICE_DID,1001,Strings.create("two"));
		var before=mail.value();
		mail.execute(draft -> {
			draft.send(first);
			draft.send(second);
			assertSame(before,mail.value());
		});
		assertEquals(2,mail.value().count());
		Mail rebound=mail.rebind(region);
		assertEquals(List.of(first),rebound.mailbox(BOB_DID).deposited());
		assertEquals(List.of(second),rebound.mailbox(CAROL_DID).deposited());
		// A fresh component over a saved snapshot needs no separate sender state.
		Mail restored=Mail.connect(Cursors.root(mail.value()),null);
		assertEquals(List.of(first),restored.mailbox(BOB_DID).deposited());
		var committed=mail.value();
		mail.send(first);
		assertSame(committed,mail.value(),"repeated sends must not duplicate a deposit");
	}

	@Test void abortedSendsLeaveNoStateToPublish() {
		Mail mail=Mail.create((owner,value) -> ALICE.signData(value));
		var envelope=aliceToBob(1000,"abandoned");
		var before=mail.value();
		assertThrows(IllegalStateException.class,() -> mail.execute(draft -> {
			draft.send(envelope);
			throw new IllegalStateException("abort");
		}));
		mail.sync();
		assertSame(before,mail.value());
		assertTrue(mail.mailbox(BOB_DID).deposited().isEmpty());
	}

	/** A concurrent deposit before the commit merges with a send, without running it again. */
	@Test void aConcurrentDepositMergesWithASend() {
		var envelope=aliceToBob(1000,"send");
		var concurrent=MailEnvelope.plain(ALICE,CAROL_DID,ALICE_DID,1002,Strings.create("concurrent"));
		var armed=new AtomicBoolean();
		var root=new Root<AHashMap<ACell,Index<ABlob,SignedData<ACell>>>>(Maps.empty()) {
			@Override public AHashMap<ACell,Index<ABlob,SignedData<ACell>>> updateAndGet(
					UnaryOperator<AHashMap<ACell,Index<ABlob,SignedData<ACell>>>> update) {
				if (armed.compareAndSet(true,false)) {
					// Another writer deposits before the transaction can commit.
					super.set(get().assoc(CAROL_DID,Index.create(concurrent.key(),concurrent.signed())));
				}
				return super.updateAndGet(update);
			}
		};
		Mail mail=Mail.connect(root,(owner,value) -> ALICE.signData(value));
		armed.set(true);
		var attempts=new AtomicInteger();
		mail.execute(draft -> {
			attempts.incrementAndGet();
			draft.send(envelope);
		});
		assertEquals(1,attempts.get());
		assertEquals(List.of(envelope),mail.mailbox(BOB_DID).deposited());
		assertEquals(List.of(concurrent),mail.mailbox(CAROL_DID).deposited());
	}

	/** The mailbox is the sole send state; sync cannot recreate a deliberately removed deposit. */
	@Test void liveSyncDoesNotRecreateRemovedDeposits() {
		var region=region();
		Mail mail=Mail.connect(region,(owner,value) -> ALICE.signData(value));
		mail.send(aliceToBob(1000,"removed"));
		AHashMap<ACell,Index<ABlob,SignedData<ACell>>> empty=Maps.empty();
		region.set(empty);
		mail.sync();
		assertSame(empty,mail.value());
	}

	/** Fork publication reconciles sends and receipts through the same lattice entry. */
	@Test void forkedSendsPublishOnceAndCannotResurrectReceiptedMail() {
		var region=region();
		Mail mail=Mail.connect(region,(owner,value) -> ALICE.signData(value));
		var envelope=aliceToBob(1000,"fork");
		var fork=mail.fork();
		fork.send(envelope);
		assertTrue(mail.mailbox(BOB_DID).deposited().isEmpty());
		fork.sync();
		assertEquals(List.of(envelope),mail.mailbox(BOB_DID).deposited());
		Mail bob=Mail.connect(region,(owner,value) -> BOB.signData(value));
		bob.mailbox(BOB_DID).receive(envelope);
		var next=aliceToBob(1001,"next");
		fork.send(next);
		fork.sync();
		assertTrue(mail.mailbox(BOB_DID).isReceived(envelope));
		assertEquals(List.of(next),mail.mailbox(BOB_DID).deposited());
		assertSame(mail.value(),fork.sync());
	}

	@Test
	public void testSendOpenReceive() {
		// One region shared by both parties: a node holding Bob's mailbox
		var region=region();
		Mail alice=Mail.connect(region,(owner,value) -> ALICE.signData(value));
		MailEnvelope envelope=aliceToBob(1000,"hello bob");
		Hash hash=alice.send(envelope);
		assertEquals(envelope.hash(),hash);
		assertEquals(List.of(envelope),alice.mailbox(BOB_DID).deposited());

		Mail bob=Mail.connect(region,(owner,value) -> BOB.signData(value));
		Mailbox inbox=bob.mailbox(BOB_DID);
		assertEquals(List.of(envelope),inbox.deposited());

		List<MailMessage> messages=inbox.open(BOB_READS);
		assertEquals(1,messages.size());
		MailMessage message=messages.get(0);
		assertEquals(hash,message.hash());
		assertEquals(ALICE_DID,message.from());
		assertTrue(message.fromAuthorised());
		assertTrue(message.encrypted());
		assertEquals("hello bob",content(message));

		// Nobody else can open it
		assertTrue(inbox.open(ALICE_READS).isEmpty());

		List<MailReceipt> receipts=inbox.receive(inbox.deposited());
		assertEquals(1,receipts.size());
		assertEquals(BOB.getAccountKey(),receipts.get(0).signed().getAccountKey());
		assertTrue(inbox.deposited().isEmpty());
		assertTrue(inbox.isReceived(envelope));
		assertTrue(alice.mailbox(BOB_DID).isReceived(envelope));

		// A later deposit of the same envelope is absorbed by the receipt
		alice.mailbox(BOB_DID).deposit(envelope);
		assertTrue(inbox.deposited().isEmpty());
		alice.send(envelope);
		assertTrue(alice.mailbox(BOB_DID).isReceived(envelope));
		assertEquals(1,inbox.receipts().size());
	}

	@Test
	public void testMisfiledReceiptDoesNotConfirmDelivery() {
		// Alice sends two messages; Bob receipts the first
		var region=region();
		Mail alice=Mail.connect(region,(owner,value) -> ALICE.signData(value));
		MailEnvelope first=aliceToBob(1000,"one");
		MailEnvelope second=aliceToBob(1001,"two");
		alice.send(first);
		alice.send(second);
		Mail bob=Mail.connect(region,(owner,value) -> BOB.signData(value));
		MailReceipt receipt=bob.mailbox(BOB_DID).receive(first).get(0);
		assertTrue(alice.mailbox(BOB_DID).isReceived(first));
		assertEquals(List.of(second),alice.mailbox(BOB_DID).deposited());

		// A peer files Bob's genuine receipt under the second message's key. The register
		// is bound to its key, so the receipt is invalid there and the message survives
		AHashMap<ACell,Index<ABlob,SignedData<ACell>>> attack=
			Maps.of(BOB_DID,Index.create(second.key(),receipt.signed()));
		AHashMap<ACell,Index<ABlob,SignedData<ACell>>> before=region.get();
		assertSame(before,bob.merge(attack));
		assertEquals(List.of(second),bob.mailbox(BOB_DID).deposited());
		assertFalse(bob.mailbox(BOB_DID).isReceived(second));
		assertTrue(alice.mailbox(BOB_DID).isReceived(first));
		assertEquals(List.of(second),alice.mailbox(BOB_DID).deposited());

		// Nor does it take root where no mailbox is held
		Mail fresh=Mail.create();
		fresh.merge(attack);
		assertTrue(fresh.mailbox(BOB_DID).deposited().isEmpty());
		assertTrue(fresh.mailbox(BOB_DID).receipts().isEmpty());
	}

	/** The encoded message is a flat buffer, but its ciphertext is a CAD3 value. */
	@Test
	public void testEncryptedMailAcrossBlobChunks() throws BadFormatException {
		String text="x".repeat(Blob.CHUNK_LENGTH+1);
		MailEnvelope original=aliceToBob(1000,text);
		Blob wire=Format.encodeMultiCell(original.signed(),true);
		MailEnvelope received=MailEnvelope.parse(CVMEncoder.INSTANCE.decodeMultiCell(wire));
		assertNotNull(received);
		assertInstanceOf(BlobTree.class,received.body());
		assertTrue(received.signed().checkSignature());
		assertEquals(original.open(BOB_READS),received.open(BOB_READS));
	}

	@Test
	public void testReceiveNeedsAuthorisedSigner() {
		Mail alice=Mail.create((owner,value) -> ALICE.signData(value));
		MailEnvelope envelope=aliceToBob(1000,"hello bob");
		alice.send(envelope);
		Mailbox bobsInboxSeenByAlice=alice.mailbox(BOB_DID);
		assertThrows(IllegalStateException.class,() -> bobsInboxSeenByAlice.receive(envelope));
		assertEquals(1,bobsInboxSeenByAlice.deposited().size());
	}

	@Test
	public void testRewrappedCiphertextIsRejected() {
		MailEnvelope genuine=aliceToBob(1000,"hello bob");
		// Carol lifts Alice's ciphertext into an envelope claiming to be from Carol
		MailEnvelope rewrapped=MailEnvelope.create(CAROL,BOB_DID,CAROL_DID,1000,true,genuine.body());
		assertThrows(BadFormatException.class,() -> rewrapped.open(BOB_READS));

		Mail mail=Mail.create((owner,value) -> BOB.signData(value));
		mail.mailbox(BOB_DID).deposit(rewrapped);
		mail.mailbox(BOB_DID).deposit(genuine);
		List<MailMessage> messages=mail.mailbox(BOB_DID).open(BOB_READS);
		assertEquals(1,messages.size());
		assertEquals(genuine.hash(),messages.get(0).hash());

		// Carol re-wraps the ciphertext claiming to be Alice: the binding holds, so it
		// opens, but her signature is not authorised for Alice's DID
		MailEnvelope impersonating=MailEnvelope.create(CAROL,BOB_DID,ALICE_DID,1000,true,genuine.body());
		mail.mailbox(BOB_DID).deposit(impersonating);
		messages=mail.mailbox(BOB_DID).open(BOB_READS);
		assertEquals(2,messages.size());
		MailMessage forged=messages.stream().filter(m -> m.hash().equals(impersonating.hash())).findFirst().orElseThrow();
		assertEquals(ALICE_DID,forged.from());
		assertEquals(CAROL.getAccountKey(),forged.signer());
		assertFalse(forged.fromAuthorised());
		MailMessage real=messages.stream().filter(m -> m.hash().equals(genuine.hash())).findFirst().orElseThrow();
		assertTrue(real.fromAuthorised());
	}

	@Test
	public void testUnattributedEnvelope() {
		AKeyPair ephemeral=AKeyPair.generate();
		MailEnvelope envelope=MailEnvelope.seal(ephemeral,BOB_DID,BOB.getAccountKey(),null,1000,
			Maps.of(MailEnvelope.CONTENT,Strings.create("anonymous")));
		assertNull(envelope.from());

		Mail mail=Mail.create((owner,value) -> BOB.signData(value));
		mail.mailbox(BOB_DID).deposit(envelope);
		List<MailMessage> messages=mail.mailbox(BOB_DID).open(BOB_READS);
		assertEquals(1,messages.size());
		assertNull(messages.get(0).from());
		assertFalse(messages.get(0).fromAuthorised());
		assertEquals(ephemeral.getAccountKey(),messages.get(0).signer());
		assertEquals("anonymous",content(messages.get(0)));

		// A plain body needs no decryptor
		MailEnvelope plain=MailEnvelope.plain(ALICE,BOB_DID,ALICE_DID,1001,Strings.create("public notice"));
		assertFalse(plain.encrypted());
		mail.mailbox(BOB_DID).deposit(plain);
		assertEquals(1,mail.mailbox(BOB_DID).open().size());
		assertEquals(2,mail.mailbox(BOB_DID).open(BOB_READS).size());
	}

	@Test
	public void testTwoRootsConverge() {
		var aliceRegion=region();
		var bobRegion=region();
		Mail alice=Mail.connect(aliceRegion,(owner,value) -> ALICE.signData(value));
		Mail bob=Mail.connect(bobRegion,(owner,value) -> BOB.signData(value));
		MailEnvelope envelope=aliceToBob(1000,"hello bob");
		alice.send(envelope);

		// Bob's node merges Alice's region: the envelope arrives
		bob.merge(aliceRegion.get());
		Mailbox inbox=bob.mailbox(BOB_DID);
		assertEquals(1,inbox.open(BOB_READS).size());
		inbox.receive(inbox.deposited());

		// Alice's node merges Bob's region: the receipt replaces the body in the same entry
		assertEquals(List.of(envelope),alice.mailbox(BOB_DID).deposited());
		alice.merge(bobRegion.get());
		assertTrue(alice.mailbox(BOB_DID).isReceived(envelope));
		assertTrue(alice.mailbox(BOB_DID).deposited().isEmpty());
		assertEquals(1,alice.mailbox(BOB_DID).receipts().size());

		// Live sync leaves the receipt unchanged
		alice.sync();
		assertEquals(bobRegion.get(),aliceRegion.get());
	}

	/**
	 * A root application holding the mail region, as a node holds it. Registered as a
	 * fork, its working state takes incoming mail and its sync publishes to the host.
	 */
	private static final class HostedRoot extends SingleRegion<Mail> {
		HostedRoot(AForkableCursor<Index<Keyword,ACell>> cursor,BiFunction<ACell,ACell,SignedData<ACell>> signer) {
			super(cursor,Mail.KEY_MAIL,(AForkableCursor<AHashMap<ACell,Index<ABlob,SignedData<ACell>>>> region) ->
				Mail.connect(region,signer));
		}
		private HostedRoot(AForkableCursor<Index<Keyword,ACell>> cursor,HostedRoot source) {
			super(cursor,source);
		}
		@Override public HostedRoot rebind(AForkableCursor<Index<Keyword,ACell>> cursor) {
			return new HostedRoot(cursor,this);
		}
		@Override public HostedRoot fork() {
			return (HostedRoot)super.fork();
		}
	}

	@Test
	public void testHostedApplicationPublishesToHost() {
		LatticeHost<Index<Keyword,ACell>> host=LatticeHost.create();
		HostedRoot app=host.addApplication(new HostedRoot(host.cursor(),(owner,value) -> ALICE.signData(value)).fork());
		Mail mail=app.component();
		mail.send(aliceToBob(1000,"hello bob"));
		assertNotNull(app.value().get(Mail.KEY_MAIL),"working state holds the region");
		assertNull(host.cursor().get().get(Mail.KEY_MAIL),"host root waits for the application's sync");
		app.sync();
		assertNotNull(host.cursor().get().get(Mail.KEY_MAIL),"host root holds the region after sync");
		host.sync();
		assertNotNull(host.cursor().get().get(Mail.KEY_MAIL),"host root still holds the region");

		// Incoming mail, whole or at a mailbox's path, reaches the working state through the mail region
		MailEnvelope again=aliceToBob(1001,"again");
		host.merge(Index.of(Mail.KEY_MAIL,Maps.of(BOB_DID,Index.create(again.key(),again.signed()))));
		assertEquals(2,mail.mailbox(BOB_DID).deposited().size());
		MailEnvelope toCarol=MailEnvelope.plain(ALICE,CAROL_DID,ALICE_DID,1002,Strings.create("hello carol"));
		host.mergeAt(Index.create(toCarol.key(),toCarol.signed()),Mail.KEY_MAIL,CAROL_DID);
		assertEquals(List.of(toCarol),mail.mailbox(CAROL_DID).deposited());
		var before=app.value();
		host.mergeAt(Index.create(toCarol.key(),toCarol.signed()),Mail.KEY_MAIL,Strings.create("not a did"));
		assertSame(before,app.value());
		assertEquals(1,((AHashMap<?,?>)host.cursor().get().get(Mail.KEY_MAIL)).count(),"incoming mail waits for the application's sync");
	}

	@Test
	public void testHostedRegion() {
		var app=new Regions(Cursors.root(Index.<Keyword,ACell>none()));
		// Anyone may deposit; the region signs Bob's receipts
		Mail mail=app.create(Mail.KEY_MAIL,(AForkableCursor<AHashMap<ACell,Index<ABlob,SignedData<ACell>>>> region) ->
			Mail.connect(region,(owner,value) -> BOB.signData(value)));
		MailEnvelope envelope=aliceToBob(1000,"hello bob");
		mail.send(envelope);
		app.sync();

		Index<Keyword,ACell> published=app.value();
		assertNotNull(published.get(Mail.KEY_MAIL));
		@SuppressWarnings("unchecked")
		AHashMap<ACell,ACell> region=(AHashMap<ACell,ACell>)published.get(Mail.KEY_MAIL);
		assertNotNull(region.get(BOB_DID));

		Mailbox inbox=mail.mailbox(BOB_DID);
		assertEquals("hello bob",content(inbox.open(BOB_READS).get(0)));
		inbox.receive(inbox.deposited());
		app.sync();
		assertTrue(mail.mailbox(BOB_DID).deposited().isEmpty());
	}
}
