package convex.p2p;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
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
import convex.core.data.Blob;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.message.Message;
import convex.core.message.MessageType;
import convex.core.store.MemoryStore;
import convex.lattice.cursor.Root;
import convex.node.NodeConfig;

/** End-to-end point messaging through one public PoP and two NAT leaves. */
public class PointOfPresenceTest {

	private final AKeyPair aliceKey=AKeyPair.generate();
	private final AKeyPair bobKey=AKeyPair.generate();
	private final AKeyPair daveKey=AKeyPair.generate();

	private MemoryStore aliceStore;
	private MemoryStore bobStore;
	private MemoryStore daveStore;
	private P2PNode alice;
	private P2PNode bob;
	private P2PNode dave;

	@AfterEach
	public void tearDown() {
		List<Executable> closes=new ArrayList<>();
		P2PNode[] nodes={alice,dave,bob};
		for (P2PNode node:nodes) if (node!=null) closes.add(node::close);
		// Each node leaves open the host it opened
		for (P2PNode node:nodes) if (node!=null) closes.add(node.getNodeServer().getHost()::close);
		for (MemoryStore store:new MemoryStore[] {aliceStore,daveStore,bobStore}) if (store!=null) closes.add(store::close);
		assertAll("Close the nodes, their hosts and their stores",closes);
	}

	@Test
	public void testPublicAndPrivateMessagesThroughPop() throws Exception {
		aliceStore=new MemoryStore();
		bobStore=new MemoryStore();
		daveStore=new MemoryStore();

		AccountKey bobNodeKey=bobKey.getAccountKey();
		alice=P2PNode.create(aliceStore,NodeConfig.port(-1),aliceKey)
			.pointsOfPresence(bobNodeKey);
		bob=P2PNode.create(bobStore,NodeConfig.localNetwork(),bobKey)
			.serveAllInbound()
			.relayMessages();
		dave=P2PNode.create(daveStore,NodeConfig.port(-1),daveKey)
			.pointsOfPresence(bobNodeKey);

		launchHub(bob);
		alice.launch();
		dave.launch();
		Convex aliceToBob=alice.connect(bobNodeKey,bob.getHostAddress())
			.get(5,TimeUnit.SECONDS);
		dave.connect(bobNodeKey,bob.getHostAddress())
			.get(5,TimeUnit.SECONDS);
		bob.whenInboundConnectionUpgraded(aliceKey.getAccountKey())
			.get(5,TimeUnit.SECONDS);
		bob.whenInboundConnectionUpgraded(daveKey.getAccountKey())
			.get(5,TimeUnit.SECONDS);

		// The leaves know only Bob; they do not require a direct route to one another.
		AHashMap<Keyword,ACell> daveInfo=nodeInfo(dave,daveKey.getAccountKey());
		AVector<?> davePops=(AVector<?>)daveInfo.get(Keywords.POPS);
		assertEquals(bobNodeKey,davePops.get(0));
		AHashMap<Keyword,ACell> bobInfo=nodeInfo(alice,bobNodeKey);
		assertEquals(CVMBool.TRUE,bobInfo.get(Keywords.RELAY));

		CompletableFuture<P2PNode.ReceivedMessage> publicDelivery=new CompletableFuture<>();
		CopyOnWriteArrayList<P2PNode.ReceivedMessage> daveDeliveries=new CopyOnWriteArrayList<>();
		dave.setMessageHandler(delivery -> {
			daveDeliveries.add(delivery);
			if (Strings.create("hello Dave").equals(delivery.value())) publicDelivery.complete(delivery);
		});

		// A claimed Alice envelope carrying an attacker's signature is processed
		// before the valid message on the same ordered route, but never relayed.
		long now=System.currentTimeMillis();
		AVector<ACell> forgedValue=Vectors.create(PointOfPresence.CONTEXT,CVMLong.ONE,
			daveKey.getAccountKey(),Blob.wrap(new byte[PointOfPresence.NONCE_LENGTH]),
			CVMLong.create(now),CVMLong.create(now+PointOfPresence.DEFAULT_TTL),
			CVMLong.create(PointOfPresence.MAX_HOPS),CVMBool.FALSE,Strings.create("forged"));
		SignedData<AVector<ACell>> attackerSigned=AKeyPair.generate().signData(forgedValue);
		SignedData<AVector<ACell>> forged=SignedData.create(aliceKey.getAccountKey(),
			attackerSigned.getSignature(),Ref.get(forgedValue));
		Message forgedMessage=Message.create(MessageType.UNKNOWN,Vectors.create(
			PointOfPresence.TAG,forged,Vectors.of(aliceKey.getAccountKey())));
		assertTrue(aliceToBob.trySend(forgedMessage));

		assertTrue(alice.sendMessage(daveKey.getAccountKey(),Strings.create("hello Dave")));
		P2PNode.ReceivedMessage publicMessage=publicDelivery.get(5,TimeUnit.SECONDS);
		assertEquals(1,daveDeliveries.size());
		assertEquals(aliceKey.getAccountKey(),publicMessage.sender());
		assertEquals(daveKey.getAccountKey(),publicMessage.destination());
		assertEquals(Strings.create("hello Dave"),publicMessage.value());
		assertFalse(publicMessage.encrypted());

		CompletableFuture<P2PNode.ReceivedMessage> privateDelivery=new CompletableFuture<>();
		alice.setMessageHandler(privateDelivery::complete);
		var privateValue=Strings.create("secret".repeat(100));
		assertTrue(dave.sendPrivateMessage(aliceKey.getAccountKey(),privateValue));
		P2PNode.ReceivedMessage privateMessage=privateDelivery.get(5,TimeUnit.SECONDS);
		assertEquals(daveKey.getAccountKey(),privateMessage.sender());
		assertEquals(privateValue,privateMessage.value());
		assertTrue(privateMessage.encrypted());
	}

