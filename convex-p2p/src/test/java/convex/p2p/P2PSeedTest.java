package convex.p2p;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import convex.api.Convex;
import convex.auth.did.DID;
import convex.core.Constants;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.store.AStore;
import convex.core.store.MemoryStore;
import convex.core.util.JSON;
import convex.etch.EtchStore;
import convex.net.PeerName;
import convex.net.PeerRefusedException;
import convex.net.PeerResolver;
import convex.net.Transports;
import convex.node.LatticeConnectionManager;
import convex.node.LatticePropagatorConfig;
import convex.node.NodeConfig;

/**
 * Joining a network through seed nodes, which are let go once other peers can
 * replace them, and rejoining after a restart from retained records alone.
 */
public class P2PSeedTest {

	private static final long TIMEOUT=10;

	private final AKeyPair hubKey=AKeyPair.generate();
	private final AKeyPair otherKey=AKeyPair.generate();
	private final AKeyPair joinerKey=AKeyPair.generate();
	private final List<AutoCloseable> resources=new ArrayList<>();

	@AfterEach
	public void tearDown() {
		Collections.reverse(resources);
		List<Executable> closes=new ArrayList<>();
		for (AutoCloseable resource:resources) closes.add(resource::close);
		assertAll("Close what the test opened",closes);
	}

	/** One ambient slot for the joiner; none for the others, so only the joiner dials. */
	private static LatticePropagatorConfig ambient(int slots) {
		return LatticePropagatorConfig.create(Maps.of(LatticePropagatorConfig.AMBIENT_PEERS,CVMLong.create(slots)));
	}

	private MemoryStore store() {
		MemoryStore store=new MemoryStore();
		resources.add(store);
		return store;
	}

	/** An on-disk store, for the tests that restart a node on its store */
	private EtchStore restartableStore(String name) throws Exception {
		EtchStore store=EtchStore.createTemp(name);
		resources.add(store);
		return store;
	}

	/** Closes the node after the test, then the host it opened, which closing the node leaves open */
	private P2PNode track(P2PNode node) {
		resources.add(node.getNodeServer().getHost());
		resources.add(node);
		return node;
	}

	private P2PNode launch(AStore store,NodeConfig config,int slots,AKeyPair key) throws Exception {
		P2PNode node=track(P2PNode.create(store,config,ambient(slots),key)).serveAllInbound();
		node.launch();
		return node;
	}

	private static AVector<ACell> seedList(AccountKey key,P2PNode node) {
		return Vectors.of(Maps.of(Strings.create("key"),Strings.create(key.toHexString()),
			Strings.create("url"),Strings.create("tcp://localhost:"+node.getPort())));
	}

	private static NodeConfig withSeeds(AVector<ACell> seeds) {
		return NodeConfig.create(NodeConfig.localNetwork().getMap().assoc(P2PNode.SEEDS,seeds));
	}

	/** A hub that holds a record of one other node, which it learned when that node connected. */
	private P2PNode hubKnowingOther() throws Exception {
		P2PNode hub=launch(store(),NodeConfig.localNetwork(),0,hubKey);
		P2PNode other=launch(store(),NodeConfig.localNetwork(),0,otherKey);
		other.connect(hubKey.getAccountKey(),hub.getHostAddress()).get(TIMEOUT,TimeUnit.SECONDS);
		return hub;
	}

	/**
	 * Once seeding starts, the node is dialling a seed. The seed here accepts the
	 * connection and never answers, so the attempt stays in progress and no other
	 * node is needed.
	 */
	@Test
	public void testSeedingStartsAConnectionAttempt() throws Exception {
		try (ServerSocket seed=new ServerSocket()) {
			seed.bind(new InetSocketAddress("127.0.0.1",0));
			seed.setSoTimeout((int)TimeUnit.SECONDS.toMillis(TIMEOUT));
			P2PNode joiner=launch(store(),NodeConfig.localNetwork(),1,joinerKey);
			LatticeConnectionManager manager=joiner.propagationGroup().getConnectionManager();
			assertTrue(manager.whenStarved().isDone(),"a node that knows no peer has nothing to dial");

			joiner.seed(List.of(new PeerName(URI.create("tcp://127.0.0.1:"+seed.getLocalPort()),hubKey.getAccountKey())));
			assertFalse(manager.whenStarved().isDone(),"a connection attempt is in progress");
			try (Socket dialled=seed.accept()) {
				assertFalse(manager.whenStarved().isDone(),"the attempt waits for the seed to answer");
			}
		}
	}

