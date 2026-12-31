package convex.p2p;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.function.BiFunction;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.MapEntry;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.generic.KeyedLattice;
import convex.lattice.generic.OwnerMapLattice;
import convex.lattice.generic.ReservedLattice;
import convex.lattice.generic.SignedLattice;
import convex.social.PublicRooms;
import convex.social.Social;

/**
 * The root lattice for a Convex P2P node — the top-level regions the P2P system needs
 * to know about and merge.
 *
 * <p>This root declares <em>only</em> P2P concerns — who is on the network, what they
 * run, and how to reach them. It deliberately excludes the application regions of
 * {@code convex.lattice.Lattice#ROOT} ({@code :data}, {@code :fs}, {@code :kv},
 * {@code :queue}).
 *
 * <h2>Part of a rollup</h2>
 *
 * <p>convex-p2p is a rollup package: one dependency giving a complete node. This class
 * holds both halves of its region story — {@link #ROOT}, the infrastructure regions the
 * module defines itself, and {@link #NODE_ROOT}, those plus the application regions
 * bundled with a node. There is one node server ({@link P2PNode}) serving whichever set
 * is chosen, not a separate node per application.
 *
 * <p>Region sets need not match across a network: an unrecognised top-level region is
 * ignored on merge rather than rejected, so a node serving only {@code ROOT} and one
 * serving {@code NODE_ROOT} interoperate on everything they have in common. That is what
 * makes switching a region off a safe local decision.
 *
 * <p>Application-specific state belongs under {@code :app} (CAD045). Only allocated
 * ecosystem regions such as {@code :social} belong directly under the root (CAD053).
 *
 * <pre>{@code
 * KeyedLattice apps = P2PLattice.APPS.addLattice(MyApp.KEY, MyApp.LATTICE);
 * KeyedLattice root = P2PLattice.NODE_ROOT.addLattice(Keywords.APP, apps);
 * }</pre>
 *
 * <h2>Structure</h2>
 * <pre>
 *   P2PLattice.ROOT (KeyedLattice)                 infrastructure floor
 *   ├── :p2p → KeyedLattice                        shared node registry
 *   │     └── :nodes → OwnerLattice(LWWLattice)      node key → Signed(NodeInfo)
 *   ├── :id  → OwnerLattice(TimestampOrder)        principal key → Signed(IdentityInfo)
 *   └── :kad → ReservedLattice                     reserved, nothing merges yet
 *
 *   P2PLattice.NODE_ROOT                           what a node serves by default
 *   ├── ROOT + :social → Social.SOCIAL_LATTICE
 *   └── :app → :social-rooms → PublicRooms.LATTICE
 * </pre>
 *
 * <h2>Independent top-level regions</h2>
 *
 * <p>The three regions are siblings, not nested, because a lattice node ignores any
 * top-level region it does not recognise: {@code AKeyedLattice} merge iterates its
 * <em>registered</em> keys, so an incoming key with no registered lattice is never
 * visited and is simply dropped. A node running {@code Lattice.ROOT} therefore merges
 * {@code :p2p} normally and discards {@code :id} and {@code :kad} without error, and a
 * P2P node discards {@code :data}/{@code :fs}/{@code :kv}/{@code :queue} the same way.
 * Regions can be added, adopted and retired independently.
 *
 * <p>{@code :p2p} keeps the shape core gave it — a {@link KeyedLattice} containing
 * {@code :nodes} — so the registry is addressed as {@code [:p2p :nodes]} on every root.
 * That matters because lattice paths are wire-visible: a {@code LATTICE_VALUE} message
 * carries an optimistic {@code [:LV [*path*] value]} or confirmed
 * {@code [:LV id [*path*] value]} push, and the receiver merges at that literal path.
 * {@link NodeDirectory} owns publication and discovery at exactly this path; the generic
 * propagation layer transports it without interpreting the path.
 *
 * <h2>Relationship to {@code convex.lattice.p2p.P2PLattice}</h2>
 *
 * <p>Core declares the {@code :p2p} region's merge rule and wires it into
 * {@code Lattice.ROOT}. This class reuses that same
 * {@link convex.lattice.p2p.P2PLattice#LATTICE} instance rather than redeclaring it, and
 * adds the P2P-only {@code :id} and {@code :kad} regions alongside it. The NodeInfo
 * record format is defined here, with the application that validates it.
 *
 * <h2>NodeInfo</h2>
 *
 * <p>A NodeInfo map is an {@code AHashMap<Keyword, ACell>} containing:
 * <ul>
 *   <li>{@code :timestamp} — {@code CVMLong} millis from the owner's clock, used for
 *       LWW ordering of that owner's records</li>
 *   <li>{@code :transports} — {@code AVector<AString>} of public transport URIs
 *       (e.g. {@code "tcp://peer.example.com:18888"}). Advertised entries must be
 *       publicly reachable; an empty vector identifies an outbound-only node with no
 *       dialable transport.</li>
 *   <li>{@code :pops} — {@code AVector<AccountKey>} of Point of Presence nodes
 *       through which this node expects to be reachable</li>
 *   <li>{@code :relay} — whether this node is willing to relay bounded signed
 *       point-to-point messages</li>
 *   <li>{@code :regions} — {@code ASet<Keyword>} of the top-level regions this node is
 *       interested in (optional, never {@code :local}); see {@code P2P_DESIGN.md} §4.2</li>
 *   <li>{@code :type} — {@code AString} node software type (e.g. {@code "Convex Lattice Node"})</li>
 *   <li>{@code :version} — {@code AString} software version</li>
 * </ul>
 *
 * <h2>Owner binding</h2>
 *
 * <p>Identity and node registries bind direct-key ownership to their lattice
 * instances. Both context-free merge and local signing require the signing key
 * to equal the owner key. Their LWW payload merge selects an existing envelope;
 * relaying those records never needs a private key or a signing context.</p>
 */
