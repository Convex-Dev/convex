package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AString;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.store.MemoryStore;
import convex.lattice.LatticeHost;
import convex.lattice.LocalLattice;
import convex.lattice.generic.KeyedLattice;
import convex.node.NodeConfig;
import convex.social.Social;

/** Policy tests need neither sockets nor temporary stores. */
public class P2PPolicyTest {

	private static final AKeyPair ALICE=AKeyPair.createSeeded(8481);
	private static final AKeyPair BOB=AKeyPair.createSeeded(8482);

	/** A previous configuration or another application can own other branches of the same host. */
	@Test void reopeningWithFewerRegionsRetainsTheOthersWithoutAnnouncingThem() throws Exception {
		var extra=Keyword.intern("example");
		var old=Index.of(Keywords.FS,Maps.empty(),Keywords.APP,Index.of(extra,Maps.empty()));
		var store=new MemoryStore();
		store.setRootData(old);
		try (var service=P2PService.open(store,NodeConfig.port(-1),ALICE)) {
			var node=service.node();
			var held=node.getCursor().get();
			assertNotNull(held.get(Keywords.FS));
			assertNotNull(RT.getIn(held,Keywords.APP,extra));
			var announced=node.propagationGroup().getAnnouncedCursor().get();
			assertNull(RT.getIn(announced,Keywords.FS));
			assertNull(RT.getIn(announced,Keywords.APP,extra));
			assertNotNull(node.getApplication().project(held).get(P2PLattice.KEY_P2P));
		}
	}

	@Test void multiKeySignerAndExplicitNodeIdentityKeepTheBoundOwnerRule() {
		var keys=Map.of(ALICE.getAccountKey(),ALICE,BOB.getAccountKey(),BOB);
		var signatures=new AtomicInteger();
		var host=LatticeHost.create();
		var app=host.addApplication(P2PApplication.connect(P2PLattice.ROOT,host,ALICE.getAccountKey(),
			(owner,value) -> {
				signatures.incrementAndGet();
				var key=keys.get(owner);
				return key==null?null:key.signData(value);
			},() -> CVMLong.create(123),DIDKeyAuthorizer.CONVEX));
		for (var key:keys.keySet()) app.identity(key).setIdentity(Strings.create("identity"),null,100);
		app.directory().publishOwnRecord(null);
		assertEquals(CVMLong.create(123),app.node(ALICE.getAccountKey()).getNodeInfo().get(P2PLattice.ID_TIMESTAMP));
		assertNull(app.node(BOB.getAccountKey()).getNodeInfo());
		assertEquals(3,signatures.get());
		// LWW relay selection never invokes a signer, even with local capability.
		var incoming=P2PLattice.createSignedIdentity(BOB,P2PLattice.createIdentity(Strings.create("updated"),null,null,200));
		app.mergeAt(incoming,P2PLattice.KEY_ID);
		assertEquals(3,signatures.get());
		assertEquals(Strings.create("updated"),app.identity(BOB.getAccountKey()).getIdentity().get(P2PLattice.ID_NAME));
		// A record placed under another owner's key is refused by the bound owner rule.
		var before=app.value();
		app.mergeAt(Maps.of(ALICE.getAccountKey(),incoming.get(BOB.getAccountKey())),P2PLattice.KEY_ID);
		assertSame(before,app.value());
	}

	/** A node record names the top-level regions its application serves. */
	@Test void publishedRecordAdvertisesServedRegions() {
		for (var root:new KeyedLattice[] {P2PLattice.ROOT,P2PLattice.NODE_ROOT,
				P2PLattice.ROOT.addLattice(LocalLattice.KEY_LOCAL,LocalLattice.LATTICE)}) {
			var host=LatticeHost.create();
			var app=host.addApplication(P2PApplication.connect(root,host,ALICE.getAccountKey(),
				(owner,value) -> ALICE.signData(value),() -> CVMLong.create(123),DIDKeyAuthorizer.CONVEX));
			app.directory().publishOwnRecord(null);
			ASet<Keyword> expected=Sets.of(P2PLattice.KEY_P2P,P2PLattice.KEY_ID,P2PLattice.KEY_KAD);
			if (root==P2PLattice.NODE_ROOT) expected=expected.conj(Social.KEY_SOCIAL).conj(Keywords.APP);
			assertEquals(expected,app.node(ALICE.getAccountKey()).getNodeInfo().get(Keywords.REGIONS));
		}
	}