	@Test
	public void testColdNodeJoinsThroughOneSeedAndReleasesIt() throws Exception {
		P2PNode hub=hubKnowingOther();
		NodeConfig config=withSeeds(seedList(hubKey.getAccountKey(),hub));
		P2PNode joiner=launch(store(),config,1,joinerKey);

		joiner.seed(P2PNode.seeds(config)).get(TIMEOUT,TimeUnit.SECONDS);
		LatticeConnectionManager manager=joiner.propagationGroup().getConnectionManager();
		assertNotNull(manager.getConnection(otherKey.getAccountKey()),"a node learned from the seed fills the slot");
		assertNull(manager.getConnection(hubKey.getAccountKey()),"the route to the seed is closed");
		assertTrue(manager.getDesiredPeers().containsKey(hubKey.getAccountKey()),"the seed stays a candidate");
		assertNotNull(registry(hub).get(joinerKey.getAccountKey()),"the seed took the joiner's record");
	}

	@Test
	public void testSeedWithTheWrongKeyHoldsUpNoOther() throws Exception {
		P2PNode hub=hubKnowingOther();
		AccountKey wrongKey=AKeyPair.generate().getAccountKey();
		// The same endpoint under another URI, since names at one URI are one seed
		NodeConfig config=withSeeds(Vectors.<ACell>of(Maps.of(Strings.create("key"),Strings.create(wrongKey.toHexString()),
			Strings.create("url"),address(hub))).concat(seedList(hubKey.getAccountKey(),hub)));
		P2PNode joiner=launch(store(),config,1,joinerKey);

		joiner.seed(P2PNode.seeds(config)).get(TIMEOUT,TimeUnit.SECONDS);
		assertEquals(2,joiner.getSeeds().size(),"both seeds are listed");
		LatticeConnectionManager manager=joiner.propagationGroup().getConnectionManager();
		assertNotNull(manager.getConnection(otherKey.getAccountKey()));
		assertNull(manager.getConnection(wrongKey),"the endpoint never proved the configured key");
		assertFalse(manager.getDesiredPeers().containsKey(wrongKey),"a seed no record lists is forgotten");
	}

	/** A seed named by its address alone is admitted under the key it proves, and released like any other. */
	@Test
	public void testSeedNamedWithoutAKey() throws Exception {
		P2PNode hub=hubKnowingOther();
		NodeConfig config=withSeeds(Vectors.of(Maps.of(Strings.create("url"),address(hub))));
		P2PNode joiner=launch(store(),config,1,joinerKey);

		joiner.seed(P2PNode.seeds(config)).get(TIMEOUT,TimeUnit.SECONDS);
		LatticeConnectionManager manager=joiner.propagationGroup().getConnectionManager();
		assertNotNull(manager.getConnection(otherKey.getAccountKey()));
		assertNull(manager.getConnection(hubKey.getAccountKey()),"the route to the seed is closed");
		assertTrue(manager.getDesiredPeers().containsKey(hubKey.getAccountKey()),"the seed stays a candidate");
	}

