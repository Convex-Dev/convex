package convex.p2p;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import convex.api.Convex;
import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.message.AConnection;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.message.MessageType;
import convex.core.store.MemoryStore;
import convex.etch.EtchStore;
import convex.lattice.ALocalComponent;
import convex.lattice.ATimestampedComponent;
import convex.lattice.IndexComponent;
import convex.lattice.LocalLattice;
import convex.lattice.OwnedIndex;
import convex.lattice.ProjectedComponent;
import convex.lattice.TimestampOrder;
import convex.lattice.cursor.Root;
import convex.lattice.generic.KeyedLattice;
import convex.node.LatticePropagatorConfig;
import convex.node.NodeConfig;

/**
 * Discovered nodes are connection candidates, never wanted peers: however many
 * records discovery holds, they cannot stop an operator's connection or a joining
 * node's return route.
 */
public class P2PDiscoveryTest {

	private static final int CANDIDATES=4;

	private final AKeyPair hubKey=AKeyPair.generate();
	private final AKeyPair peerKey=AKeyPair.generate();
	private final AKeyPair leafKey=AKeyPair.generate();

	private MemoryStore hubStore,peerStore,leafStore;
	private P2PNode hub,peer,leaf;

	@AfterEach
	public void tearDown() {
		List<Executable> closes=new ArrayList<>();
		P2PNode[] nodes={leaf,peer,hub};
		for (P2PNode node:nodes) if (node!=null) closes.add(node::close);
		// Each node leaves open the host it opened
		for (P2PNode node:nodes) if (node!=null) closes.add(node.getNodeServer().getHost()::close);
		for (MemoryStore store:new MemoryStore[] {leafStore,peerStore,hubStore}) if (store!=null) closes.add(store::close);
		assertAll("Close the nodes, their hosts and their stores",closes);
	}

	/** Neither leaf listens. A signed node record and a later identity travel via the hub. */
	@Test
	public void outboundLeavesDiscoverEachOtherWithoutADirectRoute() throws Exception {
		hubStore=new MemoryStore();
		peerStore=new MemoryStore();
		leafStore=new MemoryStore();
		hub=P2PNode.create(hubStore,NodeConfig.localNetwork(),hubKey,P2PLattice.ROOT).serveAllInbound();
		peer=P2PNode.create(peerStore,NodeConfig.port(-1),peerKey,P2PLattice.ROOT);
		leaf=P2PNode.create(leafStore,NodeConfig.port(-1),leafKey,P2PLattice.ROOT);
		hub.launch();
		peer.launch();
		leaf.launch();
		for (P2PNode client:List.of(peer,leaf)) {
			client.connect(hubKey.getAccountKey(),hub.getHostAddress()).get(5,TimeUnit.SECONDS);
			hub.whenInboundConnectionUpgraded(client.p2p().getUserKey()).get(5,TimeUnit.SECONDS);
		}

		for (P2PNode client:List.of(peer,leaf)) {
			var other=client.p2p(client==peer?leafKey.getAccountKey():peerKey.getAccountKey());
			client.propagationGroup().whenAnnounced(v -> other.node().getNodeInfo()!=null)
				.get(5,TimeUnit.SECONDS);
			assertEquals(Vectors.empty(),other.node().getNodeInfo().get(Keywords.TRANSPORTS));
		}
		var key=leafKey.getAccountKey();
		var discovered=peer.p2p(key);
		assertNull(discovered.getIdentity());

		var name=Strings.create("leaf");
		var user=leaf.p2p();
		user.setIdentity(name,Vectors.of(key),100);
		user.sync();
		leaf.getNodeServer().getHost().sync();
		peer.propagationGroup().whenAnnounced(v -> discovered.getIdentity()!=null)
			.get(5,TimeUnit.SECONDS);
		assertEquals(name,discovered.getIdentity().get(P2PLattice.ID_NAME));
		for (P2PNode client:List.of(peer,leaf)) {
			assertEquals(Set.of(hubKey.getAccountKey()),
				client.propagationGroup().getConnectionManager().getAuthenticatedRouteKeys());
		}
	}

	/** The example publisher labels node keys. A signed empty index withdraws all listings. */
	private static ACell directoryTimestamp(AHashMap<Keyword,ACell> record) {
		if (!(record.get(Keywords.NODES) instanceof Index<?,?> nodes)) return null;
		for (var entry:nodes.entrySet()) {
			if (RT.ensureAccountKey(entry.getKey())==null || !(entry.getValue() instanceof AString)) return null;
		}
		return record.get(Keywords.TIMESTAMP);
	}

