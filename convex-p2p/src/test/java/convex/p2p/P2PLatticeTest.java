package convex.p2p;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.lattice.ALattice;
import convex.lattice.Lattice;
import convex.lattice.LatticeContext;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.LazyCursor;
import convex.lattice.cursor.Root;
import convex.lattice.generic.KeyedLattice;
import convex.lattice.generic.MaxLattice;
import convex.lattice.generic.ReservedLattice;
import convex.social.PublicRooms;
import convex.social.Social;

/**
 * Tests for the P2P root lattice structure.
 */
public class P2PLatticeTest {

	private static final AKeyPair KP = AKeyPair.generate();
	private static final AccountKey KEY = KP.getAccountKey();

	/**
	 * {@code ACursor.get(ACell...)} is declared to return the cursor's own value type,
	 * so a value read from a descended path needs re-typing at the call site.
	 */
	@SuppressWarnings("unchecked")
	private static AHashMap<ACell, SignedData<ACell>> ownerMap(ACell value) {
		return (AHashMap<ACell, SignedData<ACell>>) value;
	}

	// ===== Structure =====

	@Test
	public void testTopLevelRegions() {
		assertNotNull(P2PLattice.ROOT.path(P2PLattice.KEY_P2P));
		assertNotNull(P2PLattice.ROOT.path(P2PLattice.KEY_ID));
		assertNotNull(P2PLattice.ROOT.path(P2PLattice.KEY_KAD));

		// Application regions of Lattice.ROOT are deliberately absent
		assertNull(P2PLattice.ROOT.path(Keywords.DATA));
		assertNull(P2PLattice.ROOT.path(Keywords.FS));
		assertNull(P2PLattice.ROOT.path(Keywords.KV));
		assertNull(P2PLattice.ROOT.path(Keywords.QUEUE));

		assertNull(P2PLattice.ROOT.path(Keyword.intern("nonexistent")));
	}

	/**
	 * Paths are wire-visible: LATTICE_VALUE merges at the literal path it carries, so
	 * a P2P node and a full node on Lattice.ROOT must address the registry identically.
	 */
	@Test
	public void testNodeRegistryPathMatchesCoreRoot() {
		assertNotNull(P2PLattice.ROOT.path(Keywords.P2P, Keywords.NODES));
		assertNotNull(Lattice.ROOT.path(Keywords.P2P, Keywords.NODES));

		// The same lattice instances, so merge semantics cannot drift
		assertSame(Lattice.ROOT.path(Keywords.P2P), P2PLattice.ROOT.path(Keywords.P2P));
		assertSame(Lattice.ROOT.path(Keywords.P2P, Keywords.NODES),
			P2PLattice.ROOT.path(Keywords.P2P, Keywords.NODES));
	}

	// ===== NodeInfo format =====

	@Test
	public void testNodeInfoCreateAndRead() {
		ASet<Keyword> regions = Sets.of(Keywords.P2P, Social.KEY_SOCIAL);
		AHashMap<Keyword, ACell> info = P2PLattice.createNodeInfo(
			Vectors.of(Strings.create("tcp://peer.example.com:18888")),
			Strings.create("Convex Test Node"), Strings.create("0.8.3"), regions, 1000L);

		assertEquals(CVMLong.create(1000), info.get(Keywords.TIMESTAMP));
		assertEquals(Strings.create("Convex Test Node"), info.get(Keywords.TYPE));
		assertEquals(Strings.create("0.8.3"), info.get(Keywords.VERSION));
		assertEquals(regions, info.get(Keywords.REGIONS));
		assertEquals(Vectors.of(Strings.create("tcp://peer.example.com:18888")),
			info.get(Keywords.TRANSPORTS));
		assertEquals(Vectors.empty(), info.get(Keywords.POPS));
		assertEquals(CVMBool.FALSE, info.get(Keywords.RELAY));

		AHashMap<ACell, SignedData<ACell>> entry = P2PLattice.createSignedEntry(KP, info);
		assertEquals(info, P2PLattice.getNodeInfo(entry, KEY));
		assertNull(P2PLattice.getNodeInfo(entry, AKeyPair.generate().getAccountKey()));
		assertNull(P2PLattice.getNodeInfo(null, KEY));
	}

	/** An empty region set is left out of the record, as when no regions are given. */
	@Test
	public void testNodeInfoWithoutRegions() {
		assertNull(P2PLattice.createNodeInfo(Vectors.empty(), Strings.create("t"),
			Strings.create("v"), null, 1000L).get(Keywords.REGIONS));
		assertNull(P2PLattice.createNodeInfo(Vectors.empty(), Strings.create("t"),
			Strings.create("v"), Sets.empty(), 1000L).get(Keywords.REGIONS));
	}