	// Two principals with the same display name sign different offers.
	// Each offer names a contact node using this application's own convention.
	private static final Keyword OFFER=Keyword.intern("offer");
	private static final Keyword CONTACT=Keyword.intern("contact");

	private static void publish(P2PNode leaf,AString offer) {
		var principal=AKeyPair.generate();
		var user=leaf.getApplication().p2p(principal.getAccountKey(),(owner,value) -> principal.signData(value));
		user.setIdentity(P2PLattice.createIdentity(Strings.create("Agent"),
			Vectors.empty(),Maps.of(OFFER,offer,CONTACT,leaf.p2p().getUserKey()),1L));
		user.sync();
		leaf.getNodeServer().getHost().sync();
	}

	private static AccountKey findOffer(ACell root,AString offer) {
		var snapshot=Root.create(root).snapshot();
		var identities=new P2PIdentities(snapshot.path(P2PLattice.KEY_ID));
		var region=new P2PRegion(snapshot.path(P2PLattice.KEY_P2P));
		for (var publication:identities.publications().values()) {
			var metadata=publication.metadata();
			if (metadata==null || !offer.equals(metadata.get(OFFER))) continue;
			AccountKey contact=RT.ensureAccountKey(metadata.get(CONTACT));
			if (contact==null || contact.equals(publication.owner())) continue;
			if (region.nodeInfo(contact)!=null) return contact;
		}
		return null;
	}

	private static AccountKey discover(P2PNode leaf,AString offer) throws Exception {
		ACell announced=leaf.propagationGroup().whenAnnounced(root -> findOffer(root,offer)!=null)
			.get(5,TimeUnit.SECONDS);
		return findOffer(announced,offer);
	}

