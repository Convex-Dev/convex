package convex.p2p;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.Utils;

/**
 * The P2P application's validated view of the node registry at {@code [:p2p :nodes]}.
 *
 * <p>This directory publishes this node's
 * own signed record through the node-record component, validates and indexes the
 * records of other nodes, and recognises the one update shape that may claim an
 * identity for inbound route authentication. It reads and writes the lattice only.
 * A {@link P2PNode} turns the indexed records into connection candidates and asks its
 * propagator group to authenticate routes; nothing here opens a socket, marks a
 * connection trusted or merges a foreign value.</p>
 *
 * <p>The in-memory index follows the registry the application holds, which
 * {@link NodeRegistry} keeps bounded: a record it drops leaves the index. A
 * dropped record is not revoked, since the Owner/LWW registry has no deletion
 * contract.</p>
 */
final class NodeDirectory {

	private static final Logger log=LoggerFactory.getLogger(NodeDirectory.class);

	/** The registry path within the application root, as a message path. */
	static final AVector<ACell> REGISTRY_PATH=Vectors.of(P2PLattice.KEY_P2P,P2PLattice.KEY_NODES);

	private final P2PApplication application;
	/** Guarded with indexed by this directory's monitor. */
	private final Map<AccountKey,NodeInfo> records=new HashMap<>();
	/** The registry the index was last brought up to. */
	private AHashMap<ACell,SignedData<ACell>> indexed=Maps.empty();

	private AVector<AccountKey> pointsOfPresence=Vectors.empty();
	private boolean relay;

	NodeDirectory(P2PApplication application) {
		this.application=application;
	}

	/** This node's key, supplied explicitly by the application, or null for a keyless node. */
	private AccountKey ownKey() {
		return application.ownKey();
	}

	/** Sets the bounded PoP declarations used by the next NodeInfo publication. */
	void setPointsOfPresence(AVector<AccountKey> pops) {
		AVector<AccountKey> value=(pops==null) ? Vectors.empty() : pops;
		if (value.count()>P2PLattice.MAX_POINTS_OF_PRESENCE) {
			throw new IllegalArgumentException("Too many Points of Presence: "+value.count());
		}
		AccountKey ownKey=ownKey();
		HashSet<AccountKey> unique=new HashSet<>();
		for (long i=0; i<value.count(); i++) {
			AccountKey pop=value.get(i);
			if (pop==null || pop.equals(ownKey) || !unique.add(pop)) {
				throw new IllegalArgumentException(
					"Points of Presence must be unique remote node keys");
			}
		}
		pointsOfPresence=value;
	}

	/** The Points of Presence this node declares. */
	AVector<AccountKey> pointsOfPresence() {
		return pointsOfPresence;
	}

	/** Sets whether the next NodeInfo advertises bounded point-message relay. */
	void setRelay(boolean relay) {
		this.relay=relay;
	}

	/**
	 * Publishes this node's complete signed NodeInfo advertising {@code url}, or no
	 * transport when {@code url} is null, then syncs the host. The record is written
	 * through the node-record component, so it replaces any retained own record
	 * rather than merging with it: a node always advertises its current record. A
	 * keyless application publishes nothing.
	 *
	 * @param url advertised transport, or null when this node accepts no inbound connections
	 */
	void publishOwnRecord(AString url) {
		AccountKey ownKey=ownKey();
		if (ownKey==null) return;
		if (application.getLattice().path(P2PLattice.KEY_P2P,P2PLattice.KEY_NODES)==null) {
			throw new IllegalStateException("P2P application root does not contain [:p2p :nodes]");
		}

		AVector<AString> transports=(url==null) ? Vectors.empty() : Vectors.of(url);
		AString type=Strings.create("Convex Lattice Node");
		String currentVersion=Utils.getVersion();
		AString version=Strings.create(currentVersion==null ? "unknown" : currentVersion);
		long timestamp=application.clock().get().longValue();
		ASet<Keyword> regions=application.servedRegions();
		AHashMap<Keyword,ACell> info=P2PLattice.createNodeInfo(
			transports,type,version,regions,pointsOfPresence,relay,timestamp);

		application.node(ownKey).setNodeInfo(info);
		application.syncHost();
		log.debug("Published NodeInfo: transports={}, regions={}, pops={}, relay={}, type={}, version={}",
			transports,regions,pointsOfPresence,relay,type,version);
	}

