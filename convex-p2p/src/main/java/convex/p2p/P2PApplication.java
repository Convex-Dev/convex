package convex.p2p;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.ALattice;
import convex.lattice.ALatticeApplication;
import convex.lattice.AccessList;
import convex.lattice.Regions;
import convex.lattice.LatticeHost;
import convex.lattice.LocalLattice;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Root;
import convex.lattice.generic.KeyedLattice;
import convex.social.PublicRooms;
import convex.social.Social;
import convex.lattice.LatticeComponent;

/**
 * Root-level application component for the P2P lattice regions.
 *
 * <p>This is the application a P2P host hands incoming values to. It owns their
 * merge: an incoming root, or a path value reduced to its path, is projected to what
 * this node wants. The projection reduces the social region to the owners this node
 * wants and the public rooms to the ones it has joined, and leaves out {@code :local},
 * which this node neither accepts nor publishes. Its {@link NodeRegistry} merges the {@code :p2p} region and keeps the
 * node records this node wants; the lattice merge takes the other regions as
 * declared, verifying each owner's slot. The two merge in separate updates, as
 * keyed regions do, so a reader may see one before the other. The application also
 * owns the P2P policy that reads the lattice: the social owners and rooms this node
 * wants and the paths to pull from its peers.</p>
 *
 * <p>It assembles each region's components side by side: the registry at
 * {@code [:p2p]} with its validated view, the {@link NodeDirectory}, and this node's
 * record at {@code [:local <node key> :p2p]}, the {@link ContactRecords} holding the
 * {@link Blocklist}, the {@link Seeds} and the joined rooms, beside those of any
 * services {@linkplain #addLocal added} to the node. The registry reads the local record only through what the
 * application supplies to it. It imports nothing from the node package. A
 * {@link P2PNode} assembles it with replication and calls it at the moments
 * replication knows about; a local application may use the same component over a
 * standalone {@link LatticeHost}.</p>
 *
 * <p>Every instance is bound to a host and has a directory and social policy.
 * Applications needing domain views or transaction drafts compose {@link Social}
 * and {@link P2PUser} over their own working cursor instead of inheriting this
 * node coordination component.</p>
 *
 * <p>The application publishes what it writes. When its policy edits local state,
 * such as this node's own record, it
 * syncs its host so the edit is persisted and announced.</p>
 */
public class P2PApplication extends ALatticeApplication<Index<Keyword,ACell>> {

	private final KeyedLattice lattice;
	/** Binds this application's regions at their root keys; this application merges them itself */
	private final Regions regions;
	private final LatticeHost<Index<Keyword,ACell>> host;
	private final SocialReplicationPolicy socialPolicy;
	private final AccountKey ownKey;
	private final BiFunction<ACell,ACell,SignedData<ACell>> signer;
	private final Supplier<CVMLong> clock;
	private final DIDKeyAuthorizer didAuthorizer;
	private final ASet<Keyword> servedRegions;
	private final NodeDirectory directory;
	/** This node's records in its {@code :local} slot, by service: its contacts and any {@link #addLocal added} */
	private final Map<Keyword,LocalRecord> locals=new ConcurrentHashMap<>();
	private final ContactRecords contacts;
	private final Blocklist blocklist;
	private final AccessList<AccountKey> allowed;
	private final Seeds seeds;
	private final NodeRegistry registry;
	private final P2PIdentities identities;

	/** Connects a relay with standard DID verification and no authoring capability. */
	public static P2PApplication connect(KeyedLattice lattice,LatticeHost<Index<Keyword,ACell>> host) {
		return connect(lattice,host,null,null,Utils::getCurrentTimestampCell,DIDKeyAuthorizer.CONVEX);
	}

