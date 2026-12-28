package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.channels.ServerSocketChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import convex.api.Convex;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.message.MessageType;
import convex.core.store.MemoryStore;
import convex.net.Transports;
import convex.node.LatticeConnectionManager.DesiredPeer;
import convex.node.LatticePropagatorConfig;
import convex.node.NodeConfig;

/**
 * The addresses a node dials: where its operator said for a peer the operator named,
 * and never a private address that only another node supplied, unless private URLs
 * are allowed.
 */
public class P2PAddressTest {

	private static final long TIMEOUT=10;

	private final AKeyPair peerKey=AKeyPair.generate();
	private final AKeyPair nodeKey=AKeyPair.generate();
	private final List<AutoCloseable> resources=new ArrayList<>();

	@AfterEach
	public void tearDown() {
		Collections.reverse(resources);
		List<Executable> closes=new ArrayList<>();
		for (AutoCloseable resource:resources) closes.add(resource::close);
		assertAll("Close what the test opened",closes);
	}

	private static AString s(String text) {
		return Strings.create(text);
	}

	private P2PNode launch(NodeConfig config,LatticePropagatorConfig group,AKeyPair key) throws Exception {
		MemoryStore store=new MemoryStore();
		resources.add(store);
		P2PNode node=P2PNode.create(store,config,group,key);
		resources.add(node.getNodeServer().getHost());
		resources.add(node);
		node.serveAllInbound().launch();
		return node;
	}

	/** A listening node that advertises nothing and fills its slots from the candidates it is offered. */
	private P2PNode listener(boolean allowPrivate) throws Exception {
		NodeConfig config=NodeConfig.create(Maps.of(
			NodeConfig.PORT,CVMLong.ZERO,
			NodeConfig.ALLOW_PRIVATE_URL,CVMBool.create(allowPrivate)));
		return launch(config,LatticePropagatorConfig.create(),nodeKey);
	}

	private static ServerSocket loopbackSocket() throws Exception {
		ServerSocket socket=new ServerSocket(0,50,InetAddress.getLoopbackAddress());
		socket.setSoTimeout((int)TimeUnit.SECONDS.toMillis(TIMEOUT));
		return socket;
	}

	private static AHashMap<ACell,SignedData<ACell>> record(AKeyPair key,long timestamp,AString... transports) {
		return P2PLattice.createSignedEntry(key,P2PLattice.createNodeInfo(Vectors.of((Object[])transports),
			s("test"),s("test"),null,timestamp));
	}

	private static Map<AccountKey,DesiredPeer> candidates(P2PNode node) {
		return node.propagationGroup().getConnectionManager().getDesiredPeers();
	}

	/** Offers registry records over an unverified connection; discovery runs before the reply. */
	private static void offer(P2PNode node,AHashMap<ACell,SignedData<ACell>> records) throws Exception {
		// A one-shot sender must not answer a challenge and become a replication route.
		try (Convex sender=Convex.connect(node.getHostAddress())) {
			Message update=Message.create(MessageType.LATTICE_VALUE,Vectors.create(
				MessageTag.LATTICE_VALUE,null,NodeDirectory.REGISTRY_PATH,records));
			assertFalse(sender.request(update).get(TIMEOUT,TimeUnit.SECONDS).isError());
		}
	}

