package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.store.MemoryStore;
import convex.lattice.LatticeHost;
import convex.lattice.LocalLattice;
import convex.lattice.cursor.AForkableCursor;
import convex.node.NodeConfig;

/** Services keep private records of their own beside the node's, on the same terms. */
public class LocalRecordTest {
	private static final AKeyPair ALICE=AKeyPair.createSeeded(9201);
	private static final AKeyPair BOB=AKeyPair.createSeeded(9202);
	private static final Keyword NOTES=Keyword.intern("notes");
	private static final Keyword PLANS=Keyword.intern("plans");
	private static final Keyword TEXT=Keyword.intern("text");
	private static final AString HELLO=Strings.create("hello");

	private final AtomicInteger signatures=new AtomicInteger();

	private P2PApplication alice(LatticeHost<Index<Keyword,ACell>> host) {
		return host.addApplication(P2PApplication.connect(P2PLattice.ROOT,host,ALICE.getAccountKey(),
			(owner,value) -> {
				signatures.incrementAndGet();
				return ALICE.signData(value);
			},() -> CVMLong.create(100),DIDKeyAuthorizer.CONVEX));
	}

	private static AForkableCursor<AString> text(LocalRecord record) { return record.field(TEXT,Strings.EMPTY); }

	@SuppressWarnings("unchecked")
	private static AHashMap<Keyword,ACell> slot(LatticeHost<Index<Keyword,ACell>> host) {
		ACell signed=RT.getIn(host.value(),LocalLattice.KEY_LOCAL,ALICE.getAccountKey());
		return signed==null?null:((SignedData<AHashMap<Keyword,ACell>>)signed).getValue();
	}

	@Test void aRecordIsPrivateWorkUntilTheApplicationSyncsIt() {
		var host=LatticeHost.create();
		var app=alice(host);
		var notes=app.addLocal(NOTES);
		assertEquals(Strings.EMPTY,text(notes).get());
		text(notes).set(HELLO);
		assertEquals(HELLO,text(notes).get());
		assertNull(slot(host));
		assertEquals(0,signatures.get());

		app.syncHost();
		assertEquals(HELLO,RT.getIn(slot(host),NOTES,TEXT));
		assertEquals(1,signatures.get());
		app.syncHost();
		assertEquals(1,signatures.get(),"nothing changed, so nothing is signed");
	}

	@Test void aRecordIsKeptBesideTheNodesOwnAndSurvivesARestart() throws Exception {
		try (var store=new MemoryStore(); var host=LatticeHost.create(store)) {
			var app=alice(host);
			text(app.addLocal(NOTES)).set(HELLO);
			app.contacts().contacted(BOB.getAccountKey());
			app.syncHost();
			try (var reopened=LatticeHost.open(store)) {
				var restarted=alice(reopened);
				assertEquals(HELLO,text(restarted.addLocal(NOTES)).get());
				assertNotNull(restarted.contacts().get(BOB.getAccountKey()));
			}
		}
	}

	@Test void persistingTheApplicationStoresAddedRecords() throws Exception {
		try (var store=new MemoryStore(); var host=LatticeHost.create(store)) {
			var app=alice(host);
			var notes=app.addLocal(NOTES);
			text(notes).set(Strings.create("a note ".repeat(100)));
			app.persist(host::persist);
			assertNotNull(store.refForHash(notes.value().getHash()));
			assertEquals(0,signatures.get());
		}
	}

	@Test void noTwoServicesShareARecord() {
		var app=alice(LatticeHost.create());
		var notes=app.addLocal(NOTES);
		text(notes).set(HELLO);
		assertThrows(IllegalArgumentException.class,() -> app.addLocal(NOTES));
		assertThrows(IllegalArgumentException.class,() -> app.addLocal(P2PLattice.KEY_P2P),"the node's own");
		assertEquals(Strings.EMPTY,text(app.addLocal(PLANS)).get());
		assertEquals(HELLO,text(notes).get());
	}

	@Test void aNodeWithoutAKeyKeepsNone() {
		var host=LatticeHost.create();
		var relay=host.addApplication(P2PApplication.connect(P2PLattice.ROOT,host));
		assertThrows(IllegalStateException.class,() -> relay.addLocal(NOTES));
	}

	@Test void aRecordIsNeitherPublishedNorAccepted() {
		var host=LatticeHost.create();
		var app=alice(host);
		text(app.addLocal(NOTES)).set(HELLO);
		app.syncHost();
		var root=host.cursor().get();
		assertFalse(app.project(root).containsKey(LocalLattice.KEY_LOCAL));

		// Not even from another copy of the same node
		var otherHost=LatticeHost.create();
		alice(otherHost).merge(root);
		assertNull(slot(otherHost));
	}

	/** Another node can ask for anything in the store it is served from, by hash. */
	@Test void aRecordIsNotInTheStoreOtherNodesAreServedFrom() throws Exception {
		try (var service=P2PService.open(new MemoryStore(),NodeConfig.port(-1),ALICE)) {
			var node=service.node();
			var host=node.getNodeServer().getHost();
			AString note=Strings.create("a note ".repeat(100));
			var notes=node.getApplication().addLocal(NOTES);
			text(notes).set(note);
			notes.sync();
			node.createRoom(BOB,"Gardening");
			node.propagationGroup().processSnapshot(host.value());

			var served=node.propagationGroup().getStore();
			assertNotNull(served.refForHash(node.getApplication().project(host.value()).getHash()));
			for (ACell kept:new ACell[] {note,host.value()}) {
				assertNotNull(host.store().refForHash(kept.getHash()));
				assertNull(served.refForHash(kept.getHash()));
			}
		}
	}

	@Test void servicesSyncingAtOnceKeepEachOthersRecords() {
		var host=LatticeHost.create();
		var app=alice(host);
		var notes=app.addLocal(NOTES);
		var plans=app.addLocal(PLANS);
		for (int i=0; i<200; i++) {
			var value=Strings.create("edit "+i);
			var other=CompletableFuture.runAsync(() -> {
				text(plans).set(value);
				plans.sync();
			});
			text(notes).set(value);
			notes.sync();
			other.join();
			assertEquals(value,RT.getIn(slot(host),NOTES,TEXT));
			assertEquals(value,RT.getIn(slot(host),PLANS,TEXT));
		}
	}
}
