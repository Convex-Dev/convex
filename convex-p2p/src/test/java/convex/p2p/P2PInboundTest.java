package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import convex.api.ConvexRemote;
import convex.auth.did.DID;
import convex.core.ErrorCodes;
import convex.core.Result;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.message.AConnection;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.message.MessageType;
import convex.core.store.AStore;
import convex.core.store.MemoryStore;
import convex.etch.EtchStore;
import convex.net.PeerConnectionException;
import convex.net.PeerRefusedException;
import convex.net.PeerName;
import convex.net.PeerResolver;
import convex.net.Transports;
import convex.node.NodeConfig;
import convex.p2p.P2PNode.Inbound;
import convex.social.Room;

/** Connections from other nodes to a node that serves only the nodes its user allows. */
class P2PInboundTest {

	private final AKeyPair deskKey=AKeyPair.generate();
	private final AKeyPair tauKey=AKeyPair.generate();
	private final AKeyPair mike=AKeyPair.generate();
	private final AccountKey desk=deskKey.getAccountKey();
	private final AccountKey tau=tauKey.getAccountKey();
	private final List<AutoCloseable> resources=new ArrayList<>();

	@AfterEach void tearDown() {
		Collections.reverse(resources);
		List<Executable> closes=new ArrayList<>();
		for (AutoCloseable resource:resources) closes.add(resource::close);
		assertAll("Close what the test opened",closes);
	}

	/** A node that only dials, unless told to listen. */
	private static NodeConfig config() {
		return NodeConfig.create(Maps.of(NodeConfig.PORT,CVMLong.create(-1),NodeConfig.ALLOW_PRIVATE_URL,CVMBool.TRUE));
	}

	private static NodeConfig inbound(ACell setting) {
		return NodeConfig.create(config().getMap().assoc(P2PNode.INBOUND,setting));
	}

	/** Closes the node after the test, then the host it opened. */
	private P2PNode node(AStore store,NodeConfig config,AKeyPair key) {
		P2PNode node=P2PNode.create(store,config,key);
		resources.add(node.getNodeServer().getHost());
		resources.add(node);
		return node;
	}

	private P2PNode launch(NodeConfig config,AKeyPair key) throws Exception {
		MemoryStore store=new MemoryStore();
		resources.add(store);
		P2PNode node=node(store,config,key);
		node.launch();
		return node;
	}

	/** A node serving only those it allows, listening on this computer as the desktop does. */
	private P2PNode desktop() throws Exception {
		P2PNode node=launch(inbound(Strings.create("allowed")),deskKey);
		node.listen(localPort(0));
		return node;
	}

	private static NodeConfig localPort(int port) {
		return NodeConfig.create(Maps.of(NodeConfig.PORT,CVMLong.create(port),NodeConfig.BIND,Strings.create("localhost")));
	}

	/** What a user is given to connect to a node: its address, without its key. */
	private static PeerName address(P2PNode node) {
		return PeerResolver.parse(Transports.endpoint(node.getHostAddress()).toString());
	}

	private static <T> T await(CompletableFuture<T> future) throws Exception {
		return future.get(10,TimeUnit.SECONDS);
	}

	/** Completes once a change to a node's root makes the condition true. */
	private static CompletableFuture<Void> when(P2PNode node,BooleanSupplier condition) {
		var done=new CompletableFuture<Void>();
		var watch=node.getCursor().watch((before,after) -> { if (condition.getAsBoolean()) done.complete(null); });
		if (condition.getAsBoolean()) done.complete(null);
		return done.whenComplete((ignored,error) -> watch.close());
	}

	private static void assertRefused(CompletableFuture<?> connecting) {
		var failure=assertThrows(ExecutionException.class,() -> await(connecting));
		assertInstanceOf(PeerRefusedException.class,PeerConnectionException.unwrap(failure));
	}

	/** Connects a refused node again now, instead of after its usual wait to reconnect. */
	private static void reconnect(P2PNode refused,P2PNode node) throws Exception {
		// It may not have noticed yet that its old connection has closed
		refused.propagationGroup().getConnectionManager().removePeer(node.getNodeKey());
		await(refused.connect(address(node)));
	}

	private static boolean knows(P2PNode node,AccountKey other) {
		return node.getCursor().path(P2PLattice.KEY_P2P,P2PLattice.KEY_NODES,other).exists();
	}

