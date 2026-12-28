package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBigInteger;
import convex.core.data.prim.CVMBool;
import convex.lattice.Regions;
import convex.lattice.cursor.Root;

class DiscoveryViewsTest {
	private static final AKeyPair PERSON=AKeyPair.createSeeded(7510);
	private static final AccountKey OWNER=PERSON.getAccountKey();
	private static final AKeyPair HOST=AKeyPair.createSeeded(7511);
	private static final AccountKey NODE=HOST.getAccountKey();
	private static final AccountKey HUB=AKeyPair.createSeeded(7512).getAccountKey();
	private static final AHashMap<Keyword,ACell> ID=P2PLattice.createIdentity(
		Strings.create("Ada"),Vectors.of(NODE.toFlatBlob(),HUB),Maps.of(Keywords.TYPE,"agent"),1);
	private static final AHashMap<Keyword,ACell> AD=P2PLattice.createNodeInfo(
		Vectors.of(Strings.create("tcp://localhost:1234")),Strings.create("node"),Strings.create("1"),
		Sets.of(Keywords.ID),Vectors.of(HUB),true,2);

	@Test
	void consistentRootAndIndependentComponentSnapshots() {
		var root=new Root<Index<Keyword,ACell>>(Index.none());
		var regions=new Regions(root);
		var ids=regions.create(P2PLattice.KEY_ID,P2PIdentities::new);
		var region=regions.create(P2PLattice.KEY_P2P,P2PRegion::new);
		assertTrue(ids.publications().isEmpty());
		assertTrue(region.nodes().isEmpty());
		var author=ids.identity(OWNER,(k,v) -> PERSON.signData(v));
		var host=region.node(NODE,(k,v) -> HOST.signData(v));
		author.setIdentity(ID);
		host.setNodeInfo(AD);
		var snapshot=root.snapshot();
		var savedIds=ids.snapshot();
		var savedNodes=region.snapshot();
		var savedAuthor=author.snapshot();
		var savedHost=host.snapshot();
		author.setIdentity(P2PLattice.createIdentity(null,null,null,3));
		host.setNodeInfo(AD.assoc(Keywords.RELAY,CVMBool.FALSE));

		var publications=new P2PIdentities(snapshot.path(P2PLattice.KEY_ID)).publications();
		var nodes=new P2PRegion(snapshot.path(P2PLattice.KEY_P2P)).nodes();
		assertEquals(Map.of(OWNER,savedIds.publication(OWNER)),publications);
		assertEquals(Map.of(NODE,savedNodes.nodeInfo(NODE)),nodes);
		assertThrows(UnsupportedOperationException.class,publications::clear);
		assertThrows(UnsupportedOperationException.class,nodes::clear);
		assertEquals(ID,savedAuthor.getIdentity());
		assertEquals(AD,savedHost.getNodeInfo());
		var person=publications.get(OWNER);
		assertEquals(ID,person.signed().getValue());
		assertEquals(ID.get(Keywords.NAME),person.name());
		assertEquals(ID.get(Keywords.METADATA),person.metadata());
		assertEquals(1,person.timestamp());
		assertEquals(Vectors.of(NODE,HUB),person.nodes());
		var node=nodes.get(person.nodes().get(0));
		assertEquals(NODE,node.peerKey());
		assertEquals(AD.get(Keywords.TRANSPORTS),node.transports());
		assertEquals(AD.get(Keywords.TYPE),node.type());
		assertEquals(AD.get(Keywords.VERSION),node.version());
		assertEquals(AD.get(Keywords.REGIONS),node.regions());
		assertEquals(Vectors.of(HUB),node.pointsOfPresence());
		assertEquals(2,node.timestamp());
		assertTrue(node.relay());
		assertFalse(region.nodeInfo(NODE).relay());
		assertTrue(ids.publication(OWNER).nodes().isEmpty());
		assertNull(ids.publication(NODE));
		assertNull(region.nodeInfo(OWNER));
	}

