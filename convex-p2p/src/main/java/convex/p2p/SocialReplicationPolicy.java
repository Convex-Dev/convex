package convex.p2p;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.AccessList;
import convex.lattice.Regions;
import convex.lattice.cursor.AForkableCursor;
import convex.social.PublicRooms;
import convex.social.Room;
import convex.social.SignedSocialEvent;
import convex.social.Social;

/**
 * Default social retention policy, owned by the P2P application: the rooms this node
 * has joined, and the owners of public social state it wants. Those are its local
 * users, its pins, the people its users follow directly and the authors of recent
 * posts in joined rooms.
 *
 * <p>It offers that decision as a projection of the root, which the application merges
 * incoming values through and a node publishes through, and as the paths to pull.</p>
 */
final class SocialReplicationPolicy {

	/** Latest posts in each joined room whose authors' social state this node wants. */
	static final int RECENT_POSTS=100;

	private final DIDKeyAuthorizer authorizer;
	private final Social social;
	private final PublicRooms rooms;
	private final AccessList<Blob> joined;
	private final Set<AString> localUsers=ConcurrentHashMap.newKeySet();
	private final ConcurrentHashMap<AString,AKeyPair> localSigners=
		new ConcurrentHashMap<>();
	private final Set<AString> pins=ConcurrentHashMap.newKeySet();

	/**
	 * @param regions The application's region container, in which this policy makes the social and room regions
	 * @param authorizer DID authoriser for social owners and authors of posts
	 * @param clock Clock that stamps social writes
	 * @param joined IDs of the rooms this node has joined
	 */
	SocialReplicationPolicy(Regions regions,DIDKeyAuthorizer authorizer,Supplier<CVMLong> clock,AccessList<Blob> joined) {
		this.authorizer=authorizer;
		this.joined=joined;
		Regions apps=regions.create(Keywords.APP,(AForkableCursor<Index<Keyword,ACell>> region) -> new Regions(region));
		rooms=apps.create(PublicRooms.KEY,(AForkableCursor<Index<Blob,AHashMap<Keyword,ACell>>> region) ->
			new PublicRooms(region,roomAuthors(authorizer),clock));
		social=regions.create(Social.KEY_SOCIAL,(AForkableCursor<AHashMap<ACell,SignedData<Index<Keyword,ACell>>>> region) ->
			Social.connect(region,authorizer,
				(owner,value) -> {
					AKeyPair key=localSigners.get(owner);
					return key==null?null:key.signData(value);
				},clock));
	}

	/**
	 * Verifies authors in public rooms: a {@code did:key} names the key that controls it, so
	 * its hosted identities can post on any node, as {@link Room} allows by default.
	 */
	static DIDKeyAuthorizer roomAuthors(DIDKeyAuthorizer authorizer) {
		return (did,key) -> DIDKeyAuthorizer.HOSTED.safeAuthorises(did,key) || authorizer.authorises(did,key);
	}

	/** Shared multi-DID authoring view; key rotation is observed by existing user views. */
	Social social() { return social; }

	/** The public rooms this node holds. */
	PublicRooms rooms() { return rooms; }

	/** Wants a room from now on. Returns whether it was not joined before. */
	boolean join(Blob room) {
		if (!SignedSocialEvent.validID(room)) throw new IllegalArgumentException("Expected a room ID");
		return joined.add(room);
	}

	/** Stops wanting a room and drops its posts. Returns whether it was joined. */
	boolean leave(Blob room) {
		boolean removed=joined.remove(room);
		rooms.drop(room);
		return removed;
	}

	/** The IDs of joined rooms, including those not yet received, oldest first. */
	List<Blob> joinedRooms() {
		Index<Blob,ACell> ids=joined.exists()?joined.value():null;
		List<Blob> result=new ArrayList<>();
		if (ids!=null) for (long i=0; i<ids.count(); i++) result.add(ids.entryAt(i).getKey());
		return result;
	}