	private static boolean serves(P2PNode node,AccountKey other) {
		return node.propagationGroup().getConnectionManager().hasUpgradedInboundConnection(other);
	}

	/**
	 * Tau's node, whose authors are identities it hosts, dials the desktop. Its user sees
	 * the request and allows it. Tau's node comes back unprompted, after its usual wait to
	 * reconnect, and then each side shares a room with the other.
	 */
	@Test void aNodeAllowedOnRequestSharesRoomsBothWays() throws Exception {
		P2PNode desktop=desktop();
		P2PNode tauNode=launch(config(),tauKey);
		AString agent=DID.forKey(tau).append(":g:agent");
		Room old=tauNode.createRoom(agent,tauKey,"Already there");

		assertRefused(tauNode.connect(address(desktop)));
		assertEquals(List.of(tau),List.copyOf(desktop.requests().value().keySet()));
		assertFalse(knows(desktop,tau));
		assertFalse(knows(tauNode,desk));
		assertFalse(serves(desktop,tau));

		assertTrue(desktop.allow(tau));
		await(desktop.whenInboundConnectionUpgraded(tau));
		await(when(tauNode,() -> knows(tauNode,desk)));
		await(when(desktop,() -> knows(desktop,tau)));
		assertTrue(desktop.requests().value().isEmpty());

		// A room Tau opened before they met, joined by its ID
		desktop.joinRoom(old.roomID());
		share(tauNode,old,agent,tauKey,desktop,DID.forKey(mike.getAccountKey()),mike);
		// A room opened on the desktop afterwards
		Room fresh=desktop.createRoom(mike,"New here");
		tauNode.joinRoom(fresh.roomID());
		share(desktop,fresh,DID.forKey(mike.getAccountKey()),mike,tauNode,agent,tauKey);
	}

	/** Each side posts to a room and sees the other's post. */
	private void share(P2PNode owner,Room room,AString creator,AKeyPair creatorKey,
			P2PNode member,AString guest,AKeyPair guestKey) throws Exception {
		Blob id=room.roomID();
		await(when(member,() -> member.rooms().room(id)!=null));
		var question=room.post(creator,creatorKey::signData,"Hello from "+creator,null);
		owner.getNodeServer().getHost().sync();
		await(when(member,() -> member.rooms().room(id).get(question)!=null));
		var answer=member.rooms().room(id).post(guest,guestKey::signData,"Hello back",question);
		member.getNodeServer().getHost().sync();
		await(when(owner,() -> room.get(answer)!=null));
		assertEquals(guest,room.get(answer).actor());
	}

	/** A node allowed beforehand is served from its first request: its own record, pushed as it connects. */
	@Test void anAllowedNodeIsServedAtOnce() throws Exception {
		P2PNode desktop=desktop();
		desktop.allow(tau);
		P2PNode tauNode=launch(config(),tauKey);

		// Connecting fails if the first push is refused, so succeeding needed no second try
		assertEquals(desk,await(tauNode.connect(desk,desktop.getHostAddress())).getVerifiedPeer());
		assertTrue(knows(desktop,tau));
		assertTrue(knows(tauNode,desk));
		assertTrue(desktop.requests().value().isEmpty());
		assertEquals(0,desktop.propagationGroup().getInboundStats().mergesRejected());
	}

	@Test void aBlockedNodeStaysOutThoughAllowed() throws Exception {
		P2PNode desktop=desktop();
		desktop.allow(tau);
		desktop.block(tau);
		P2PNode tauNode=launch(config(),tauKey);
		assertRefused(tauNode.connect(desk,desktop.getHostAddress()));
		assertFalse(knows(desktop,tau));
		assertTrue(desktop.requests().value().isEmpty(),"its user has already answered");
	}

	@Test void blockingAnswersARequest() throws Exception {
		P2PNode desktop=desktop();
		P2PNode tauNode=launch(config(),tauKey);
		assertRefused(tauNode.connect(desk,desktop.getHostAddress()));
		assertTrue(desktop.requests().value().containsKey(tau));
		assertTrue(desktop.block(tau));
		assertTrue(desktop.requests().value().isEmpty());
	}