public class P2PLattice {

	// ========== Region keys ==========

	/** Top-level {@code :p2p} region: the shared node registry. */
	public static final Keyword KEY_P2P = Keywords.P2P;

	/** The {@code :nodes} sub-region of {@code :p2p}: node records signed by their node key. */
	public static final Keyword KEY_NODES = Keywords.NODES;

	/** Top-level {@code :id} region: principals' signed identity records. */
	public static final Keyword KEY_ID = Keywords.ID;

	/** Top-level {@code :kad} region: reserved for Kademlia routing. */
	public static final Keyword KEY_KAD = Keyword.intern("kad");

	// ========== IdentityInfo field keys ==========

	/** Identity field: {@code CVMLong} millis, drives LWW ordering. */
	public static final Keyword ID_TIMESTAMP = Keywords.TIMESTAMP;

	/** Identity field: display name for this P2P user. */
	public static final Keyword ID_NAME = Keywords.NAME;

	/** Identity field: node keys the principal lists, in published order. */
	public static final Keyword ID_NODES = Keywords.NODES;

	/** Identity field: optional additional metadata map. */
	public static final Keyword ID_METADATA = Keywords.METADATA;

	// ========== Region lattices ==========

	/**
	 * {@code :p2p} — the shared node registry, reusing core's region instance so it
	 * merges identically on this root and on {@code Lattice.ROOT}. Contains
	 * {@code :nodes}, where each node owns a signed, LWW node record keyed by its
	 * node {@link AccountKey}.
	 */
	public static final KeyedLattice P2P_LATTICE = convex.lattice.p2p.P2PLattice.LATTICE;

	/**
	 * {@code :nodes} — the node registry lattice inside {@link #P2P_LATTICE}, exposed
	 * for direct use.
	 */
	public static final OwnerMapLattice<ACell,ACell> NODES_LATTICE =
		convex.lattice.p2p.P2PLattice.NODES_LATTICE;

	/**
	 * {@code :id} — each principal owns a signed, LWW record about itself keyed by
	 * its {@link AccountKey}. A principal may advertise zero or more nodes.
	 * Its identity record is independent of any node advertisement.
	 */
	public static final OwnerMapLattice<ACell,ACell> ID_LATTICE =
		OwnerMapLattice.create(IdentityInfo.ORDER,(owner,key) -> key!=null && key.equals(owner));