	/**
	 * The optional node key identifies this node's record. The P2P signer can
	 * independently serve several public-key owners, even without a node key.
	 * The supplied root selects the regions it merges. Its social owners and the authors
	 * in its public rooms are verified with this same DID authoriser. Root delivery is a relay:
	 * domain components own any synthesis requiring a fresh signature.
	 */
	public static P2PApplication connect(KeyedLattice lattice,LatticeHost<Index<Keyword,ACell>> host,
			AccountKey ownKey,BiFunction<ACell,ACell,SignedData<ACell>> signer,
			Supplier<CVMLong> clock,DIDKeyAuthorizer didAuthorizer) {
		if (lattice.path(Social.KEY_SOCIAL)!=null) {
			lattice=lattice.addLattice(Social.KEY_SOCIAL,Social.ownerLattice(didAuthorizer));
		}
		ALattice<?> bundled=lattice.path(Keywords.APP);
		if (bundled instanceof KeyedLattice apps && apps.path(PublicRooms.KEY)!=null) {
			lattice=lattice.addLattice(Keywords.APP,apps.addLattice(PublicRooms.KEY,PublicRooms.lattice(didAuthorizer)));
		}
		return new P2PApplication(lattice,host,ownKey,signer,clock,didAuthorizer);
	}

	private P2PApplication(KeyedLattice lattice,LatticeHost<Index<Keyword,ACell>> host,
			AccountKey ownKey,BiFunction<ACell,ACell,SignedData<ACell>> signer,
			Supplier<CVMLong> clock,DIDKeyAuthorizer didAuthorizer) {
		super(host.cursor());
		this.lattice=lattice;
		this.host=host;
		this.ownKey=ownKey;
		this.signer=signer;
		this.clock=java.util.Objects.requireNonNull(clock);
		this.didAuthorizer=java.util.Objects.requireNonNull(didAuthorizer);
		this.servedRegions=Sets.fromCollection(lattice.getKeys()).exclude(LocalLattice.KEY_LOCAL);
		this.regions=new Regions(cursor());
		this.directory=new NodeDirectory(this);
		// Only a node that can sign its own :local slot keeps contact records
		this.contacts=ownsSlot()?new ContactRecords(cursor(),ownKey,this::signSlot,clock):null;
		if (contacts!=null) locals.put(P2PLattice.KEY_P2P,contacts);
		// These lists share the contact records' :local record; a node without that
		// record keeps them in memory of its own
		this.blocklist=(contacts==null)?new Blocklist(new Root<>(),clock):contacts.blocklist();
		this.allowed=(contacts==null)?new AccessList<>(new Root<>(),clock):contacts.allowed();
		this.seeds=(contacts==null)?new Seeds(new Root<>(),clock):contacts.seeds();
		this.socialPolicy=new SocialReplicationPolicy(regions,didAuthorizer,clock,
			(contacts==null)?new AccessList<>(new Root<>(),clock):contacts.rooms());
		// A node without contact records has reached no other node
		Supplier<ToIntFunction<AccountKey>> standings=(contacts==null)
			?() -> node -> ContactRecords.standing(null):contacts::standings;
		this.registry=regions.create(P2PLattice.KEY_P2P,(AForkableCursor<Index<Keyword,ACell>> region) ->
			new NodeRegistry(region,ownKey,blocklist::isBlocked,standings));
		this.identities=regions.create(P2PLattice.KEY_ID,P2PIdentities::new);
	}

	AccountKey ownKey() { return ownKey; }
	Supplier<CVMLong> clock() { return clock; }

	/** This node's node registry, the component at {@code [:p2p]}. */
	NodeRegistry registry() { return registry; }

	/** This node's contact records, or null for a node without a key. */
	ContactRecords contacts() { return contacts; }

	/**
	 * Adds a private record of a service's own at {@code [:local <node key> <service>]},
	 * beside the node's records, starting from what the host retains there. It is synced
	 * and persisted with this application, and neither published nor accepted from other
	 * nodes. Services can be added at any time, before or after the node is launched.
	 *
	 * @param service keyword naming the service's record
	 * @return the service's record, which only it should edit
	 * @throws IllegalArgumentException if the record is already in use, as the node's own {@code :p2p} is
	 * @throws IllegalStateException if this node has no key to sign its slot with
	 */
	public LocalRecord addLocal(Keyword service) {
		if (!ownsSlot()) throw new IllegalStateException("A node needs a key to keep local records");
		var record=new LocalRecord(cursor(),service,ownKey,this::signSlot,clock);
		if (locals.putIfAbsent(service,record)!=null) throw new IllegalArgumentException("Local record already in use: "+service);
		return record;
	}

