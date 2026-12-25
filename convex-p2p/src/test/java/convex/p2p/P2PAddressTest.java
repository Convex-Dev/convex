package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import convex.api.Convex;
import convex.core.crypto.AKeyPair;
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
		socket.setSoTimeout(4000);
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
		try (Convex sender=Convex.connect(node.getHostAddress(),null,AKeyPair.generate())) {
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
		P2PNode node=launch(NodeConfig.localNetwork(),LatticePropagatorConfig.create(),nodeKey);
		AccountKey named=peerKey.getAccountKey();
		InetSocketAddress given=new InetSocketAddress("127.0.0.1",peer.getPort());
		AVector<AString> operator=Vectors.of(s(Transports.endpoint(given).toString()));

		// Connecting pulls the peer's registry, and with it the peer's own record
		node.connect(named,given).get(TIMEOUT,TimeUnit.SECONDS);
		long later=System.currentTimeMillis()+60_000;
		try (ServerSocket elsewhere=new ServerSocket(0)) {
			elsewhere.setSoTimeout(4000);
			offer(node,record(peerKey,later,s("tcp://localhost:"+elsewhere.getLocalPort())));
			AVector<AString> kept=candidates(node).get(named).transports;

			// The route drops, and the node dials the peer again
			peer.close();
			assertThrows(SocketTimeoutException.class,elsewhere::accept,"the node dialled where the record said");
			assertEquals(operator,kept,"a record naming another address");
		}

		offer(node,record(peerKey,later+1));
		assertEquals(operator,candidates(node).get(named).transports,"a record with nothing to dial");
	}

	/**
	 * An address the operator did not give is not dialled where it leads to a private
	 * address: not from a node's record, as a literal or a name, not for a peer named
	 * by key alone, and not from this node's own contact records.
	 */
	@Test
	public void testNoPrivateAddressIsDialledUnasked() throws Exception {
		P2PNode node=listener(false);
		try (ServerSocket local=loopbackSocket()) {
			int port=local.getLocalPort();
			AccountKey named=peerKey.getAccountKey();
			node.propagationGroup().getConnectionManager().addPeer(named);
			AHashMap<ACell,SignedData<ACell>> records=record(peerKey,1L,s("tcp://127.0.0.1:"+port));
			records=records.merge(record(AKeyPair.generate(),1L,s("tcp://127.0.0.1:"+port)));
			records=records.merge(record(AKeyPair.generate(),1L,s("tcp://localhost:"+port)));
			records=records.merge(record(AKeyPair.generate(),1L,s("tcp://2130706433:"+port)));
			offer(node,records);
			assertEquals(4,candidates(node).size(),"each is a candidate, refused only when dialled");

			node.getApplication().contacts().contacted(AKeyPair.generate().getAccountKey(),s("tcp://127.0.0.1:"+port));
			assertEquals(1,node.knownGoodNodes().size());
			node.seed(List.of());

			assertThrows(SocketTimeoutException.class,local::accept,"the node dialled a loopback address");
		}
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