	/** {@code :local} is never published, and never accepted, even signed by the node's own key. */
	@Test void localStateIsNeitherPublishedNorAccepted() {
		Keyword service=Keyword.intern("p2p");
		var own=LocalLattice.createSlot(ALICE,Maps.of(service,Maps.of(Keywords.TIMESTAMP,CVMLong.create(1))));
		var foreign=LocalLattice.setSlot(
			LocalLattice.createSlot(ALICE,Maps.of(service,Maps.of(Keywords.TIMESTAMP,CVMLong.create(2)))),
			BOB,Maps.of(service,Maps.of(Keywords.TIMESTAMP,CVMLong.create(3))));
		for (var root:new KeyedLattice[] {P2PLattice.ROOT,P2PLattice.ROOT.addLattice(LocalLattice.KEY_LOCAL,LocalLattice.LATTICE)}) {
			var host=LatticeHost.create();
			var app=host.addApplication(P2PApplication.connect(root,host,ALICE.getAccountKey(),
				(owner,value) -> ALICE.signData(value),() -> CVMLong.create(123),DIDKeyAuthorizer.CONVEX));
			app.directory().publishOwnRecord(null);
			host.cursor().update(r -> r.assoc(LocalLattice.KEY_LOCAL,own));

			var projected=app.project(host.cursor().get());
			assertNull(projected.get(LocalLattice.KEY_LOCAL));
			assertNotNull(projected.get(P2PLattice.KEY_P2P));

			app.merge(Index.of(LocalLattice.KEY_LOCAL,foreign));
			app.mergeAt(foreign,LocalLattice.KEY_LOCAL);
			app.mergeAt(foreign.get(BOB.getAccountKey()),LocalLattice.KEY_LOCAL,BOB.getAccountKey());
			assertSame(own,host.cursor().get(LocalLattice.KEY_LOCAL));
		}
	}