	@Test
	public void testNodeInfoPointsOfPresence() {
		AccountKey first = AKeyPair.generate().getAccountKey();
		AccountKey second = AKeyPair.generate().getAccountKey();
		AHashMap<Keyword, ACell> info = P2PLattice.createNodeInfo(Vectors.empty(),
			Strings.create("t"), Strings.create("v"), Vectors.of(first, second), true, 1000L);

		assertEquals(Vectors.of(first, second), info.get(Keywords.POPS));
		assertEquals(CVMBool.TRUE, info.get(Keywords.RELAY));

		assertThrows(IllegalArgumentException.class, () -> P2PLattice.createNodeInfo(Vectors.empty(),
			Strings.create("t"), Strings.create("v"), Vectors.of(first, first), true, 1000L));
	}

	// ===== :id region =====


	/** Merges Alice's signed identity into the root's identity region by the identity lattice */
	private static void mergeIdentity(Root<Index<Keyword,ACell>> root,AHashMap<Keyword,ACell> identity) {
		LazyCursor.<AHashMap<ACell,SignedData<ACell>>>create(root,P2PLattice.KEY_ID)
			.updateAndGet(own -> P2PLattice.ID_LATTICE.merge(own,P2PLattice.createSignedIdentity(KP,identity)));
	}
	@Test
	public void testIdentityMergeAndRead() {
		AHashMap<Keyword, ACell> identity = P2PLattice.createIdentity(
			Strings.create("alice"), Vectors.of(KEY), null, 1000L);

		Root<Index<Keyword, ACell>> cursor = Cursors.root(P2PLattice.ROOT.zero());
		mergeIdentity(cursor, identity);

		AHashMap<ACell, SignedData<ACell>> merged = ownerMap(cursor.get(P2PLattice.KEY_ID));

		AHashMap<Keyword, ACell> read = P2PLattice.getIdentity(merged, KEY);
		assertNotNull(read);
		assertEquals(Strings.create("alice"), read.get(P2PLattice.ID_NAME));

		AVector<ACell> nodes = P2PLattice.getIdentityNodes(merged, KEY);
		assertEquals(1, nodes.count());
		assertEquals(KEY, nodes.get(0));
	}

	@Test
	public void testIdentityLWWByTimestamp() {
		Root<Index<Keyword, ACell>> cursor = Cursors.root(P2PLattice.ROOT.zero());

		mergeIdentity(cursor,
			P2PLattice.createIdentity(Strings.create("old"), null, null, 1000L));

		// Newer timestamp wins
		mergeIdentity(cursor,
			P2PLattice.createIdentity(Strings.create("new"), null, null, 2000L));

		// Older timestamp is ignored
		mergeIdentity(cursor,
			P2PLattice.createIdentity(Strings.create("stale"), null, null, 500L));

		AHashMap<ACell, SignedData<ACell>> merged = ownerMap(cursor.get(P2PLattice.KEY_ID));
		assertEquals(Strings.create("new"),
			P2PLattice.getIdentity(merged, KEY).get(P2PLattice.ID_NAME));
	}

	/** A relay cannot carry the old node association into the principal's new publication. */
	@Test
	public void testIdentityMergePreservesWholeSignedPublication() {
		var relay=new P2PIdentities(new Root<>());
		var node=AKeyPair.generate().getAccountKey();
		var old=P2PLattice.createSignedIdentity(KP,
			P2PLattice.createIdentity(Strings.create("old"),Vectors.of(node),null,1L));
		var current=P2PLattice.createSignedIdentity(KP,
			P2PLattice.createIdentity(Strings.create("new"),Vectors.empty(),null,2L));

		relay.merge(old);
		assertEquals(old.get(KEY),relay.get(KEY));
		relay.mergeAt(current.get(KEY),KEY);
		assertEquals(current.get(KEY),relay.get(KEY));
		relay.merge(old);
		assertEquals(current.get(KEY),relay.get(KEY));
		assertEquals(Vectors.empty(),P2PLattice.getIdentityNodes(relay.value(),KEY));
	}