	/** This example remembers one directory even when the node has no route or replica. */
	private static final class Selection extends ALocalComponent {
		Selection(P2PNode node,AKeyPair key) {
			super(node.getCursor(),Keyword.intern("example"),key.getAccountKey(),key::signData,() -> CVMLong.ONE);
		}

		void select(AString publisher) {
			cursor().update(record -> record.assoc(Keywords.OWNER,publisher));
		}

		AString publisher() {
			return RT.ensureString(value().get(Keywords.OWNER));
		}
	}

	/** A host checkpoint retains local choices and public claims, independently of live routes. */
	@Test
	public void reopenDiscoveryOffline() throws Exception {
		AccountKey nodeKey=hubKey.getAccountKey();
		AccountKey principal=peerKey.getAccountKey();
		AString selected=Strings.create("did:web:directory.example");
		var publication=P2PLattice.createIdentity(Strings.create("Agent"),Vectors.empty(),
			Maps.of(Keywords.DESCRIPTION,Strings.create("offer".repeat(200))),1);
		hubStore=new MemoryStore();
		hub=P2PNode.create(hubStore,NodeConfig.localNetwork(),hubKey,P2PLattice.ROOT).serveAllInbound();
		hub.launch();
		hub.getApplication().p2p(principal,(owner,value) -> peerKey.signData(value)).setIdentity(publication);
		hub.getNodeServer().getHost().sync();
		File file;
		try (var store=EtchStore.createTemp("discovery")) {
			file=store.getFile();
			var client=P2PNode.create(store,NodeConfig.port(-1),leafKey,P2PLattice.ROOT);
			try (var host=client.getNodeServer().getHost(); client) {
				var selection=new Selection(client,leafKey);
				selection.select(selected);
				selection.sync();
				client.launch();
				client.connect(nodeKey,hub.getHostAddress()).get(5,TimeUnit.SECONDS);
				client.propagationGroup().whenAnnounced(value ->
					RT.getIn(value,P2PLattice.KEY_ID,principal)!=null &&
					RT.getIn(value,P2PLattice.KEY_P2P,Keywords.NODES,nodeKey)!=null)
					.get(5,TimeUnit.SECONDS);
				host.checkpoint();
				assertNull(client.getApplication().project(client.getApplication().value()).get(LocalLattice.KEY_LOCAL));
			}
		}

		// Reopen the actual file. Do not launch the node or dial the previously connected hub.
		try (var store=EtchStore.create(file)) {
			var offline=P2PNode.create(store,NodeConfig.port(-1),leafKey,P2PLattice.ROOT);
			try (var host=offline.getNodeServer().getHost(); offline) {
				var root=host.cursor().snapshot();
				var nodes=new P2PRegion(root.path(P2PLattice.KEY_P2P)).nodes();
				var identities=new P2PIdentities(root.path(P2PLattice.KEY_ID));
				assertEquals(nodeKey,nodes.get(nodeKey).peerKey());
				assertEquals(publication,identities.publication(principal).signed().getValue());
				assertNull(identities.publication(nodeKey));
				assertEquals(selected,new Selection(offline,leafKey).publisher());
				assertEquals(Set.of(),offline.propagationGroup().getConnectionManager().getAuthenticatedRouteKeys());
			}
		}
	}