	/** A blocked seed, and this node named by its address alone, are skipped without holding up the others. */
	@Test
	public void testBlockedSeedAndOwnAddressAreSkipped() throws Exception {
		P2PNode hub=hubKnowingOther();
		P2PNode joiner=launch(store(),NodeConfig.localNetwork(),1,joinerKey);
		AccountKey blocked=AKeyPair.generate().getAccountKey();
		joiner.block(blocked);

		// The blocked seed has an address of its own: names at one URI are one seed
		joiner.seed(List.of(new PeerName(URI.create("tcp://localhost:1"),blocked),
				PeerResolver.parse(address(joiner).toString()),
				PeerResolver.parse(address(hub).toString())))
			.get(TIMEOUT,TimeUnit.SECONDS);
		LatticeConnectionManager manager=joiner.propagationGroup().getConnectionManager();
		assertNotNull(manager.getConnection(otherKey.getAccountKey()));
		assertFalse(manager.getDesiredPeers().containsKey(blocked));
		assertFalse(manager.getDesiredPeers().containsKey(joinerKey.getAccountKey()));
	}

	/** A did:key seed is located where this node knows its key, here at a contact address. */
	@Test
	public void testDIDKeySeedIsLocatedByWhatThisNodeKnows() throws Exception {
		P2PNode hub=launch(store(),NodeConfig.localNetwork(),0,hubKey);
		P2PNode joiner=launch(store(),NodeConfig.localNetwork(),0,joinerKey);
		joiner.getApplication().contacts().contacted(hubKey.getAccountKey(),address(hub));

		joiner.seed(List.of(new PeerName(URI.create(DID.forKey(hubKey.getAccountKey()).toString()),null)));
		joiner.whenConnected(hubKey.getAccountKey()).get(TIMEOUT,TimeUnit.SECONDS);
	}

	/** Seeding reads the live list: a seed added while the node seeds is connected to. */
	@Test
	public void testASeedAddedWhileSeedingIsConnected() throws Exception {
		P2PNode hub=launch(store(),NodeConfig.localNetwork(),0,hubKey);
		P2PNode joiner=launch(store(),NodeConfig.localNetwork(),1,joinerKey);
		assertTrue(joiner.seed(List.of()).isDone(),"no seed is listed");
		assertTrue(joiner.addSeed(new PeerName(URI.create(address(hub).toString()),hubKey.getAccountKey())));
		joiner.whenConnected(hubKey.getAccountKey()).get(TIMEOUT,TimeUnit.SECONDS);
	}

	/** Seeds added at runtime are kept: a restarted node with none configured joins through them. */
	@Test
	public void testRestartedNodeSeedsFromTheListItKept() throws Exception {
		P2PNode hub=launch(store(),NodeConfig.localNetwork(),0,hubKey);
		EtchStore joinerStore=restartableStore("seed-joiner");
		P2PNode first=track(P2PNode.create(joinerStore,NodeConfig.localNetwork(),joinerKey)).serveAllInbound();
		first.launch();
		PeerName seed=new PeerName(URI.create(address(hub).toString()),hubKey.getAccountKey());
		assertTrue(first.addSeed(seed));
		assertThrows(IllegalArgumentException.class,
			() -> first.addSeed(new PeerName(URI.create(address(first).toString()),joinerKey.getAccountKey())),
			"a node does not seed from itself");
		shutDown(first);

		P2PNode restarted=track(P2PNode.create(reopen(joinerStore),NodeConfig.localNetwork(),ambient(1),joinerKey)).serveAllInbound();
		assertEquals(List.of(seed),restarted.getSeeds());
		restarted.launch();
		restarted.seed(List.of());
		restarted.whenConnected(hubKey.getAccountKey()).get(TIMEOUT,TimeUnit.SECONDS);
	}