	/** {@code :regions} names shared regions only. */
	@Test void directoryAcceptsOnlySharedKeywordRegionSets() {
		var host=LatticeHost.create();
		var app=host.addApplication(P2PApplication.connect(P2PLattice.ROOT,host));
		AHashMap<Keyword,ACell> base=P2PLattice.createNodeInfo(Vectors.empty(),
			Strings.create("t"),Strings.create("v"),null,100);
		ACell[] invalid= {Vectors.of(Keywords.P2P),Sets.of(Strings.create("p2p")),Strings.create("p2p"),
			Sets.of(Keywords.P2P,LocalLattice.KEY_LOCAL)};
		for (ACell regions:invalid) {
			app.mergeAt(P2PLattice.createSignedEntry(AKeyPair.generate(),base.assoc(Keywords.REGIONS,regions)),
				P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
		}
		assertTrue(app.directory().refresh().isEmpty());

		ASet<Keyword> regions=Sets.of(Keywords.P2P,Social.KEY_SOCIAL);
		app.mergeAt(P2PLattice.createSignedEntry(BOB,base.assoc(Keywords.REGIONS,regions)),
			P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
		var records=app.directory().refresh();
		assertEquals(1,records.size());
		assertEquals(BOB.getAccountKey(),records.get(0).peerKey());
		assertEquals(regions,records.get(0).regions());
	}

	@Test void pointsOfPresenceMayBeOmittedButMalformedUpdatesAreRefused() {
		var host=LatticeHost.create();
		var app=host.addApplication(P2PApplication.connect(P2PLattice.ROOT,host));
		var legacy=P2PLattice.createNodeInfo(Vectors.empty(),null,null,null,100).dissoc(Keywords.POPS);
		app.mergeAt(P2PLattice.createSignedEntry(BOB,legacy),P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
		assertTrue(app.directory().refresh().getFirst().pointsOfPresence().isEmpty());

		var newer=legacy.assoc(Keywords.TIMESTAMP,CVMLong.create(101));
		for (ACell pops:new ACell[] {Sets.of(ALICE.getAccountKey()),Vectors.of(BOB.getAccountKey()),
				Vectors.of(ALICE.getAccountKey(),ALICE.getAccountKey())}) {
			var update=P2PLattice.createSignedEntry(BOB,newer.assoc(Keywords.POPS,pops));
			assertNull(app.directory().claimedOwner(new ACell[]{P2PLattice.KEY_P2P,P2PLattice.KEY_NODES},update));
			app.mergeAt(update,P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
			assertEquals(legacy,app.node(BOB.getAccountKey()).getNodeInfo());
		}
	}

	@Test void signedProfileCannotBeReassignedToAHostedIdentity() {
		var host=LatticeHost.create();
		var app=host.addApplication(P2PApplication.connect(P2PLattice.NODE_ROOT,host));
		var direct=DID.forKey(ALICE.getAccountKey());
		var agent=direct.append(":g:scout");
		assertTrue(DIDKeyAuthorizer.CONVEX.safeAuthorises(agent,ALICE.getAccountKey()));
		var social=app.social(direct,ALICE);
		social.user(direct).feed().post("owner");
		assertSame(social,app.social(agent,ALICE));
		app.pinSocial(agent);
		var signed=social.value().get(direct);
		social.merge(social.value().assoc(agent,signed));
		assertFalse(social.value().containsKey(agent));
		assertSame(signed,social.value().get(direct));
		social.user(agent).profile().setName("Scout");
		assertEquals(Strings.create("Scout"),social.user(agent).profile().name());
		assertNull(social.user(direct).profile().name());
	}

	@Test void registeredDIDsShareAnOwnerAwareSocialViewAndOneVerifier() {
		AString a=Strings.create("did:convex:201");
		AString b=Strings.create("did:convex:202");
		var keys=new ConcurrentHashMap<ACell,AKeyPair>();
		keys.put(a,ALICE);
		keys.put(b,BOB);
		DIDKeyAuthorizer authority=(did,key) -> keys.containsKey(did) && keys.get(did).getAccountKey().equals(key);
		var host=LatticeHost.create();
		var app=host.addApplication(P2PApplication.connect(P2PLattice.NODE_ROOT,host,null,null,
			() -> CVMLong.create(100),authority));
		var social=app.social(a,ALICE);
		assertSame(social,app.social(b,BOB));
		var aView=social.user(a);
		aView.feed().post("Alice");
		social.user(b).feed().post("Bob");
		assertEquals(ALICE.getAccountKey(),social.user(a).feed().value().getAccountKey());
		assertEquals(BOB.getAccountKey(),social.user(b).feed().value().getAccountKey());
		var old=social.value().get(a);
		keys.put(a,BOB);
		app.social(a,BOB);
		aView.feed().post("rotated");
		assertEquals(BOB.getAccountKey(),social.user(a).feed().value().getAccountKey());
		var before=app.value();
		app.mergeAt(old,Social.KEY_SOCIAL,a);
		assertSame(before,app.value());
	}

	/** Whoever asks the node which keys sign for a DID gets the answer its own writes and merges get. */
	@Test void theNodesAuthoriserAnswersForTheSignaturesItAccepts() throws Exception {
		AString did=Strings.create("did:convex:204");
		DIDKeyAuthorizer authority=(owner,signer) -> did.equals(owner) && ALICE.getAccountKey().equals(signer);
		try (var store=new MemoryStore();
				var node=P2PNode.create(store,NodeConfig.localNetwork(),BOB,P2PLattice.NODE_ROOT,authority)) {
			var asked=node.getDIDAuthorizer();
			assertTrue(asked.safeAuthorises(did,ALICE.getAccountKey()));
			node.social(did,ALICE).user(did).feed().post("Alice");

			assertFalse(asked.safeAuthorises(did,BOB.getAccountKey()));
			assertThrows(IllegalArgumentException.class,() -> node.social(did,BOB));
			var own=DID.forKey(BOB.getAccountKey());
			assertFalse(asked.safeAuthorises(own,BOB.getAccountKey()),"not the Convex default");
			assertThrows(IllegalArgumentException.class,() -> node.social(BOB));
		}
	}

	@Test void relayPreservesUnknownFieldsAndRechecksCurrentAuthority() {
		AString did=Strings.create("did:convex:203");
		var key=new java.util.concurrent.atomic.AtomicReference<>(ALICE.getAccountKey());
		DIDKeyAuthorizer authority=(owner,signer) -> did.equals(owner) && signer.equals(key.get());
		var host=LatticeHost.create();
		var app=host.addApplication(P2PApplication.connect(P2PLattice.NODE_ROOT,host,null,null,
			() -> CVMLong.ZERO,authority));
		app.pinSocial(did);
		var publisher=Social.create(authority,(owner,value) -> ALICE.signData(value),() -> CVMLong.ONE);
		publisher.user(did).profile().put(convex.core.data.Keyword.intern("future-field"),CVMLong.ONE);
		var signed=publisher.value().get(did);
		app.mergeAt(signed,Social.KEY_SOCIAL,did);
		assertEquals(signed,RT.getIn(app.value(),Social.KEY_SOCIAL,did));
		var root=app.value();
		assertEquals(Maps.of(did,signed),app.policy().projectRoot(root).get(Social.KEY_SOCIAL));
		key.set(BOB.getAccountKey());
		assertEquals(Maps.empty(),app.policy().projectRoot(root).get(Social.KEY_SOCIAL),
			"A previously validated signer must not bypass the current authority rule");
		assertSame(root,app.value(),"Revocation does not retroactively delete accepted state");
	}
}