	private boolean ownsSlot() { return ownKey!=null && signer!=null; }

	/** Signs this node's own {@code :local} slot. */
	@SuppressWarnings("unchecked")
	private SignedData<AHashMap<Keyword,ACell>> signSlot(AHashMap<Keyword,ACell> slot) {
		return (SignedData<AHashMap<Keyword,ACell>>)(SignedData<?>)signer.apply(ownKey,slot);
	}

	/** The nodes and addresses this node refuses. */
	Blocklist blocklist() { return blocklist; }

	/** The nodes this node allows to connect to it when it serves only those. */
	AccessList<AccountKey> allowed() { return allowed; }

	/**
	 * The keys on a list whose entries have not expired, in byte order. A node key read
	 * from storage may be a plain blob, so these are typed as cells.
	 */
	static <K extends ABlobLike<?>> List<ACell> listed(AccessList<K> list) {
		Index<K,ACell> entries=list.exists()?list.value():null;
		List<ACell> keys=new ArrayList<>();
		if (entries!=null) for (long i=0; i<entries.count(); i++) {
			K key=entries.entryAt(i).getKey();
			if (list.contains(key)) keys.add(key);
		}
		return keys;
	}

	/** The seed nodes this node joins the network through. */
	Seeds seeds() { return seeds; }

	/**
	 * Blocks a node: refuses it from now on and drops its record. Nothing is synced.
	 * Returns whether it was not blocked before.
	 */
	boolean block(AccountKey node) {
		boolean added=blocklist.block(node);
		registry.drop(node);
		directory.refresh();
		return added;
	}

	/** Syncs each local record into this node's {@code :local} slot, signing it once for each that changed. */
	@Override
	protected void syncChildren() {
		for (LocalRecord record:locals.values()) record.sync();
	}

	/** Persists the local records, each of which is a working copy of its own. */
	@Override
	protected void persistChildren(Persister persister) throws IOException {
		for (LocalRecord record:locals.values()) record.persist(persister);
	}

	/** The regions this node's record names as its interests: the keys of the root lattice it was connected with, never {@code :local}. */
	ASet<Keyword> servedRegions() { return servedRegions; }

	/**
	 * Merges an incoming root projected to what this node wants ({@link #project}).
	 * The registry takes the {@code :p2p} region and the lattice merge the rest,
	 * verifying each owner's slot and each room's posts. A path delivery arrives here reduced to its path,
	 * so the same projection selects it. A value that is not an index changes nothing.
	 */
	@Override
	@SuppressWarnings("unchecked")
	public Index<Keyword,ACell> merge(ACell other) {
		if (!(other instanceof Index<?,?>)) return cursor().get();
		Index<Keyword,ACell> incoming=(Index<Keyword,ACell>)other;
		ACell apps=incoming.get(Keywords.APP);
		// Rooms go first: their verified posts decide some of the owners this node wants
		if (apps!=null) mergeWanted(Index.of(Keywords.APP,apps));
		return mergeWanted(incoming.dissoc(Keywords.APP));
	}

	private Index<Keyword,ACell> mergeWanted(Index<Keyword,ACell> incoming) {
		Index<Keyword,ACell> wanted=project(incoming);
		// The registry judges its own region
		registry.merge(wanted.get(P2PLattice.KEY_P2P));
		Index<Keyword,ACell> rest=wanted.dissoc(P2PLattice.KEY_P2P);
		return cursor().updateAndGet(own -> lattice.merge(own,rest));
	}

	/** Reduces a path delivery to a root with this application's lattice, then merges that root. */
	@Override
	protected Index<Keyword,ACell> mergeAtPath(ACell value,ACell... path) {
		Index<Keyword,ACell> reduced=LatticeComponent.reduce(lattice,value,path);
		return reduced==null?cursor().get():merge(reduced);
	}