	/** A peer named to connect is kept by name and its record kept; a blocked one is refused before dialling. */
	@Test
	public void testConnectByName() throws Exception {
		P2PNode hub=launch(store(),NodeConfig.localNetwork(),0,hubKey);
		P2PNode leaf=launch(store(),NodeConfig.localNetwork(),0,joinerKey);
		Convex peer=leaf.connect(PeerResolver.parse(address(hub).toString())).get(TIMEOUT,TimeUnit.SECONDS);
		assertEquals(hubKey.getAccountKey(),peer.getVerifiedPeer());
		assertTrue(leaf.isNamed(hubKey.getAccountKey()));

		P2PNode blocking=launch(store(),NodeConfig.localNetwork(),0,otherKey);
		blocking.block(hubKey.getAccountKey());
		PeerName named=new PeerName(URI.create(address(hub).toString()),hubKey.getAccountKey());
		ExecutionException refused=assertThrows(ExecutionException.class,
			() -> blocking.connect(named).get(TIMEOUT,TimeUnit.SECONDS));
		assertTrue(refused.getCause() instanceof PeerRefusedException,refused.toString());
	}

	@Test
	public void testNodeDoesNotSeedFromItself() throws Exception {
		P2PNode joiner=launch(store(),NodeConfig.localNetwork(),1,joinerKey);
		CompletableFuture<Void> seeding=joiner.seed(List.of(new PeerName(URI.create(address(joiner).toString()),joinerKey.getAccountKey())));
		assertTrue(seeding.isDone(),"nothing left to seed from");
		assertTrue(joiner.propagationGroup().getConnectionManager().getDesiredPeers().isEmpty());
	}