	/**
	 * {@code :kad} — reserved for Kademlia routing state. Each node will keep its own
	 * signed routing view under its node key, shareable with others (see
	 * {@code P2P_DESIGN.md} §4.3). Declared so the path is claimed and stable, but
	 * nothing merges here until the view's format and merge are designed.
	 */
	public static final ReservedLattice KAD_LATTICE =
		ReservedLattice.create("Kademlia routing: merge semantics not yet designed");

	// ========== Composition ==========

	/**
	 * The P2P regions alone: node registry, user identity and reserved routing, as
	 * independent top-level siblings.
	 *
	 * <p>This is the infrastructure floor — what a node must serve to be a useful
	 * participant. It is also the root to run when every application region is switched
	 * off; such a node is still a fully capable discovery node.
	 *
	 * <p>For the regions a node serves by default, see {@link #NODE_ROOT}.
	 */
	public static final KeyedLattice ROOT = KeyedLattice.create(
		KEY_P2P, P2P_LATTICE,
		KEY_ID, ID_LATTICE,
		KEY_KAD, KAD_LATTICE
	);

	/**
	 * The applications bundled with a node under {@code :app}: public rooms. An
	 * application serving its own state beside them adds it to this rule.
	 */
	public static final KeyedLattice APPS = KeyedLattice.create(PublicRooms.KEY, PublicRooms.LATTICE);

	/**
	 * The regions a standard node serves: {@link #ROOT} plus the application regions
	 * rolled up into this package.
	 *
	 * <p>There is one node server ({@link P2PNode}), not a P2P one and a social one.
	 * Which regions it serves is a per-node choice, not a per-build one — an operator
	 * who does not want social passes {@link #ROOT} instead, and still runs a complete
	 * discovery node. Regions a node does not serve are ignored on merge rather than
	 * rejected, so nodes with different region sets interoperate.
	 *
	 * <p>This is the single place the bundle is declared: a region that should ship with
	 * every node is added here, alongside its dependency in this module's POM.
	 */
	public static final KeyedLattice NODE_ROOT =
		ROOT.addLattice(Social.KEY_SOCIAL, Social.SOCIAL_LATTICE).addLattice(Keywords.APP, APPS);

	/**
	 * Resolve concurrent edits to one identity or node record using its owner rule.
	 * Keep the destination key and reuse its entry when its envelope wins.
	 */
	static MapEntry<ACell,SignedData<ACell>> reconcileRecord(SignedLattice<ACell> rule,
			MapEntry<ACell,SignedData<ACell>> mine,MapEntry<ACell,SignedData<ACell>> theirs) {
		if (rule==null) return null;
		var signed=rule.merge(mine==null?null:mine.getValue(),theirs==null?null:theirs.getValue());
		if (signed==null) return null;
		return (theirs==null?mine:theirs).withValue(signed);
	}

	// ========== NodeInfo helpers ==========

	/** Maximum Point of Presence declarations accepted in one NodeInfo record. */
	public static final int MAX_POINTS_OF_PRESENCE = 16;

	/**
	 * Maximum memory size of another node's signed record that a node keeps. A
	 * complete record with every Point of Presence is well under it.
	 */
	public static final long MAX_NODE_RECORD_SIZE = 4096;

	/**
	 * Creates a NodeInfo map with an explicit timestamp (#561).
	 *
	 * <p>The timestamp is supplied by the caller — the driving (merging or test) process —
	 * rather than read from the system clock here; a node stamps its published NodeInfo
	 * from its supplied clock.</p>
	 *
	 * @param transports Public transport URIs, or empty for an outbound-only node
	 * @param type Node software type (e.g. "Convex Lattice Node")
	 * @param version Software version string
	 * @param regions Top-level regions the node is interested in (may be null or empty)
	 * @param timestamp Timestamp in millis
	 * @return NodeInfo map
	 */
	public static AHashMap<Keyword, ACell> createNodeInfo(
			AVector<AString> transports, AString type, AString version,
			ASet<Keyword> regions, long timestamp) {
		return createNodeInfo(transports,type,version,regions,null,false,timestamp);
	}

