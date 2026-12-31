package convex.p2p;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import convex.auth.did.DID;
import convex.auth.did.DIDResolution;
import convex.auth.did.DIDResolver;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.ASignature;
import convex.core.cvm.Keywords;
import convex.core.data.AArrayBlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.store.MemoryStore;
import convex.lattice.LatticeContext;
import convex.net.PeerConnectionException;
import convex.net.PeerName;
import convex.node.NodeConfig;
import convex.node.NodeServer;
import convex.node.RelayHost;
import convex.social.Social;

/**
 * Tests for P2PNode lifecycle and region composition.
 */
public class P2PNodeTest {

	private MemoryStore store;
	private P2PNode node;
	private final List<AutoCloseable> resources=new ArrayList<>();
	private final ConcurrentLinkedQueue<Throwable> unexpectedFailures=new ConcurrentLinkedQueue<>();

	private P2PNode observe(P2PNode created) {
		return created.onInitialisationFailure((peer,failure) -> unexpectedFailures.add(failure));
	}

	/** Closes the node after the test, then the host it opened, which closing the node leaves open */
	private P2PNode track(P2PNode created) {
		resources.add(created.getNodeServer().getHost());
		resources.add(created);
		return created;
	}

	@BeforeEach
	public void setUp() {
		// No test reopens the store, so it need not be on disk
		store = new MemoryStore();
		resources.add(store);
	}

	@AfterEach
	public void tearDown() {
		Collections.reverse(resources);
		List<Executable> checks=new ArrayList<>();
		for (AutoCloseable resource:resources) checks.add(resource::close);
		// Checked after the closes, even if one throws
		checks.add(() -> assertEquals(List.of(),new ArrayList<>(unexpectedFailures),"Unexpected peer initialisation failure"));
		assertAll("Close what the test opened",checks);
	}

	@Test
	public void testCreate() {
		node = observe(track(P2PNode.create(store, NodeConfig.create(), AKeyPair.generate())));

		assertNotNull(node.getNodeServer());
		assertNotNull(node.getCursor());
		assertFalse(node.isRunning());
	}