	/** Losing every route is seeding from scratch, as when the node started. */
	@Test
	public void testNodeLeftWithoutRoutesSeedsAgain() throws Exception {
		P2PNode hub=launch(store(),NodeConfig.localNetwork(),0,hubKey);
		P2PNode other=launch(store(),NodeConfig.localNetwork(),0,otherKey);
		other.connect(hubKey.getAccountKey(),hub.getHostAddress()).get(TIMEOUT,TimeUnit.SECONDS);
		NodeConfig config=withSeeds(seedList(hubKey.getAccountKey(),hub));
		// Room for one candidate, which the other node takes, so the released seed is forgotten
		LatticePropagatorConfig group=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.AMBIENT_PEERS,CVMLong.ONE,
			LatticePropagatorConfig.MAX_DESIRED_PEERS,CVMLong.ONE));
		P2PNode joiner=track(P2PNode.create(store(),config,group,joinerKey)).serveAllInbound();
		joiner.launch();

		joiner.seed(P2PNode.seeds(config)).get(TIMEOUT,TimeUnit.SECONDS);
		LatticeConnectionManager manager=joiner.propagationGroup().getConnectionManager();
		assertFalse(manager.getDesiredPeers().containsKey(hubKey.getAccountKey()),"only seeding dials the hub again");

		// The joiner's only route goes, so it seeds again
		other.close();
		joiner.whenConnected(hubKey.getAccountKey()).get(TIMEOUT,TimeUnit.SECONDS);
	}

	/** A restarted node dials a node it reached before alongside its seed, and keeps it once the seed is released. */
	@Test
	public void testNodeReachedBeforeIsKeptWhileTheSeedIsReleased() throws Exception {
		P2PNode hub=launch(store(),NodeConfig.localNetwork(),0,hubKey);
		P2PNode other=launch(store(),NodeConfig.localNetwork(),0,otherKey);
		EtchStore joinerStore=restartableStore("seed-joiner");
		P2PNode first=track(P2PNode.create(joinerStore,NodeConfig.localNetwork(),joinerKey)).serveAllInbound();
		first.launch();
		first.getApplication().contacts().contacted(otherKey.getAccountKey(),address(other));
		shutDown(first);

		NodeConfig config=withSeeds(seedList(hubKey.getAccountKey(),hub));
		P2PNode restarted=track(P2PNode.create(reopen(joinerStore),config,ambient(1),joinerKey)).serveAllInbound();
		restarted.launch();
		restarted.seed(P2PNode.seeds(config)).get(TIMEOUT,TimeUnit.SECONDS);
		LatticeConnectionManager manager=restarted.propagationGroup().getConnectionManager();
		assertNotNull(manager.getConnection(otherKey.getAccountKey()),"the node reached before stays connected");
		assertFalse(restarted.isNamed(otherKey.getAccountKey()),"as an ordinary peer");
	}

	/** Only nodes that answered and have not failed since, at an address this node does not refuse, join the seeds. */
	@Test
	public void testKnownGoodNodesAnsweredAndHaveNotFailedSince() throws Exception {
		P2PNode joiner=track(P2PNode.create(store(),NodeConfig.localNetwork(),joinerKey));
		ContactRecords contacts=joiner.getApplication().contacts();
		AString address=Strings.create("tcp://localhost:18888");
		AccountKey good=AKeyPair.createSeeded(1).getAccountKey();
		AccountKey failing=AKeyPair.createSeeded(2).getAccountKey();
		AccountKey blocked=AKeyPair.createSeeded(3).getAccountKey();
		AccountKey noAddress=AKeyPair.createSeeded(4).getAccountKey();
		contacts.contacted(good,address);
		contacts.contacted(failing,Strings.create("tcp://localhost:18889"));
		contacts.failed(failing);
		contacts.contacted(blocked,Strings.create("tcp://localhost:18890"));
		joiner.block(blocked);
		contacts.contacted(noAddress);
		assertEquals(List.of(new PeerName(URI.create(address.toString()),good)),joiner.knownGoodNodes());
	}

	/** A few names are chosen at random, never one twice. */
	@Test
	public void testPickChoosesAFewAtRandom() {
		List<Integer> items=List.of(1,2,3,4,5,6);
		List<Integer> picked=P2PNode.pick(items,3,new Random(1));
		assertEquals(3,picked.size());
		assertTrue(items.containsAll(picked));
		assertEquals(3,new HashSet<>(picked).size(),"no name twice");
		assertEquals(Set.of(1,2),new HashSet<>(P2PNode.pick(List.of(1,2),3,new Random(1))),"all of a shorter list");
	}

	@Test
	public void testRestartedNodeRejoinsFromRetainedRecordsWithoutSeeds() throws Exception {
		P2PNode hub=launch(store(),NodeConfig.localNetwork(),0,hubKey);
		EtchStore joinerStore=restartableStore("seed-joiner");
		P2PNode first=track(P2PNode.create(joinerStore,NodeConfig.localNetwork(),joinerKey)).serveAllInbound();
		first.launch();
		first.connect(hubKey.getAccountKey(),hub.getHostAddress()).get(TIMEOUT,TimeUnit.SECONDS);
		shutDown(first);

		P2PNode restarted=track(P2PNode.create(reopen(joinerStore),NodeConfig.localNetwork(),joinerKey)).serveAllInbound();
		AHashMap<Keyword,ACell> contact=restarted.getApplication().contacts().get(hubKey.getAccountKey());
		assertTrue(ContactRecords.answered(contact),"the contact record survived the restart");
		assertEquals(address(hub),ContactRecords.address(contact),"with the address the hub proved its key at");
		restarted.launch();
		restarted.whenConnected(hubKey.getAccountKey()).get(TIMEOUT,TimeUnit.SECONDS);
	}

	/** The address a contact record holds is enough to rejoin: this node has no node record for the hub. */
	@Test
	public void testRestartedNodeDialsTheAddressItRecordedForAContact() throws Exception {
		P2PNode hub=launch(store(),NodeConfig.localNetwork(),0,hubKey);
		EtchStore joinerStore=restartableStore("seed-joiner");
		P2PNode first=track(P2PNode.create(joinerStore,NodeConfig.localNetwork(),joinerKey)).serveAllInbound();
		first.launch();
		first.getApplication().contacts().contacted(hubKey.getAccountKey(),address(hub));
		shutDown(first);

		P2PNode restarted=track(P2PNode.create(reopen(joinerStore),NodeConfig.localNetwork(),joinerKey)).serveAllInbound();
		assertNull(registry(restarted).get(hubKey.getAccountKey()));
		restarted.launch();
		restarted.whenConnected(hubKey.getAccountKey()).get(TIMEOUT,TimeUnit.SECONDS);
	}

	/** Shuts a node down as a service does, keeping its store for a restart. */
	private static void shutDown(P2PNode node) throws Exception {
		// Closed in reverse: the node, then its host
		try (var host=node.getNodeServer().getHost(); node) {
			node.getApplication().sync();
		}
	}

	/** Opens a store's file afresh, as a new process does, so that everything is decoded from it. */
	private EtchStore reopen(EtchStore store) throws Exception {
		store.close();
		EtchStore reopened=EtchStore.create(store.getFile());
		resources.add(reopened);
		return reopened;
	}

	private static AString address(P2PNode node) {
		return Strings.create(Transports.endpoint(node.getHostAddress()).toString());
	}

	@Test
	public void testSeedsAreReadFromConfiguration() {
		assertTrue(P2PNode.seeds(NodeConfig.create()).isEmpty());

		AccountKey first=AKeyPair.createSeeded(1).getAccountKey();
		AccountKey second=AKeyPair.createSeeded(2).getAccountKey();
		NodeConfig config=NodeConfig.create(JSON.parseJSON5("{seeds: [{key: '0x"+first.toHexString()
			+"', url: 'tcp://peer.example.com:19000'}, {key: '"+second.toHexString()+"', url: 'peer.example.com'},"
			+" {url: 'tls://peer.example.com:443'}, {url: 'did:web:files.example.com'}]}"));
		assertEquals(List.of(new PeerName(URI.create("tcp://peer.example.com:19000"),first),
				new PeerName(URI.create("tcp://peer.example.com:"+Constants.DEFAULT_PEER_PORT),second),
				new PeerName(URI.create("tls://peer.example.com:443"),null),
				new PeerName(URI.create("did:web:files.example.com"),null)),
			P2PNode.seeds(config),"in configured order, a key optional and a missing port the default");

		AVector<ACell> tooMany=Vectors.empty();
		for (int i=0; i<=P2PNode.MAX_SEEDS; i++) {
			tooMany=tooMany.conj(Maps.of(Strings.create("key"),Strings.create(AKeyPair.createSeeded(i).getAccountKey().toHexString()),
				Strings.create("url"),Strings.create("tcp://localhost:1")));
		}
		assertInvalid(tooMany);
		assertInvalid(Strings.create("tcp://localhost:1"));
		assertInvalid(Vectors.of(Maps.of(Strings.create("key"),Strings.create(first.toHexString()))));
		assertInvalid(Vectors.of(Maps.of(Strings.create("key"),Strings.create("0x1234"),Strings.create("url"),Strings.create("tcp://localhost:1"))));
		assertInvalid(Vectors.of(Maps.of(Strings.create("url"),Strings.create("did:convex:13"))));
		assertInvalid(Vectors.of(Maps.of(Strings.create("key"),Strings.create(first.toHexString()),Strings.create("url"),Strings.create("tcp://localhost:1/path"))));
	}

	@Test
	public void testLauncherKeyIsAnEd25519Seed() {
		assertNull(P2PNode.keyPair(null));
		AKeyPair key=AKeyPair.createSeeded(7);
		assertEquals(key.getAccountKey(),P2PNode.keyPair(Strings.create(key.getSeed().toHexString())).getAccountKey());
		AString shortSeed=Strings.create("0x1234");
		assertThrows(IllegalArgumentException.class,() -> P2PNode.keyPair(shortSeed));
		assertThrows(IllegalArgumentException.class,() -> P2PNode.keyPair(CVMLong.ONE));
	}

	private static void assertInvalid(ACell seeds) {
		NodeConfig config=NodeConfig.create(Maps.of(P2PNode.SEEDS,seeds));
		assertThrows(IllegalArgumentException.class,() -> P2PNode.seeds(config));
	}

	@SuppressWarnings("unchecked")
	private static AHashMap<ACell,ACell> registry(P2PNode node) {
		ACell nodes=node.getCursor().get(P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
		return (AHashMap<ACell,ACell>)nodes;
	}
}