	/** A leaf can pull a publisher's signed slot without hosting the application itself. */
	@Test
	public void pullOneSignedSlotFromARelay() throws Exception {
		var app=Keyword.intern("example");
		// A fixed authority snapshot for this test. No web lookup or trust in the relay.
		var publisher=Strings.create("did:web:publisher.example");
		var publisherKey=peerKey.getAccountKey();
		var authority=DIDKeyAuthorizer.CONVEX.or((did,key) -> publisher.equals(did) && publisherKey.equals(key));
		var order=new TimestampOrder<>(P2PDiscoveryTest::directoryTimestamp);
		var publications=new OwnedIndex<AString,AHashMap<Keyword,ACell>>(new Root<>(),order,authority::verifiesOwner);
		var root=P2PLattice.ROOT.addLattice(Keywords.APP,KeyedLattice.create(app,publications.getLattice()));
		hubStore=new MemoryStore();
		leafStore=new MemoryStore();
		hub=P2PNode.create(hubStore,NodeConfig.localNetwork(),hubKey,root).serveAllInbound();
		leaf=P2PNode.create(leafStore,NodeConfig.port(-1),leafKey,P2PLattice.ROOT);

		var selection=new Selection(leaf,leafKey);
		selection.select(publisher);
		selection.sync();
		leaf.getNodeServer().getHost().sync();
		var wanted=new Selection(leaf,leafKey).publisher();
		assertEquals(publisher,wanted);
		assertNull(leaf.getApplication().project(leaf.getApplication().value()).get(LocalLattice.KEY_LOCAL));

		// Two publishers mention the same node. The hub has neither signing key.
		var other=AKeyPair.generate();
		var otherDid=DID.forKey(other.getAccountKey());
		var target=AKeyPair.generate().getAccountKey();
		var clock=new AtomicLong(1);
		var stamp=ATimestampedComponent.stamping(order,() -> CVMLong.create(clock.get()),ATimestampedComponent::stamp);
		var draft=publications.timestampedDraft(publisher,peerKey::signData,stamp,
			cursor -> new ProjectedComponent<>(cursor,
				record -> record==null?null:RT.<AccountKey,AString>ensureIndex(record.get(Keywords.NODES)),
				(record,nodes) -> record==null?Maps.of(Keywords.NODES,nodes):record.assoc(Keywords.NODES,nodes),
				IndexComponent<AccountKey,AString>::new));
		var listings=draft.component().component();
		var label=Strings.create("example");
		listings.put(target,label);
		assertNull(publications.get(publisher));
		draft.sync();
		var signed=publications.get(publisher);
		assertEquals(CVMLong.ONE,signed.getValue().get(Keywords.TIMESTAMP));
		hub.getApplication().mergeAt(signed,Keywords.APP,app,publisher);
		var second=other.signData(signed.getValue());
		hub.getApplication().mergeAt(second,Keywords.APP,app,otherDid);
		assertEquals(second,RT.getIn(hub.getApplication().value(),Keywords.APP,app,otherDid));
		hub.launch();
		hub.propagationGroup().whenAnnounced(v -> signed.equals(RT.getIn(v,Keywords.APP,app,publisher)))
			.get(5,TimeUnit.SECONDS);
		leaf.launch();
		var remote=leaf.connect(hubKey.getAccountKey(),hub.getHostAddress()).get(5,TimeUnit.SECONDS);
		var group=leaf.propagationGroup();
		var fetched=group.pullPath(remote,Keywords.APP,app,wanted).get(5,TimeUnit.SECONDS);
		assertEquals(signed,fetched);

		// Validate against the requested publisher and keep the result off the served root.
		var local=new OwnedIndex<AString,AHashMap<Keyword,ACell>>(new Root<>(),order,authority::verifiesOwner);
		local.mergeAt(fetched,otherDid);
		assertNull(local.get(otherDid));
		local.mergeAt(fetched,wanted);
		assertEquals(signed,local.get(publisher));
		assertEquals(label,RT.getIn(local.get(publisher).getValue(),Keywords.NODES,target));
		assertEquals(1,local.value().count());
		assertNull(leaf.getApplication().value().get(Keywords.APP));
		assertNull(leaf.p2p(target).node().getNodeInfo());

		// A newer complete empty selection survives replay while the leaf retains it.
		listings.remove(target);
		clock.set(2);
		draft.sync();
		var empty=publications.get(publisher);
		assertEquals(Index.none(),empty.getValue().get(Keywords.NODES));
		assertEquals(CVMLong.create(2),empty.getValue().get(Keywords.TIMESTAMP));
		hub.getApplication().mergeAt(empty,Keywords.APP,app,publisher);
		hub.getNodeServer().getHost().sync();
		hub.propagationGroup().whenAnnounced(v -> empty.equals(RT.getIn(v,Keywords.APP,app,publisher)))
			.get(5,TimeUnit.SECONDS);
		local.mergeAt(group.pullPath(remote,Keywords.APP,app,wanted).get(5,TimeUnit.SECONDS),wanted);
		local.mergeAt(fetched,publisher);
		assertEquals(empty,local.get(publisher));
		// A later signature cannot make an invalid directory displace the withdrawal.
		var malformed=Maps.of(Keywords.TIMESTAMP,3L,Keywords.NODES,Index.of(target,CVMLong.ONE));
		local.mergeAt(peerKey.signData(malformed),publisher);
		assertEquals(empty,local.get(publisher));
	}