	/** The root lattice this application was connected with, which selects the regions it merges. */
	public KeyedLattice getLattice() { return lattice; }

	/** The authoriser that decides which keys this application accepts a DID's signature from. */
	public DIDKeyAuthorizer getDIDAuthorizer() { return didAuthorizer; }

	/**
	 * Projects a root to what this node exchanges with others: every region as
	 * declared except {@code :local}, which holds state that is not shared externally, with the
	 * social region reduced to the owners this node wants and the public rooms to the ones
	 * it has joined. Incoming roots merge
	 * through it and a node publishes through it.
	 */
	Index<Keyword,ACell> project(Index<Keyword,ACell> root) {
		Index<Keyword,ACell> wanted=socialPolicy.projectRoot(root);
		return (wanted==null)?null:wanted.dissoc(LocalLattice.KEY_LOCAL);
	}

	/** The social users this node holds. Reading needs no key; only registered local users can write. */
	public Social social() {
		return policy().social();
	}

	/** Registers a local {@code did:key} social user and returns the shared social component. */
	public Social social(AKeyPair userKeyPair) {
		if (userKeyPair==null) throw new IllegalArgumentException("User key pair must not be null");
		return social(DID.forKey(userKeyPair.getAccountKey()),userKeyPair);
	}

	/** Registers a local stable DID with one currently authorised signing key and opens it. */
	public Social social(AString did,AKeyPair userKeyPair) {
		if (userKeyPair==null) throw new IllegalArgumentException("User key pair must not be null");
		SocialReplicationPolicy policy=policy();
		policy.addLocalUser(did,userKeyPair);
		return policy.social();
	}

	/** Retains an additional social DID independently of local follow lists. */
	public void pinSocial(AString did) {
		policy().pin(did);
	}

	/**
	 * The public rooms this node holds. A node keeps and shares only the rooms it has
	 * joined, which {@link P2PNode#joinRoom} and {@link P2PNode#createRoom} do.
	 */
	public PublicRooms rooms() {
		return policy().rooms();
	}

	/** Returns the component representing one P2P user's owned regions, signed with this application's signer. */
	public P2PUser p2p(AccountKey userKey) {
		return p2p(userKey,signer);
	}

	/**
	 * Returns the component representing one P2P user's owned regions, signed with an
	 * owner-aware signer that may serve several keys. A null signer opens a read view.
	 */
	public P2PUser p2p(AccountKey userKey,BiFunction<ACell,ACell,SignedData<ACell>> signer) {
		return P2PUser.create(identities.identity(userKey,signer),registry.node(userKey,signer));
	}

	/** Returns the component at one user's identity slot, wrapped in its signing boundary. */
	public P2PIdentity identity(AccountKey userKey) {
		return identities.identity(userKey,signer);
	}

	/** Returns the component at one user's node-record slot, wrapped in its signing boundary. */
	public P2PNodeRecord node(AccountKey userKey) {
		return registry.node(userKey,signer);
	}

	/**
	 * Paths a node pulls from a newly admitted peer, in order: the infrastructure
	 * regions, then everything its policy wants ({@link SocialReplicationPolicy#paths}).
	 * Each arrives through {@link #merge}, which verifies the owner envelopes without
	 * editing local intent.
	 */
	List<AVector<ACell>> bootstrapPaths() {
		List<AVector<ACell>> paths=new ArrayList<>();
		paths.add(Vectors.of(P2PLattice.KEY_P2P));
		paths.add(Vectors.of(P2PLattice.KEY_ID));
		paths.addAll(policy().paths());
		return paths;
	}

	/** This application's validated view of the node registry. */
	NodeDirectory directory() {
		return directory;
	}

	/** This application's social and room retention and admission policy. */
	SocialReplicationPolicy policy() {
		return socialPolicy;
	}

	/**
	 * Syncs this application, then publishes the host root, so an edit made by this
	 * application's policy, and its contact records, are persisted and announced.
	 */
	void syncHost() {
		sync();
		host.sync();
	}
}