	/** A node this node chose to connect to needs no permission, on that connection or one of its own. */
	@Test void aNodeThisNodeDialledIsServed() throws Exception {
		P2PNode desktop=desktop();
		P2PNode tauNode=launch(NodeConfig.localNetwork(),tauKey).serveAllInbound();
		await(desktop.connect(tau,tauNode.getHostAddress()));
		await(tauNode.whenInboundConnectionUpgraded(desk));
		assertFalse(desktop.isAllowed(tau));
		var received=new LinkedBlockingQueue<ACell>();
		desktop.setMessageHandler(message -> received.add(message.value()));
		assertTrue(tauNode.sendMessage(desk,Strings.create("hello")));
		assertEquals(Strings.create("hello"),received.poll(10,TimeUnit.SECONDS));

		Room room=tauNode.createRoom(tauKey,"Tau's room");
		desktop.joinRoom(room.roomID());
		share(tauNode,room,DID.forKey(tau),tauKey,desktop,DID.forKey(mike.getAccountKey()),mike);
		assertEquals(desk,await(tauNode.connect(address(desktop))).getVerifiedPeer());
		assertTrue(desktop.requests().value().isEmpty());
	}

	/** Point messages need the same permission as everything else a node sends. */
	@Test void aNodeThatConnectedInCanStillBeConnectedTo() throws Exception {
		P2PNode desktop=desktop();
		desktop.allow(tau);
		P2PNode tauNode=launch(NodeConfig.localNetwork(),tauKey).serveAllInbound();
		await(tauNode.connect(desk,desktop.getHostAddress()));
		await(desktop.whenInboundConnectionUpgraded(tau));

		assertEquals(tau,await(desktop.connect(tau,tauNode.getHostAddress())).getVerifiedPeer());
	}

	@Test void aRefusedNodeCanSendNoMessage() throws Exception {
		P2PNode desktop=desktop();
		var received=new LinkedBlockingQueue<ACell>();
		desktop.setMessageHandler(message -> received.add(message.value()));
		P2PNode tauNode=launch(config(),tauKey);
		assertRefused(tauNode.connect(desk,desktop.getHostAddress()));
		assertTrue(tauNode.sendMessage(desk,Strings.create("refused")),"sent, though not taken");
		// One connection's messages are handled in order, so an answer to this shows the first was
		Result query=await(tauNode.propagationGroup().getConnectionManager().getConnection(desk).request(
			Message.create(MessageType.LATTICE_QUERY,Vectors.of(MessageTag.LATTICE_QUERY,null,Vectors.empty()))));
		assertEquals(ErrorCodes.TRUST,query.getErrorCode());

		desktop.allow(tau);
		reconnect(tauNode,desktop);
		assertTrue(tauNode.sendMessage(desk,Strings.create("allowed")));
		assertEquals(Strings.create("allowed"),received.poll(10,TimeUnit.SECONDS),"and nothing before it");
	}

	@Test void disallowingANodeEndsItsConnection() throws Exception {
		P2PNode desktop=desktop();
		desktop.allow(tau);
		P2PNode tauNode=launch(config(),tauKey);
		await(tauNode.connect(desk,desktop.getHostAddress()));
		AConnection route=await(desktop.whenInboundConnectionUpgraded(tau));
		assertTrue(desktop.disallow(tau));
		assertTrue(route.isClosed());
		assertFalse(serves(desktop,tau));
		assertFalse(desktop.disallow(tau));
	}

	@Test void whoIsServedCanChangeWhileRunning() throws Exception {
		P2PNode desktop=desktop();
		P2PNode tauNode=launch(config(),tauKey);
		assertRefused(tauNode.connect(desk,desktop.getHostAddress()));

		desktop.setInbound(Inbound.ANYONE);
		assertTrue(desktop.requests().value().isEmpty());
		reconnect(tauNode,desktop);
		AConnection route=await(desktop.whenInboundConnectionUpgraded(tau));

		desktop.setInbound(Inbound.ALLOWED);
		assertEquals(Inbound.ALLOWED,desktop.getInbound());
		assertTrue(route.isClosed());
	}

	@Test void allowedNodesSurviveARestart() throws Exception {
		EtchStore store=EtchStore.createTemp("allowed-restart");
		resources.add(store);
		AccountKey other=AKeyPair.generate().getAccountKey();
		P2PNode first=node(store,config(),deskKey);
		assertTrue(first.allow(tau));
		assertFalse(first.allow(tau));
		assertTrue(first.allow(other));
		assertTrue(first.disallow(other));
		try (var host=first.getNodeServer().getHost(); first) {
			first.getApplication().sync();
		}
		store.close();
		// Its file opened afresh, as a new process does, so that everything is decoded from it
		EtchStore reopened=EtchStore.create(store.getFile());
		resources.add(reopened);
		P2PNode second=node(reopened,config(),deskKey);
		assertTrue(second.isAllowed(tau));
		assertEquals(List.of(tau),second.allowedNodes());
	}