	@Test
	public void testFullCandidatePoolBlocksNoConnection() throws Exception {
		hubStore=new MemoryStore();
		peerStore=new MemoryStore();
		// No ambient slots: the hub keeps candidates but dials none of them
		LatticePropagatorConfig bounded=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_DESIRED_PEERS,CVMLong.create(CANDIDATES),
			LatticePropagatorConfig.AMBIENT_PEERS,CVMLong.create(0)));
		hub=P2PNode.create(hubStore,NodeConfig.localNetwork(),bounded,hubKey).serveAllInbound();
		peer=P2PNode.create(peerStore,NodeConfig.localNetwork(),
			LatticePropagatorConfig.create(),peerKey).serveAllInbound();
		hub.launch();
		peer.launch();

		// More valid dialable records than the hub has candidate slots, offered over
		// an unverified public connection. Discovery runs before the reply.
		AHashMap<ACell,SignedData<ACell>> records=Maps.empty();
		for (int i=0; i<2*CANDIDATES; i++) {
			records=records.merge(P2PLattice.createSignedEntry(AKeyPair.generate(),
				P2PLattice.createNodeInfo(Vectors.of(Strings.create("tcp://localhost:1")),
					Strings.create("test"),Strings.create("test"),null,1L)));
		}
		Message update=Message.create(MessageType.LATTICE_VALUE,Vectors.create(
			MessageTag.LATTICE_VALUE,null,NodeDirectory.REGISTRY_PATH,records));
		try (Convex sender=Convex.connect(hub.getHostAddress(),null,AKeyPair.generate())) {
			assertFalse(sender.request(update).get(5,TimeUnit.SECONDS).isError());
		}
		assertEquals(CANDIDATES,hub.propagationGroup().getConnectionManager().getDesiredPeers().size());
		// The directory is not a connection list: the hub keeps every record, besides its own
		assertEquals(2*CANDIDATES+1,registry(hub).count());

		// The operator's own connection is not a candidate and still succeeds
		Convex toPeer=hub.connect(peerKey.getAccountKey(),peer.getHostAddress())
			.get(5,TimeUnit.SECONDS);
		assertEquals(peerKey.getAccountKey(),toPeer.getVerifiedPeer());

		// An outbound-only node joining later still gets its return route
		leafStore=new MemoryStore();
		leaf=P2PNode.create(leafStore,NodeConfig.port(-1),LatticePropagatorConfig.create(),leafKey);
		leaf.launch();
		leaf.connect(hubKey.getAccountKey(),hub.getHostAddress()).get(5,TimeUnit.SECONDS);
		AConnection route=hub.whenInboundConnectionUpgraded(leafKey.getAccountKey())
			.get(5,TimeUnit.SECONDS);
		assertEquals(leafKey.getAccountKey(),route.getTrustedKey());
	}

	/**
	 * A hub with no room for records it has not pinned still keeps an outbound-only
	 * node's record: the claimant is pinned while its route is authenticated, and
	 * the record it pushed is merged again.
	 */
	@Test
	public void testOutboundOnlyNodeKeepsItsRecordAtAFullHub() throws Exception {
		hubStore=new MemoryStore();
		hub=P2PNode.create(hubStore,NodeConfig.localNetwork(),LatticePropagatorConfig.create(),hubKey)
			.serveAllInbound();
		hub.getApplication().registry().setMaxRecords(0);
		hub.launch();

		leafStore=new MemoryStore();
		leaf=P2PNode.create(leafStore,NodeConfig.port(-1),LatticePropagatorConfig.create(),leafKey);
		leaf.launch();
		leaf.connect(hubKey.getAccountKey(),hub.getHostAddress()).get(5,TimeUnit.SECONDS);
		assertNotNull(registry(hub).get(leafKey.getAccountKey()),"kept before the leaf's own publication can arrive");
		hub.whenInboundConnectionUpgraded(leafKey.getAccountKey()).get(5,TimeUnit.SECONDS);
		assertNotNull(registry(hub).get(leafKey.getAccountKey()));
	}

	@SuppressWarnings("unchecked")
	private static AHashMap<ACell,SignedData<ACell>> registry(P2PNode node) {
		ACell nodes=node.getCursor().get(P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);
		return (AHashMap<ACell,SignedData<ACell>>)nodes;
	}
}