	/** The signed registry entry this node has published, as a one-entry owner map, or null. */
	@SuppressWarnings({"unchecked","rawtypes"})
	AHashMap<ACell,SignedData<ACell>> ownEntry() {
		AccountKey ownKey=ownKey();
		if (ownKey==null) return null;
		ACell signed=application.registry().records().get(ownKey);
		if (!(signed instanceof SignedData<?>)) return null;
		return (AHashMap) Maps.of(ownKey,signed);
	}

	/** Root and {@code :p2p} merges may both carry a newer nested registry value. */
	static boolean mayAffectRegistry(ACell[] path) {
		return path!=null && (path.length==0
			|| (path.length>0 && P2PLattice.KEY_P2P.equals(path[0])));
	}

	/**
	 * Returns the owner of one valid complete NodeInfo update delivered at exactly
	 * the registry path, otherwise null. Only this shape may claim the identity used
	 * to start inbound possession proof.
	 */
	AccountKey claimedOwner(ACell[] path,ACell value) {
		return isRegistryPath(path) ? singleValidatedOwner(value) : null;
	}

	/**
	 * Brings the validated index up to the current registry and returns the remote
	 * records that are new or newer than before, for the node to turn into
	 * connection candidates. Only changed records are parsed. Refreshing the same
	 * snapshot costs one comparison. Records no longer held leave the index.
	 */
	synchronized List<NodeInfo> refresh() {
		AHashMap<ACell,SignedData<ACell>> nodes=application.registry().records();
		if (nodes==indexed) return List.of();
		List<NodeInfo> changed=new ArrayList<>();
		applyChanges(nodes,records,changed);
		indexed=nodes;
		return changed;
	}

	/**
	 * A pull or local host merge can change the registry between discovery refreshes.
	 * Apply outstanding changes to the routing copy only. Advancing indexed here
	 * would consume the candidates owed to the next refresh.
	 */
	synchronized Map<AccountKey,NodeInfo> records() {
		var nodes=application.registry().records();
		var snapshot=new HashMap<>(records);
		if (nodes!=indexed) applyChanges(nodes,snapshot,null);
		return snapshot;
	}

	private void applyChanges(AHashMap<ACell,SignedData<ACell>> nodes,
			Map<AccountKey,NodeInfo> target,List<NodeInfo> candidates) {
		AccountKey ownKey=ownKey();
		indexed.visitDifferences(nodes,(before,after) -> {
			AccountKey peerKey=RT.ensureAccountKey((after==null?before:after).getKey());
			if (peerKey==null) return;
			NodeInfo updated=after==null?null:NodeInfo.parse(peerKey,after.getValue());
			if (updated==null) {
				target.remove(peerKey);
				return;
			}
			NodeInfo existing=target.put(peerKey,updated);
			boolean newer=(existing==null || updated.timestamp()>existing.timestamp());
			if (candidates!=null && newer && !peerKey.equals(ownKey)) candidates.add(updated);
		});
	}

	/** Whether a signed record is a valid NodeInfo for its owner. */
	static boolean isValid(AccountKey peerKey,SignedData<?> signed) {
		return NodeInfo.parse(peerKey,signed)!=null;
	}

	private static boolean isRegistryPath(ACell[] path) {
		return path!=null && path.length==2
			&& P2PLattice.KEY_P2P.equals(path[0])
			&& P2PLattice.KEY_NODES.equals(path[1]);
	}

	/** Returns the owner of one valid complete NodeInfo update, otherwise null. */
	private static AccountKey singleValidatedOwner(ACell value) {
		if (!(value instanceof AHashMap<?,?> raw) || raw.count()!=1) return null;
		var entry=raw.entryAt(0);
		AccountKey key=RT.ensureAccountKey(entry.getKey());
		return NodeInfo.parse(key,entry.getValue())==null ? null : key;
	}
}