	@Test
	public void testTimestampOnlyTombstoneSuppressesReplayWhileRetained() {
		var relay=new P2PIdentities(new Root<>());
		var old=P2PLattice.createSignedIdentity(KP,
			P2PLattice.createIdentity(Strings.create("old"),null,null,1L));
		relay.merge(old);
		var withdrawn=KP.signData(Maps.of(Keywords.TIMESTAMP,2L));
		relay.mergeAt(withdrawn,KEY);
		assertEquals(withdrawn,relay.get(KEY));
		relay.merge(old);
		relay.mergeAt(old.get(KEY),KEY);
		assertEquals(withdrawn,relay.get(KEY));
		assertEquals(0,relay.publications().size());
		assertNull(relay.publication(KEY));
		assertNull(P2PLattice.getIdentity(relay.value(),KEY).get(P2PLattice.ID_NAME));

		// A replica with no retained version cannot distinguish an old record from a first publication.
		var fresh=new P2PIdentities(new Root<>());
		fresh.merge(old);
		assertEquals(old.get(KEY),fresh.get(KEY));

		var next=P2PLattice.createSignedIdentity(KP,
			P2PLattice.createIdentity(Strings.create("new"),null,null,3L));
		relay.merge(next);
		assertEquals(next.get(KEY),relay.get(KEY));
		assertEquals(next.get(KEY),relay.publication(KEY).signed());
	}

	// ===== Reserved :kad region =====

	/**
	 * Our wiring only: {@code :kad} is declared in the root and backed by a
	 * {@link ReservedLattice}. Its behaviour — discarding values, not being navigable,
	 * and not aborting sibling merges — is core's
	 * ({@code convex.lattice.generic.ReservedLatticeTest}).
	 */
	@Test
	public void testKadIsAReservedRegion() {
		ALattice<ACell> kad = P2PLattice.ROOT.path(P2PLattice.KEY_KAD);
		assertNotNull(kad, "Reserved region must still be declared in the root");
		assertInstanceOf(ReservedLattice.class, kad);
	}

	// ===== Cross-root interoperability =====

	/**
	 * Our specific claim: this module's extra regions interoperate with a node running
	 * {@code Lattice.ROOT} — it keeps {@code :p2p} and ignores {@code :id} and
	 * {@code :kad}. The underlying mechanism (unregistered keys are dropped on merge) is
	 * a KeyedLattice property, covered by
	 * {@code GenericLatticeTest.testKeyedLatticeMergeIgnoresUnregisteredKeys}.
	 */
	@Test
	public void testCoreRootIgnoresUnknownTopLevelRegions() {
		AHashMap<Keyword, ACell> nodeInfo = P2PLattice.createNodeInfo(
			Vectors.of(Strings.create("tcp://example.com:18888")),
			Strings.create("Convex Lattice Node"), Strings.create("test"), null, 1000L);

		@SuppressWarnings("unchecked")
		Index<Keyword, ACell> incoming = (Index<Keyword, ACell>) Index.EMPTY
			.assoc(P2PLattice.KEY_P2P, Index.EMPTY.assoc(P2PLattice.KEY_NODES,
				P2PLattice.createSignedEntry(KP, nodeInfo)))
			.assoc(P2PLattice.KEY_ID, P2PLattice.createSignedIdentity(KP,
				P2PLattice.createIdentity(Strings.create("carol"), null, null, 1000L)))
			.assoc(P2PLattice.KEY_KAD, Vectors.of(1, 2, 3));

		Index<Keyword, ACell> merged = Lattice.ROOT.merge(
			LatticeContext.EMPTY, Lattice.ROOT.zero(), incoming);

		assertNotNull(merged.get(P2PLattice.KEY_P2P), ":p2p is understood by both roots");
		assertNull(merged.get(P2PLattice.KEY_ID), ":id is ignored, not fatal");
		assertNull(merged.get(P2PLattice.KEY_KAD), ":kad is ignored, not fatal");
	}

	// ===== Region sets =====

	/** The default node region set is the infrastructure floor plus the bundled apps. */
	@Test
	public void testNodeRootAddsApplicationRegions() {
		assertNotNull(P2PLattice.NODE_ROOT.path(Social.KEY_SOCIAL));
		assertSame(PublicRooms.LATTICE, P2PLattice.NODE_ROOT.path(Keywords.APP, PublicRooms.KEY));

		// ...without disturbing the P2P regions
		assertSame(P2PLattice.ROOT.path(Keywords.P2P, Keywords.NODES),
			P2PLattice.NODE_ROOT.path(Keywords.P2P, Keywords.NODES));
		assertSame(P2PLattice.ROOT.path(P2PLattice.KEY_ID),
			P2PLattice.NODE_ROOT.path(P2PLattice.KEY_ID));
	}