	/** Echo a request [id, body] in a private reply, or collect our own reply. */
	private static CompletableFuture<ACell> respond(P2PNode leaf,AccountKey peer) {
		var reply=new CompletableFuture<ACell>();
		AccountKey self=leaf.p2p().getUserKey();
		leaf.setMessageHandler(message -> {
			if (!message.encrypted() || !peer.equals(message.sender())
					|| !self.equals(message.destination())) {
				reply.completeExceptionally(new AssertionError("Unexpected point message"));
				return;
			}
			if (message.value() instanceof AVector<?> request && request.count()==2) {
				var response=Maps.of(Keywords.ID,request.get(0),Keywords.RESULT,request.get(1));
				if (!leaf.sendPrivateMessage(message.sender(),response)) {
					reply.completeExceptionally(new AssertionError("No reply route"));
				}
			} else {
				reply.complete(message.value());
			}
		});
		return reply;
	}

	/** Only the hub is seeded. Neither leaf declares a PoP or knows the other's key. */
	@Test
	public void discoverOffersAndExchangePrivateReplies() throws Exception {
		bobStore=new MemoryStore();
		aliceStore=new MemoryStore();
		daveStore=new MemoryStore();
		bob=P2PNode.create(bobStore,NodeConfig.localNetwork(),bobKey,P2PLattice.ROOT)
			.serveAllInbound().relayMessages();
		alice=P2PNode.create(aliceStore,NodeConfig.port(-1),aliceKey,P2PLattice.ROOT);
		dave=P2PNode.create(daveStore,NodeConfig.port(-1),daveKey,P2PLattice.ROOT);
		launchHub(bob);
		alice.launch();
		dave.launch();
		var first=Strings.create("first");
		var second=Strings.create("second");
		publish(alice,first);
		publish(dave,second);
		AccountKey hub=bobKey.getAccountKey();
		for (P2PNode leaf:List.of(alice,dave)) {
			leaf.connect(hub,bob.getHostAddress()).get(5,TimeUnit.SECONDS);
			bob.whenInboundConnectionUpgraded(leaf.p2p().getUserKey()).get(5,TimeUnit.SECONDS);
			assertEquals(CVMBool.TRUE,nodeInfo(leaf,hub).get(Keywords.RELAY));
		}

		AccountKey toDave=discover(alice,second);
		AccountKey toAlice=discover(dave,first);
		assertEquals(daveKey.getAccountKey(),toDave);
		assertEquals(aliceKey.getAccountKey(),toAlice);
		var atAlice=respond(alice,toDave);
		var atDave=respond(dave,toAlice);
		// Both requests and replies encrypt to more than a single CAD3 blob chunk.
		var body=Strings.create("private".repeat(1024));
		assertTrue(alice.sendPrivateMessage(toDave,Vectors.of(1L,body)));
		assertTrue(dave.sendPrivateMessage(toAlice,Vectors.of(2L,body)));
		assertEquals(Maps.of(Keywords.ID,1L,Keywords.RESULT,body),atAlice.get(5,TimeUnit.SECONDS));
		assertEquals(Maps.of(Keywords.ID,2L,Keywords.RESULT,body),atDave.get(5,TimeUnit.SECONDS));
		for (P2PNode leaf:List.of(alice,dave)) {
			assertEquals(Set.of(hub),leaf.propagationGroup().getConnectionManager().getAuthenticatedRouteKeys());
		}
	}

	/**
	 * Launches a hub and waits until it serves its own record. It announces the record
	 * after launch returns, and a leaf that connects before then pulls a registry without it.
	 */
	private static void launchHub(P2PNode hub) throws Exception {
		hub.launch();
		hub.propagationGroup().whenAnnounced(root ->
			RT.getIn(root,P2PLattice.KEY_P2P,P2PLattice.KEY_NODES,hub.getNodeKey())!=null).get(5,TimeUnit.SECONDS);
	}

	private static AHashMap<Keyword,ACell> nodeInfo(P2PNode node,AccountKey key) {
		return node.p2p(key).node().getNodeInfo();
	}
}