	/** The host hands incoming values to the P2P application, which merges a path delivery at its level. */
	@Test
	public void testIncomingRegistryValueReachesApplication() {
		AKeyPair keyPair=AKeyPair.generate();
		AKeyPair remote=AKeyPair.generate();
		node=observe(track(P2PNode.create(store,NodeConfig.create(),keyPair)));
		AHashMap<Keyword,ACell> info=P2PLattice.createNodeInfo(
			Vectors.empty(),Strings.create("test"),Strings.create("0"),Vectors.empty(),false,
			System.currentTimeMillis());
		node.getNodeServer().mergeAt(P2PLattice.createSignedEntry(remote,info),
			P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
		assertEquals(info,node.getApplication().node(remote.getAccountKey()).getNodeInfo());
		assertEquals(info,nodeInfo(remote.getAccountKey()));
	}

	@Test
	public void routingSeesExplicitServerMergesBeforeDiscoveryRefresh() throws Exception {
		node=observe(track(P2PNode.create(store,NodeConfig.port(-1),AKeyPair.generate())));
		node.launch();
		var server=node.getNodeServer();
		var directory=node.getApplication().directory();
		var relay=AKeyPair.generate();
		var key=relay.getAccountKey();
		var info=P2PLattice.createNodeInfo(Vectors.empty(),Strings.create("test"),Strings.create("0"),
			Vectors.empty(),true,1);
		server.mergeAt(P2PLattice.createSignedEntry(relay,info),P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
		server.getHost().sync();
		var first=directory.records();
		assertTrue(first.get(key).relay());
		assertEquals(List.of(first.get(key)),directory.refresh(),"a routing read leaves the candidate pending");
		assertTrue(directory.refresh().isEmpty());

		var updated=info.assoc(Keywords.RELAY,CVMBool.FALSE).assoc(Keywords.TIMESTAMP,CVMLong.create(2));
		server.mergeAt(P2PLattice.createSignedEntry(relay,updated),P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
		assertFalse(directory.records().get(key).relay());
		assertTrue(first.get(key).relay(),"earlier snapshots stay fixed");
		assertEquals(2,directory.refresh().getFirst().timestamp());
	}

	@Test
	public void testCreateRequiresStore() {
		assertThrows(IllegalArgumentException.class,
			() -> P2PNode.create(null, NodeConfig.create(), null));
	}

	@Test
	public void testLaunchLocalOnly() throws IOException, InterruptedException {
		// Negative port = local-only mode, so no listener is opened
		node = observe(track(P2PNode.create(store, NodeConfig.port(-1), AKeyPair.generate())));
		node.launch();

		assertTrue(node.isRunning());
	}

	/**
	 * Seeding needs a running node, configuration precedes launch, a node launches
	 * once, and seeding starts once.
	 */
	@Test
	public void testCallsOutOfOrderFail() throws Exception {
		node=observe(track(P2PNode.create(store,NodeConfig.port(-1),AKeyPair.generate())));
		assertTrue(node.seed(List.of()).isCompletedExceptionally(),"seeding needs a running node");
		node.launch();
		assertThrows(IllegalStateException.class,node::relayMessages);
		assertThrows(IllegalStateException.class,() -> node.onInitialisationFailure((peer,failure) -> {}));
		assertThrows(IllegalStateException.class,() -> node.pointsOfPresence());
		assertThrows(IllegalStateException.class,() -> node.didResolver(DIDResolver.KEY));
		assertThrows(IllegalStateException.class,node::launch,"a node launches once");
		assertTrue(node.isRunning());
		CompletableFuture<Void> seeding=node.seed(List.of(new PeerName(URI.create("tcp://localhost:1"),null)));
		assertSame(seeding,node.seed(List.of()),"seeding starts once");
	}

	/** A peer named by a DID is resolved with the DID resolver the node was given. */
	@Test
	public void testDIDResolverResolvesPeerNames() throws Exception {
		List<AString> resolved=Collections.synchronizedList(new ArrayList<>());
		DIDResolver dids=did -> {
			resolved.add(did);
			return CompletableFuture.completedFuture(DIDResolution.error(DIDResolution.NOT_FOUND,"No such peer"));
		};
		node=observe(track(P2PNode.create(store,NodeConfig.port(-1),AKeyPair.generate()).didResolver(dids)));
		node.launch();
		ExecutionException failure=assertThrows(ExecutionException.class,
			() -> node.connect(new PeerName(URI.create("did:example:peer"),null)).get(10,TimeUnit.SECONDS));
		assertInstanceOf(PeerConnectionException.class,failure.getCause());
		assertEquals(List.of(Strings.create("did:example:peer")),resolved);
	}

	/** The base transport must not discover P2P behaviour from the root's shape. */
	@Test
	public void testGenericNodeServerDoesNotPublishNodeInfo() throws Exception {
		AKeyPair keyPair=AKeyPair.generate();
		NodeConfig config=NodeConfig.create(Maps.of(
			NodeConfig.URL,Strings.create("tcp://localhost:18888"),
			NodeConfig.PORT,CVMLong.create(-1)));
		try (var host=RelayHost.open(P2PLattice.ROOT,store,LatticeContext.create(null,keyPair));
				NodeServer<Index<Keyword,ACell>> raw=new NodeServer<>(host,config)) {
			raw.launch();
			ACell nodes=raw.getCursor().getOrDefault(null,P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
			assertTrue(nodes==null || (nodes instanceof AHashMap<?,?> map && map.isEmpty()),
				"schema-independent NodeServer must not publish P2P application records");
		}
	}

	@Test
	public void testPublishesNodeInfoWithConfiguredTransport() throws Exception {
		AKeyPair keyPair=AKeyPair.generate();
		NodeConfig config=NodeConfig.create(Maps.of(
			NodeConfig.URL,Strings.create("tcp://peer.example.com:18888"),
			NodeConfig.PORT,CVMLong.create(-1)));
		node=observe(track(P2PNode.create(store,config,keyPair)));

		node.launch();

		AHashMap<Keyword,ACell> info=nodeInfo(keyPair.getAccountKey());
		assertNotNull(info);
		assertEquals(Strings.create("tcp://peer.example.com:18888"),
			((AVector<?>)info.get(Keywords.TRANSPORTS)).get(0));
		assertEquals(Strings.create("Convex Lattice Node"),info.get(Keywords.TYPE));
		assertNotNull(info.get(Keywords.VERSION));
		assertNotNull(info.get(Keywords.TIMESTAMP));
	}

	@Test
	public void testLocalNetworkNodeInfoUsesBoundPort() throws Exception {
		AKeyPair keyPair=AKeyPair.generate();
		node=observe(track(P2PNode.create(store,NodeConfig.localNetwork(),keyPair)));

		node.launch();

		assertNotNull(node.getPort());
		assertTrue(node.getPort()>0);
		AHashMap<Keyword,ACell> info=nodeInfo(keyPair.getAccountKey());
		assertEquals(Strings.create("tcp://localhost:"+node.getPort()),
			((AVector<?>)info.get(Keywords.TRANSPORTS)).get(0));
	}

	@Test
	public void testOutboundOnlyNodeInfoHasEmptyTransports() throws Exception {
		AKeyPair keyPair=AKeyPair.generate();
		node=observe(track(P2PNode.create(store,NodeConfig.port(-1),keyPair)));

		node.launch();

		assertEquals(Vectors.empty(),
			nodeInfo(keyPair.getAccountKey()).get(Keywords.TRANSPORTS));
	}

	@Test
	public void testKeylessNodeCanServeMultipleDIDsWithoutPublishingNodeInfo() throws Exception {
		node=observe(track(P2PNode.create(store,NodeConfig.port(-1),null)));

		node.launch();

		var alice=AKeyPair.generate();
		var bob=AKeyPair.generate();
		var social=node.social(alice);
		assertSame(social,node.social(bob));
		for (var user:List.of(alice,bob)) {
			var did=DID.forKey(user.getAccountKey());
			social.user(did).feed().post("hello");
			var signed=social.user(did).feed().value();
			assertEquals(user.getAccountKey(),signed.getAccountKey());
			assertTrue(signed.checkSignature());
			assertNull(node.p2p(user.getAccountKey()).getIdentity());
		}
		// Neither local signer may edit a third owner's retained data.
		var third=AKeyPair.generate();
		var did=DID.forKey(third.getAccountKey());
		var publisher=Social.create(third);
		publisher.user(did).profile().setName("Retained");
		var retained=publisher.value().get(did);
		node.pinSocial(did);
		node.getApplication().mergeAt(retained,Social.KEY_SOCIAL,did);
		assertEquals(retained,social.value().get(did));
		assertThrows(IllegalStateException.class,() -> social.user(did).feed().post("no authority"));
		assertEquals(retained,social.value().get(did));
		assertNull(node.propagationGroup().getTransportKey());
		ACell nodes=node.getCursor().getOrDefault(null,P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
		assertTrue(nodes==null || (nodes instanceof AHashMap<?,?> map && map.isEmpty()));
	}

	@Test
	public void testNodeKeyIsNeverAskedToSignForAnotherOwner() {
		var key=AKeyPair.generate();
		var guarded=new AKeyPair() {
			@Override public AccountKey getAccountKey() { return key.getAccountKey(); }
			@Override public boolean equals(AKeyPair other) { return key.equals(other); }
			@Override public Blob getSeed() { return key.getSeed(); }
			@Override public ASignature sign(AArrayBlob message) { throw new AssertionError("Unexpected signing"); }
			@Override public <R extends ACell> SignedData<R> signData(R value) {
				throw new AssertionError("Asked the node key to sign for another owner");
			}
		};
		node=track(P2PNode.create(store,NodeConfig.port(-1),guarded));
		var other=node.p2p(AKeyPair.generate().getAccountKey());
		assertThrows(IllegalStateException.class,() -> other.setIdentity(Strings.create("other"),null,1));
		assertThrows(IllegalStateException.class,() -> other.node().setNodeInfo(
			P2PLattice.createNodeInfo(Vectors.empty(),null,null,null,1)));
		assertNull(other.getIdentity());
		assertNull(other.node().getNodeInfo());
	}

	@Test
	public void testP2PLaunchValidatesAdvertisedURL() throws Exception {
		NodeConfig rejected=NodeConfig.create(Maps.of(
			NodeConfig.URL,Strings.create("tcp://localhost:18888"),
			NodeConfig.PORT,CVMLong.create(-1)));
		node=observe(track(P2PNode.create(store,rejected,AKeyPair.generate())));
		assertThrows(IllegalStateException.class,node::launch);
		node.close();

		NodeConfig allowed=NodeConfig.create(Maps.of(
			NodeConfig.URL,Strings.create("tcp://localhost:18888"),
			NodeConfig.ALLOW_PRIVATE_URL,CVMBool.TRUE,
			NodeConfig.PORT,CVMLong.create(-1)));
		node=observe(track(P2PNode.create(store,allowed,AKeyPair.generate())));
		node.launch();
		assertNotNull(nodeInfo(node.p2p().getUserKey()));
	}

	/**
	 * A peer's initialisation that fails at once, as a keyless node's always does, is
	 * forgotten, so the next connection to that peer runs it again rather than reporting
	 * the old failure.
	 */
	@Test
	@Timeout(30)
	public void testFailedPeerInitialisationRunsAgain() throws Exception {
		AKeyPair hubKey=AKeyPair.generate();
		MemoryStore hubStore=new MemoryStore();
		resources.add(hubStore);
		P2PNode hub=observe(track(P2PNode.create(hubStore,NodeConfig.localNetwork(),hubKey))).serveAllInbound();
		hub.launch();
		BlockingQueue<Throwable> reported=new LinkedBlockingQueue<>();
		node=track(P2PNode.create(store,NodeConfig.port(-1),null))
			.onInitialisationFailure((peer,failure) -> reported.add(failure));
		node.launch();
		Throwable first=connectFailure(hubKey.getAccountKey(),hub,reported);
		Throwable second=connectFailure(hubKey.getAccountKey(),hub,reported);
		assertNotSame(first,second);
		node.close();
		for (Throwable failure:reported) assertInstanceOf(IllegalStateException.class,failure);
	}

	/**
	 * A node that knows no peer waits out a backoff before turning to its seeds; closing
	 * the node cancels that backoff, and with it the timer, so nothing it started outlives it.
	 */
	@Test
	public void testCloseCancelsTheSeedingBackoff() throws Exception {
		node=observe(track(P2PNode.create(store,NodeConfig.port(-1),AKeyPair.generate())));
		node.launch();
		node.seed(List.of());
		CompletableFuture<Void> backoff=node.seedBackoff();
		assertNotNull(backoff,"a node that knows no peer waits to seed as a last resort");
		assertFalse(backoff.isDone());
		node.close();
		assertTrue(backoff.isCancelled());
	}

	private Throwable connectFailure(AccountKey key,P2PNode hub,BlockingQueue<Throwable> reported) throws InterruptedException {
		Throwable failure=assertThrows(ExecutionException.class,
			() -> node.connect(key,hub.getHostAddress()).get(10,TimeUnit.SECONDS)).getCause();
		assertInstanceOf(IllegalStateException.class,failure);
		// Admission and the explicit connect can each initialise this keyless node.
		// Check every reported failure, including the exact one returned to the caller.
		Throwable observed;
		do {
			observed=reported.poll(10,TimeUnit.SECONDS);
			assertInstanceOf(IllegalStateException.class,observed);
		} while (observed!=failure);
		return failure;
	}

	/** The default node serves the application regions as well as the P2P ones. */
	@Test
	public void testDefaultNodeServesApplicationRegions() {
		node = observe(track(P2PNode.create(store, NodeConfig.port(-1), AKeyPair.generate())));

		var host=node.getNodeServer().getHost();
		assertNotNull(node.getApplication().getLattice());
		assertSame(host.cursor().get(),node.getApplication().value());
		assertNotNull(node.getApplication().getLattice().path(Social.KEY_SOCIAL));
		assertNotNull(node.getApplication().getLattice().path(Keywords.P2P, Keywords.NODES));
	}

	/**
	 * Switching applications off is a per-node choice, not a different node server: the
	 * same class, launched with the infrastructure-only region set, and still a complete
	 * discovery node.
	 */
	@Test
	public void testSocialOffNodeIsStillAP2PNode() throws IOException, InterruptedException {
		node = observe(track(P2PNode.create(store, NodeConfig.port(-1), AKeyPair.generate(), P2PLattice.ROOT)));
		node.launch();

		assertTrue(node.isRunning());
		assertNull(node.getApplication().getLattice().path(Social.KEY_SOCIAL));

		// Full P2P capability: identity and node registry both writable
		node.p2p().setIdentity(
			P2PLattice.createIdentity(Strings.create("relay"), null, null, 1000L));
		node.p2p().sync();
		assertEquals(Strings.create("relay"),
			node.p2p().getIdentity().get(P2PLattice.ID_NAME));
	}

	@SuppressWarnings("unchecked")
	private AHashMap<Keyword,ACell> nodeInfo(AccountKey key) {
		AHashMap<ACell,SignedData<ACell>> nodes=(AHashMap<ACell,SignedData<ACell>>)
			(ACell)node.getCursor().getOrDefault(null,P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
		return P2PLattice.getNodeInfo(nodes,key);
	}
}