	/**
	 * Creates a NodeInfo map including Point of Presence routing metadata.
	 *
	 * @param transports Public transport URIs, or empty for an outbound-only node
	 * @param type Node software type
	 * @param version Software version string
	 * @param pops Node keys for configured Points of Presence (may be null or empty)
	 * @param relay Whether this node is willing to relay signed point messages
	 * @param timestamp Timestamp in millis
	 * @return NodeInfo map
	 */
	public static AHashMap<Keyword, ACell> createNodeInfo(
			AVector<AString> transports, AString type, AString version,
			AVector<AccountKey> pops, boolean relay, long timestamp) {
		return createNodeInfo(transports,type,version,null,pops,relay,timestamp);
	}

	/**
	 * Creates a complete NodeInfo map including regions of interest and PoP metadata.
	 *
	 * @param transports Public transport URIs, or empty for an outbound-only node
	 * @param type Node software type
	 * @param version Software version string
	 * @param regions Top-level regions the node is interested in (may be null or empty)
	 * @param pops Node keys for configured Points of Presence (may be null or empty)
	 * @param relay Whether this node is willing to relay signed point messages
	 * @param timestamp Timestamp in millis
	 * @return NodeInfo map
	 */
	public static AHashMap<Keyword, ACell> createNodeInfo(
			AVector<AString> transports, AString type, AString version,
			ASet<Keyword> regions, AVector<AccountKey> pops, boolean relay,
			long timestamp) {
		if (pops!=null && pops.count()>MAX_POINTS_OF_PRESENCE) {
			throw new IllegalArgumentException("Too many Points of Presence: "+pops.count());
		}
		if (pops!=null) {
			HashSet<AccountKey> unique=new HashSet<>();
			for (long i=0; i<pops.count(); i++) {
				AccountKey pop=pops.get(i);
				if (pop==null || !unique.add(pop)) {
					throw new IllegalArgumentException("Points of Presence must be unique node keys");
				}
			}
		}
		AHashMap<Keyword, ACell> info = Maps.of(
			Keywords.TIMESTAMP, CVMLong.create(timestamp),
			Keywords.TRANSPORTS, (transports != null) ? transports : Vectors.empty(),
			Keywords.TYPE, type,
			Keywords.VERSION, version,
			Keywords.POPS, (pops != null) ? pops : Vectors.empty(),
			Keywords.RELAY, CVMBool.create(relay)
		);
		if (regions != null && !regions.isEmpty()) {
			info = info.assoc(Keywords.REGIONS, regions);
		}
		return info;
	}

	/**
	 * Signs a NodeInfo map into an OwnerLattice entry for merge at {@code :nodes}.
	 *
	 * @param keyPair The node's key pair
	 * @param nodeInfo NodeInfo map (from {@link #createNodeInfo})
	 * @return Single-entry owner map: {AccountKey → Signed(NodeInfo)}
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	public static AHashMap<ACell, SignedData<ACell>> createSignedEntry(
			AKeyPair keyPair, AHashMap<Keyword, ACell> nodeInfo) {
		SignedData<ACell> signed = keyPair.signData((ACell) nodeInfo);
		return (AHashMap) Maps.of(keyPair.getAccountKey(), signed);
	}

	/**
	 * Gets the NodeInfo map for a specific node from a merged {@code :nodes} value.
	 *
	 * @param nodesValue The OwnerLattice value (map of AccountKey → SignedData)
	 * @param nodeKey The node's public key
	 * @return NodeInfo map, or null if not present
	 */
	@SuppressWarnings("unchecked")
	public static AHashMap<Keyword, ACell> getNodeInfo(
			AHashMap<ACell, SignedData<ACell>> nodesValue, AccountKey nodeKey) {
		if (nodesValue == null) return null;
		SignedData<ACell> signed = nodesValue.get(nodeKey);
		if (signed == null) return null;
		return (AHashMap<Keyword, ACell>) signed.getValue();
	}