	void addLocalUser(AString did,AKeyPair keyPair) {
		requireDID(did);
		if (keyPair==null) throw new IllegalArgumentException("Local signer must not be null");
		AccountKey signer=keyPair.getAccountKey();
		if (!authorizer.safeAuthorises(did,signer)) {
			throw new IllegalArgumentException("Signing key is not authorised for social DID "+did);
		}
		localUsers.add(did);
		localSigners.put(did,keyPair);
	}

	void pin(AString did) {
		requireDID(did);
		pins.add(did);
	}

	Set<AString> desiredOwners() {
		HashSet<AString> desired=new HashSet<>(localUsers);
		desired.addAll(pins);
		for (AString did:localUsers) {
			Set<AString> follows=social.user(did).follows().getActive();
			if (follows!=null) desired.addAll(follows);
		}
		for (Blob id:joinedRooms()) {
			Room room=rooms.room(id);
			if (room==null) continue;
			for (Room.Post post:room.history(null,RECENT_POSTS)) desired.add(post.actor());
		}
		return Set.copyOf(desired);
	}

	/** The paths of everything this node wants: each joined room, then each wanted owner's slot. */
	Set<AVector<ACell>> paths() {
		Set<AVector<ACell>> paths=new LinkedHashSet<>();
		for (Blob id:joinedRooms()) paths.add(Vectors.of(Keywords.APP,PublicRooms.KEY,id));
		for (AString did:desiredOwners()) paths.add(Vectors.of(Social.KEY_SOCIAL,did));
		return paths;
	}

	/**
	 * Projects a root to what this node wants: every region as it is, except that the
	 * social region is reduced to the wanted owners' valid slots and the public rooms
	 * to the joined ones.
	 */
	Index<Keyword,ACell> projectRoot(Index<Keyword,ACell> root) {
		if (root==null) return null;
		ACell social=root.get(Social.KEY_SOCIAL);
		if (social!=null) {
			ACell filtered=filterOwners(social,desiredOwners());
			root=root.assoc(Social.KEY_SOCIAL,(filtered==null)?Maps.empty():filtered);
		}
		if (root.get(Keywords.APP) instanceof Index<?,?> apps && apps.containsKey(PublicRooms.KEY)) {
			root=root.assoc(Keywords.APP,apps.assoc(PublicRooms.KEY,filterRooms(apps.get(PublicRooms.KEY))));
		}
		return root;
	}

	private Index<Blob,ACell> filterRooms(ACell value) {
		Index<Blob,ACell> held=RT.ensureIndex(value);
		Index<Blob,ACell> filtered=Index.none();
		if (held==null) return filtered;
		for (Blob id:joinedRooms()) {
			ACell room=held.get(id);
			if (room!=null) filtered=filtered.assoc(id,room);
		}
		return filtered;
	}

	@SuppressWarnings("unchecked")
	private ACell filterOwners(ACell value,Set<AString> desired) {
		if (!(value instanceof AHashMap<?,?> raw)) return null;
		AHashMap<ACell,ACell> owners=(AHashMap<ACell,ACell>)raw;
		AHashMap<ACell,ACell> filtered=Maps.empty();
		for (AString did:desired) {
			ACell slot=owners.get(did);
			if (slot!=null && validOwnerSlot(did,slot)) {
				filtered=filtered.assoc(did,slot);
			}
		}
		if (!owners.isEmpty() && filtered.isEmpty()) return null;
		return filtered;
	}

	private boolean validOwnerSlot(AString did,ACell value) {
		if (!(value instanceof SignedData<?> signed) || !signed.checkSignature()) return false;
		// Relaying an owner's envelope does not require understanding all its fields.
		if (!(signed.getValue() instanceof Index<?,?>)) return false;
		AccountKey signer=signed.getAccountKey();
		return authorizer.safeAuthorises(did,signer);
	}

	private static void requireDID(AString did) {
		if (!Social.isOwnerDID(did)) {
			throw new IllegalArgumentException("Unsupported social aggregate owner DID");
		}
	}
}