	@Test
	void watchRegistryThroughRootReplacement() {
		var root=new Root<Index<Keyword,ACell>>(Index.none());
		var region=new P2PRegion(root.path(P2PLattice.KEY_P2P));
		var before=new ArrayList<P2PRegion>();
		var after=new ArrayList<P2PRegion>();
		try (var watch=region.getWatcher().watch((old,next) -> {
			before.add(old);
			after.add(next);
		})) {
			root.set(Index.of(P2PLattice.KEY_ID,P2PLattice.createSignedIdentity(PERSON,ID)));
			assertTrue(after.isEmpty());
			// An ancestor can install arbitrary storage. Only the matching signer is visible.
			var records=Maps.of(NODE,HOST.signData(AD),HUB,PERSON.signData(AD));
			root.set(Index.of(P2PLattice.KEY_P2P,Index.of(Keywords.NODES,records)));
			root.set(Index.none());
		}
		assertEquals(2,after.size());
		assertTrue(before.get(0).nodes().isEmpty());
		var held=after.get(0);
		assertEquals(Map.of(NODE,held.nodeInfo(NODE)),held.nodes());
		assertNull(held.nodeInfo(HUB));
		assertEquals(held.nodes(),before.get(1).nodes());
		assertTrue(after.get(1).nodes().isEmpty());
	}

	@Test
	void watchIdentityThroughWithdrawalAndStaleDelivery() {
		var ids=new P2PIdentities(new Root<>());
		var snapshots=new ArrayList<P2PIdentities>();
		var signed=P2PLattice.createSignedIdentity(PERSON,ID);
		try (var watch=ids.getWatcher().watchWeak((old,next) -> snapshots.add(next))) {
			ids.merge(signed);
			ids.mergeAt(PERSON.signData(Maps.of(Keywords.TIMESTAMP,2)),OWNER);
			ids.merge(signed);
		}
		assertEquals(2,snapshots.size());
		assertEquals(Strings.create("Ada"),snapshots.get(0).publication(OWNER).name());
		assertTrue(snapshots.get(1).publications().isEmpty());
		assertNull(snapshots.get(1).publication(OWNER));
	}

	@Test
	void rawStorageIsNotEvidenceOfValidation() {
		var forged=SignedData.create(OWNER,HOST.signData(ID).getSignature(),Ref.get(ID));
		var records=Maps.of(OWNER,forged,NODE,PERSON.signData(ID),HUB,ID,Blob.EMPTY,HOST.signData(ID));
		var root=Root.create(Index.of(P2PLattice.KEY_ID,records,
			P2PLattice.KEY_P2P,Index.of(Keywords.NODES,records)));
		var ids=new P2PIdentities(root.path(P2PLattice.KEY_ID));
		assertTrue(ids.publications().isEmpty());
		assertNull(ids.publication(OWNER));
		assertNull(ids.publication(NODE));
		assertNull(ids.publication(HUB));

		var badAd=AD.assoc(Keywords.POPS,Vectors.of(NODE));
		root.path(P2PLattice.KEY_P2P,Keywords.NODES).set(Maps.of(
			OWNER,HOST.signData(AD),NODE,HOST.signData(badAd),HUB,AD));
		var region=new P2PRegion(root.path(P2PLattice.KEY_P2P));
		assertTrue(region.nodes().isEmpty());
		assertNull(region.nodeInfo(OWNER));
		assertNull(region.nodeInfo(NODE));
		assertNull(region.nodeInfo(HUB));
	}

	@Test
	void rejectInvalidPublicationsBeforeOrdering() {
		var ids=new P2PIdentities(new Root<>());
		var valid=P2PLattice.createSignedIdentity(PERSON,ID);
		ids.merge(valid);
		var newer=P2PLattice.createIdentity(null,null,null,10);
		var signature=PERSON.signData(newer).getSignature();
		ids.mergeAt(SignedData.create(signature,Ref.get(newer)),OWNER);
		assertEquals(valid.get(OWNER),ids.get(OWNER));
		for (ACell bad:List.of(AD,Strings.create("wrong payload"),newer.dissoc(Keywords.TIMESTAMP),
				newer.assoc(Keywords.TIMESTAMP,CVMBigInteger.MIN_POSITIVE),
				newer.assoc(Keywords.NAME,NODE),newer.assoc(Keywords.METADATA,Vectors.empty()),
				newer.assoc(Keywords.NODES,NODE),newer.assoc(Keywords.NODES,Vectors.of(Blob.EMPTY)),
				Maps.of(Keywords.TIMESTAMP,11,Keywords.NODES,Vectors.empty(),"bad",NODE))) {
			var signed=PERSON.signData(bad);
			ids.mergeAt(signed,OWNER);
			assertEquals(valid.get(OWNER),ids.get(OWNER));
			var raw=Root.create(Maps.of(OWNER,signed));
			var untrusted=new P2PIdentities(raw.path());
			assertTrue(untrusted.publications().isEmpty());
			assertNull(untrusted.publication(OWNER));
			var fresh=new P2PIdentities(new Root<>());
			fresh.merge(Maps.of(OWNER,signed));
			assertNull(fresh.get(OWNER));
		}
	}
}