	/** Reads one immutable owner map, including keys decoded as ordinary blobs. */
	static <T> Map<AccountKey,T> validated(ACell source,BiFunction<AccountKey,ACell,T> parse) {
		if (!(source instanceof AHashMap<?,?> records)) return Map.of();
		Map<AccountKey,T> result=new HashMap<>();
		for (long i=0; i<records.count(); i++) {
			var entry=records.entryAt(i);
			AccountKey key=RT.ensureAccountKey(entry.getKey());
			if (key==null) continue;
			T record=parse.apply(key,entry.getValue());
			if (record!=null) result.put(key,record);
		}
		return Map.copyOf(result);
	}

	static boolean keywordFields(AHashMap<?,?> record) {
		for (long i=0; i<record.count(); i++) {
			if (!(record.entryAt(i).getKey() instanceof Keyword)) return false;
		}
		return true;
	}

	// ========== Identity helpers ==========

	/**
	 * Creates an IdentityInfo map for a P2P user.
	 *
	 * <p>As with NodeInfo, the timestamp is supplied by the caller — the driving process
	 * or a supplied clock — rather than read from the system clock here, so that
	 * merges are reproducible and testable.
	 *
	 * @param name Display name for this identity (may be null)
	 * @param nodes Node {@link AccountKey}s listed by this principal (may be null)
	 * @param metadata Additional metadata (may be null)
	 * @param timestamp Timestamp in millis, used for LWW ordering
	 * @return IdentityInfo map
	 */
	public static AHashMap<Keyword, ACell> createIdentity(
			AString name, AVector<ACell> nodes,
			AHashMap<Keyword, ACell> metadata, long timestamp) {
		AHashMap<Keyword, ACell> identity = Maps.of(
			ID_TIMESTAMP, CVMLong.create(timestamp),
			ID_NODES, (nodes != null) ? nodes : Vectors.empty()
		);
		if (name != null) identity = identity.assoc(ID_NAME, name);
		if (metadata != null) identity = identity.assoc(ID_METADATA, metadata);
		return identity;
	}

	/**
	 * Signs an IdentityInfo map into an OwnerLattice entry for merge at {@code :id}.
	 *
	 * @param keyPair The P2P user's key pair
	 * @param identity IdentityInfo map (from {@link #createIdentity})
	 * @return Single-entry owner map: {AccountKey → Signed(IdentityInfo)}
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	public static AHashMap<ACell, SignedData<ACell>> createSignedIdentity(
			AKeyPair keyPair, AHashMap<Keyword, ACell> identity) {
		SignedData<ACell> signed = keyPair.signData((ACell) identity);
		return (AHashMap) Maps.of(keyPair.getAccountKey(), signed);
	}

	/**
	 * Gets the IdentityInfo map for a P2P user from a merged {@code :id} value.
	 *
	 * @param identityValue The OwnerLattice value (map of AccountKey → SignedData)
	 * @param userKey The P2P user's public key
	 * @return IdentityInfo map, or null if not present
	 */
	@SuppressWarnings("unchecked")
	public static AHashMap<Keyword, ACell> getIdentity(
			AHashMap<ACell, SignedData<ACell>> identityValue, AccountKey userKey) {
		if (identityValue == null) return null;
		SignedData<ACell> signed = identityValue.get(userKey);
		if (signed == null) return null;
		return (AHashMap<Keyword, ACell>) signed.getValue();
	}

	/**
	 * Gets the node keys advertised by a P2P user's identity record.
	 *
	 * @param identityValue The OwnerLattice value at {@code :id}
	 * @param userKey The P2P user's public key
	 * @return Vector of node keys, or null if the identity is not present
	 */
	@SuppressWarnings("unchecked")
	public static AVector<ACell> getIdentityNodes(
			AHashMap<ACell, SignedData<ACell>> identityValue, AccountKey userKey) {
		AHashMap<Keyword, ACell> identity = getIdentity(identityValue, userKey);
		if (identity == null) return null;
		return (AVector<ACell>) identity.get(ID_NODES);
	}
}