	/** Switching applications off leaves the infrastructure regions intact. */
	@Test
	public void testRootIsInfrastructureOnly() {
		assertNull(P2PLattice.ROOT.path(Social.KEY_SOCIAL));

		assertNotNull(P2PLattice.ROOT.path(Keywords.P2P, Keywords.NODES));
		assertNotNull(P2PLattice.ROOT.path(P2PLattice.KEY_ID));
		assertNotNull(P2PLattice.ROOT.path(P2PLattice.KEY_KAD));
	}

	/**
	 * The property that makes switching a region off a safe local decision: a node
	 * serving only ROOT drops :social from an incoming value and merges the rest, rather
	 * than rejecting the whole update.
	 */
	@Test
	public void testSocialOffNodeStillMergesP2PRegions() {
		AHashMap<Keyword, ACell> nodeInfo = P2PLattice.createNodeInfo(
			Vectors.of(Strings.create("tcp://example.com:18888")),
			Strings.create("Convex Lattice Node"), Strings.create("test"), null, 1000L);

		@SuppressWarnings("unchecked")
		Index<Keyword, ACell> incoming = (Index<Keyword, ACell>) Index.EMPTY
			.assoc(P2PLattice.KEY_P2P, Index.EMPTY.assoc(P2PLattice.KEY_NODES,
				P2PLattice.createSignedEntry(KP, nodeInfo)))
			.assoc(Social.KEY_SOCIAL, Maps.empty());

		Index<Keyword, ACell> merged = P2PLattice.ROOT.merge(
			LatticeContext.EMPTY, P2PLattice.ROOT.zero(), incoming);

		assertNotNull(merged.get(P2PLattice.KEY_P2P), "Discovery data still merges");
		assertNull(merged.get(Social.KEY_SOCIAL), ":social ignored, not fatal");
	}

	/** Application state under :app coexists with the P2P infrastructure. */
	@Test
	public void testApplicationRegionCanBeComposedOnto() {
		Keyword appKey = Keyword.intern("someapp");
		KeyedLattice apps = KeyedLattice.create(appKey, MaxLattice.create());
		KeyedLattice composed = P2PLattice.ROOT.addLattice(Keywords.APP, apps);

		// P2P regions still resolve at their original paths
		assertSame(P2PLattice.ROOT.path(Keywords.P2P, Keywords.NODES),
			composed.path(Keywords.P2P, Keywords.NODES));
		assertNotNull(composed.path(P2PLattice.KEY_ID));
		assertNotNull(composed.path(Keywords.APP, appKey));

		@SuppressWarnings("unchecked")
		Index<Keyword, ACell> incoming = (Index<Keyword, ACell>) Index.EMPTY
			.assoc(P2PLattice.KEY_ID, P2PLattice.createSignedIdentity(KP,
				P2PLattice.createIdentity(Strings.create("erin"), null, null, 1000L)))
			.assoc(Keywords.APP, Index.of(appKey, CVMLong.create(42)));

		Index<Keyword, ACell> merged = composed.merge(
			LatticeContext.EMPTY, composed.zero(), incoming);

		assertEquals(Index.of(appKey, CVMLong.create(42)), merged.get(Keywords.APP), "App region merges");
		assertNull(P2PLattice.ROOT.merge(P2PLattice.ROOT.zero(), incoming).get(Keywords.APP));
		assertEquals(Strings.create("erin"),
			P2PLattice.getIdentity(ownerMap(merged.get(P2PLattice.KEY_ID)), KEY)
				.get(P2PLattice.ID_NAME),
			"P2P regions unaffected");
	}

	/** The converse: a P2P node serves its own regions and ignores application ones. */
	@Test
	public void testP2PRootIgnoresApplicationRegions() {
		@SuppressWarnings("unchecked")
		Index<Keyword, ACell> incoming = (Index<Keyword, ACell>) Index.EMPTY
			.assoc(Keywords.DATA, Index.EMPTY)
			.assoc(P2PLattice.KEY_ID, P2PLattice.createSignedIdentity(KP,
				P2PLattice.createIdentity(Strings.create("dave"), null, null, 1000L)));

		Index<Keyword, ACell> merged = P2PLattice.ROOT.merge(
			LatticeContext.EMPTY, P2PLattice.ROOT.zero(), incoming);

		assertNotNull(merged.get(P2PLattice.KEY_ID));
		assertNull(merged.get(Keywords.DATA), ":data is ignored by a P2P node");
	}
}