	/**
	 * A peer the operator named at an address is dialled only there. The peer's own
	 * signed record, however new, neither moves the dial elsewhere nor removes it.
	 */
	@Test
	public void testANamedPeersRecordDoesNotReplaceTheOperatorsAddress() throws Exception {
		P2PNode peer=launch(NodeConfig.localNetwork(),LatticePropagatorConfig.create(),peerKey);
		// Do not advertise a reverse route that would make redial unnecessary.
		P2PNode node=listener(true);
		AccountKey named=peerKey.getAccountKey();
		InetSocketAddress given=new InetSocketAddress("127.0.0.1",peer.getPort());
		AVector<AString> operator=Vectors.of(s(Transports.endpoint(given).toString()));

		// Connecting pulls the peer's registry, and with it the peer's own record
		Convex original=node.connect(named,given).get(TIMEOUT,TimeUnit.SECONDS);
		long later=System.currentTimeMillis()+60_000;
		AString elsewhere=s("tcp://localhost:"+node.getPort());
		offer(node,record(peerKey,later,elsewhere));
		var listed=node.p2p(named).node();
		assertEquals(Vectors.of(elsewhere),listed.getNodeInfo().get(Keywords.TRANSPORTS));
		assertEquals(operator,candidates(node).get(named).transports,"a record naming another address");

		// Check the actual discovery decision after losing the route. The manager's
		// testDiscoveryNeverReplacesAnOperatorAddress advances its clock through
		// the retry backoff and checks the endpoint passed to the transport.
		var manager=node.propagationGroup().getConnectionManager();
		var disconnected=manager.whenDisconnected(named);
		original.close();
		manager.markActive(named);
		disconnected.get(TIMEOUT,TimeUnit.SECONDS);
		assertEquals(operator,candidates(node).get(named).transports,"the target for reconnection");

		offer(node,record(peerKey,later+1));
		assertEquals(Vectors.empty(),listed.getNodeInfo().get(Keywords.TRANSPORTS));
		assertEquals(operator,candidates(node).get(named).transports,"a record with nothing to dial");
	}

	/**
	 * An address the operator did not give is not dialled where it leads to a private
	 * address: not from a node's record, as a literal or a name, not for a peer named
	 * by key alone.
	 */
	@Test
	public void testNoPrivateAddressIsDialledUnasked() throws Exception {
		P2PNode node=listener(false);
		try (var local=ServerSocketChannel.open()) {
			local.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(),0)).configureBlocking(false);
			int port=local.socket().getLocalPort();
			AccountKey named=peerKey.getAccountKey();
			var manager=node.propagationGroup().getConnectionManager();
			manager.addPeer(named);
			AHashMap<ACell,SignedData<ACell>> records=record(peerKey,1L,s("tcp://127.0.0.1:"+port));
			records=records.merge(record(AKeyPair.generate(),1L,s("tcp://127.0.0.1:"+port)));
			records=records.merge(record(AKeyPair.generate(),1L,s("tcp://localhost:"+port)));
			records=records.merge(record(AKeyPair.generate(),1L,s("tcp://2130706433:"+port)));
			// Count first failures by key so retries cannot stand in for untried addresses.
			var remaining=ConcurrentHashMap.<ACell>newKeySet();
			remaining.addAll(records.keySet());
			var refused=new CompletableFuture<Void>();
			manager.setContactHandlers(null,key -> {
				if (remaining.remove(key) && remaining.isEmpty()) refused.complete(null);
			});
			offer(node,records);
			assertEquals(4,candidates(node).size(),"each is a candidate, refused only when dialled");
			refused.get(TIMEOUT,TimeUnit.SECONDS);
			try (var unexpected=local.accept()) {
				assertNull(unexpected,"the node dialled a loopback address");
			}
		}
	}

	/** Addresses remembered from earlier contacts must pass the same public-address lookup. */
	@Test
	public void testContactAddressIsCheckedBeforeDialling() throws Exception {
		P2PNode node=listener(false);
		var refused=new CompletableFuture<String>();
		// Observe the first lookup, without waiting for the seed round's retry backoff.
		node.propagationGroup().getConnectionManager().setFoundAddressLookup(host -> {
			try {
				return NodeConfig.publicAddress(host);
			} catch (IOException e) {
				refused.complete(host);
				throw e;
			}
		});
		node.getApplication().contacts().contacted(peerKey.getAccountKey(),s("tcp://127.0.0.1:"+node.getPort()));
		assertEquals(1,node.knownGoodNodes().size());
		node.seed(List.of());
		assertEquals("127.0.0.1",refused.get(TIMEOUT,TimeUnit.SECONDS));
	}

	/** A development network that allows private URLs dials them as before, from records and contact records alike. */
	@Test
	public void testPrivateAddressesAreDialledWhereAllowed() throws Exception {
		P2PNode node=listener(true);
		try (ServerSocket listed=loopbackSocket(); ServerSocket reached=loopbackSocket()) {
			offer(node,record(AKeyPair.generate(),1L,s("tcp://localhost:"+listed.getLocalPort())));
			listed.accept().close();

			node.getApplication().contacts().contacted(AKeyPair.generate().getAccountKey(),
				s("tcp://127.0.0.1:"+reached.getLocalPort()));
			node.seed(List.of());
			reached.accept().close();
		}
	}
}