	@Test void settingsAreReadStrictly() {
		assertEquals(Inbound.ANYONE,P2PNode.inbound(NodeConfig.create()));
		assertEquals(Inbound.ANYONE,P2PNode.inbound(inbound(Strings.create("anyone"))));
		assertEquals(Inbound.ALLOWED,P2PNode.inbound(inbound(Strings.create("allowed"))));
		for (ACell invalid:List.of(Strings.create("Allowed"),Strings.create("nobody"),Strings.empty(),CVMBool.TRUE)) {
			assertThrows(IllegalArgumentException.class,() -> P2PNode.create(new MemoryStore(),inbound(invalid),deskKey));
		}
	}

	@Test void listeningStartsAndStopsWhileRunning() throws Exception {
		P2PNode desktop=launch(config(),deskKey);
		assertNull(desktop.getHostAddress());
		assertFalse(desktop.stopListening());
		assertThrows(IllegalArgumentException.class,() -> desktop.listen(NodeConfig.port(-1)));

		InetSocketAddress address=desktop.listen(localPort(0));
		assertEquals(InetAddress.getLoopbackAddress(),address.getAddress());
		assertEquals(address,desktop.getHostAddress());
		assertThrows(IllegalStateException.class,() -> desktop.listen(localPort(0)));
		P2PNode tauNode=launch(config(),tauKey);
		await(tauNode.connect(desk,address));

		assertTrue(desktop.stopListening());
		assertNull(desktop.getHostAddress());
		assertThrows(IOException.class,() -> ConvexRemote.connect(address));
		assertTrue(desktop.isRunning());
		assertEquals(address.getPort(),desktop.listen(localPort(address.getPort())).getPort());
		desktop.close();
		assertNull(desktop.getHostAddress());
	}

	/** A connection from an address, on which a node has proved its key. */
	private static final class Proved extends AConnection {
		private final InetSocketAddress address;
		private boolean closed;
		Proved(AccountKey key,String ip) throws IOException {
			setTrustedKey(key);
			address=new InetSocketAddress(InetAddress.getByName(ip),40000);
		}
		@Override public boolean sendMessage(Message message) { return !closed; }
		@Override public boolean trySendMessage(Message message) { return !closed; }
		@Override public InetSocketAddress getRemoteAddress() { return address; }
		@Override public boolean isClosed() { return closed; }
		@Override public void close() { closed=true; }
		@Override public long getReceivedCount() { return 0; }
	}

	@Test void requestsAreBoundedAndOnePerAddress() throws Exception {
		var time=new AtomicLong();
		var requests=new ConnectionRequests(() -> CVMLong.create(time.incrementAndGet()));
		var view=requests.view();
		AccountKey first=AKeyPair.generate().getAccountKey();
		var connection=new Proved(first,"192.0.2.1");
		requests.record(connection,first);
		requests.record(connection,first);
		AHashMap<Keyword,ACell> request=view.value().get(first);
		assertEquals(CVMLong.create(1),request.get(ConnectionRequests.FIRST_TRIED));
		assertEquals(CVMLong.create(2),request.get(ConnectionRequests.LAST_TRIED));
		assertEquals(Strings.create("192.0.2.1"),request.get(ConnectionRequests.ADDRESS));

		// Another key from the same address replaces it
		AccountKey second=AKeyPair.generate().getAccountKey();
		requests.record(new Proved(second,"192.0.2.1"),second);
		assertEquals(List.of(second),List.copyOf(view.value().keySet()));

		// The one tried longest ago makes room
		for (int i=0; i<ConnectionRequests.MAX_REQUESTS; i++) {
			AccountKey key=AKeyPair.generate().getAccountKey();
			requests.record(new Proved(key,"198.51.100."+i),key);
		}
		assertEquals(ConnectionRequests.MAX_REQUESTS,view.value().count());
		assertFalse(view.value().containsKey(second));

		// A node whose request has gone can still be made to connect again
		assertFalse(connection.isClosed());
		requests.remove(first);
		assertTrue(connection.isClosed());
		requests.clear();
		assertTrue(view.value().isEmpty());
	}
}
