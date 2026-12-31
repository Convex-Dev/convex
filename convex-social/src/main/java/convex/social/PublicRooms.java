package convex.social;

import java.util.Objects;
import java.util.function.Supplier;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.SignedData;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.ALattice;
import convex.lattice.AMapComponent;
import convex.lattice.LatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Root;
import convex.lattice.generic.AUnionLattice;

/**
 * Rooms anyone can read and post to, keyed by room ID. The signed opening event of a
 * room proves its ID, so a room fetched from any peer is genuine, and each post is
 * verified against its author's DID. Serve this collection only as public data.
 *
 * <p>The collection holds whatever valid rooms are merged into it. Which rooms to
 * accept, keep and publish is for the application. {@link Rooms} manages private
 * rooms with their own writers.</p>
 */
public final class PublicRooms extends AMapComponent<Blob,AHashMap<Keyword,ACell>,Index<Blob,AHashMap<Keyword,ACell>>>
		implements TransactionalComponent<Index<Blob,AHashMap<Keyword,ACell>>,PublicRooms> {

	/** Application name under {@code :app} in a node's root. */
	public static final Keyword KEY=Keyword.intern("social-rooms");

	/** Public rooms whose authors are direct or hosted {@code did:key} identities. */
	public static final ALattice<Index<Blob,AHashMap<Keyword,ACell>>> LATTICE=lattice(DIDKeyAuthorizer.CONVEX);

	private final ALattice<Index<Blob,AHashMap<Keyword,ACell>>> lattice;
	private final DIDKeyAuthorizer authority;
	private final Supplier<CVMLong> clock;

	/** Public rooms whose authors and creators are verified by the given authority. */
	public static ALattice<Index<Blob,AHashMap<Keyword,ACell>>> lattice(DIDKeyAuthorizer authority) {
		return new Collection(authority);
	}

	/**
	 * @param cursor Location of the collection, created by its first room
	 * @param authority Verifies the signing key of each opening event and post
	 * @param clock Supplies the time of new rooms and posts
	 */
	public PublicRooms(AForkableCursor<Index<Blob,AHashMap<Keyword,ACell>>> cursor,DIDKeyAuthorizer authority,
			Supplier<CVMLong> clock) {
		super(cursor);
		this.lattice=lattice(authority);
		this.authority=authority;
		this.clock=Objects.requireNonNull(clock);
	}

	/** Creates a room, opened and signed by its creator, who has no special rights in it. */
	public Room create(AKeyPair creator,String name) {
		return create(DID.forKey(creator.getAccountKey()),creator,name);
	}

	/**
	 * Creates a room as an identity that a key signs for, as {@link #create(AKeyPair, String)} does.
	 *
	 * @param creator DID named as the room's creator
	 * @param signer key signing for that DID
	 * @param name name of the room
	 * @return the new room
	 * @throws IllegalArgumentException if this collection's authority does not accept the key for the DID
	 */
	public Room create(AString creator,AKeyPair signer,String name) {
		var rule=rule(RoomLattice.createGenesis(signer,name,Objects.requireNonNull(creator),null,null,now()),authority);
		var room=open(rule);
		room.initialise();
		return room;
	}

	/** Opens a room this collection holds, or returns null. */
	public Room room(Blob id) {
		if (!SignedSocialEvent.validID(id)) return null;
		var rule=ruleFor(id,get(id),authority);
		return rule==null?null:open(rule);
	}

	/** Drops a room and its posts from this replica. Returns whether it was held. */
	public boolean drop(Blob id) {
		return SignedSocialEvent.validID(id) && remove(id)!=null;
	}

	private Room open(RoomLattice rule) {
		return new Room(entry(rule.roomID()),rule,this::now);
	}

	private long now() { return clock.get().longValue(); }

	private static RoomLattice rule(SignedData<?> genesis,DIDKeyAuthorizer authority) {
		return new RoomLattice(genesis,authority,authority::safeAuthorises);
	}

	/** The rule of the room a record holds, or null unless its opening event proves the ID. */
	private static RoomLattice ruleFor(ACell id,AHashMap<Keyword,ACell> record,DIDKeyAuthorizer authority) {
		if (record==null || !(record.get(Keywords.GENESIS) instanceof SignedData<?> genesis)) return null;
		RoomLattice rule;
		try {
			rule=rule(genesis,authority);
		} catch (IllegalArgumentException e) {
			return null; // not a valid opening event
		}
		return rule.roomID().equals(id)?rule:null;
	}

	@Override protected Index<Blob,AHashMap<Keyword,ACell>> createContainer() { return Index.none(); }

	@Override protected Index<Blob,AHashMap<Keyword,ACell>> requireMap(ACell value) {
		if (value==null) return null;
		Index<Blob,AHashMap<Keyword,ACell>> index=RT.ensureIndex(value);
		if (index==null) throw new IllegalStateException("Public rooms require an index at this path");
		return index;
	}

	/** Merges valid rooms and posts, ignoring everything else. */
	@Override public Index<Blob,AHashMap<Keyword,ACell>> merge(ACell incoming) {
		Index<Blob,AHashMap<Keyword,ACell>> rooms=RT.ensureIndex(incoming);
		return rooms==null?get():cursor().updateAndGet(own -> lattice.merge(own,rooms));
	}

	@Override protected Index<Blob,AHashMap<Keyword,ACell>> mergeAtPath(ACell value,ACell... path) {
		return merge(LatticeComponent.reduce(lattice,value,path));
	}

	/** Combines changes to a room as {@link Room} does, and keeps a room dropped on one side dropped. */
	@Override protected Index<Blob,AHashMap<Keyword,ACell>> reconcile(Index<Blob,AHashMap<Keyword,ACell>> base,
			Index<Blob,AHashMap<Keyword,ACell>> own,Index<Blob,AHashMap<Keyword,ACell>> other) {
		return reconcileEntries(base,own,other,(id,was,mine,theirs) -> {
			if (mine==null || theirs==null) return null;
			var room=new Room(new Root<>(),ruleFor(id,theirs.getValue(),authority));
			return theirs.withValue(room.reconciler().merge(was==null?null:was.getValue(),mine.getValue(),theirs.getValue()));
		});
	}

	@Override public PublicRooms rebind(AForkableCursor<Index<Blob,AHashMap<Keyword,ACell>>> cursor) {
		return new PublicRooms(cursor,authority,clock);
	}

	@Override public PublicRooms snapshot() { return rebind(storage().snapshot()); }
	@Override public PublicRooms fork() { return rebind(storage().fork()); }
	@Override public Watcher<PublicRooms> getWatcher() { return Watcher.create(storage(),this::rebind); }

	private static final class Collection extends AUnionLattice<Blob,AHashMap<Keyword,ACell>,Index<Blob,AHashMap<Keyword,ACell>>> {
		private final DIDKeyAuthorizer authority;

		Collection(DIDKeyAuthorizer authority) { this.authority=Objects.requireNonNull(authority); }

		@Override public Index<Blob,AHashMap<Keyword,ACell>> zero() { return Index.none(); }
		@Override public boolean checkForeign(Index<Blob,AHashMap<Keyword,ACell>> value) { return value instanceof Index; }

		// Judged before the typed child sees it
		@Override protected boolean checkEntry(ACell key,ACell value) { return value instanceof AHashMap; }

		@SuppressWarnings("unchecked")
		@Override public <T extends ACell> ALattice<T> path(ACell key) {
			return SignedSocialEvent.validID(key)?(ALattice<T>)new Slot((Blob)key,authority):null;
		}
	}

	/** One room, whose rule comes from the opening event in the record itself. */
	private static final class Slot extends ALattice<AHashMap<Keyword,ACell>> {
		private final Blob id;
		private final DIDKeyAuthorizer authority;

		Slot(Blob id,DIDKeyAuthorizer authority) {
			this.id=id;
			this.authority=authority;
		}

		@Override public AHashMap<Keyword,ACell> zero() { return null; }
		@Override public boolean checkForeign(AHashMap<Keyword,ACell> value) { return ruleFor(id,value,authority)!=null; }

		@Override public AHashMap<Keyword,ACell> merge(AHashMap<Keyword,ACell> own,AHashMap<Keyword,ACell> other) {
			if (other==null || Utils.equals(own,other)) return own;
			var rule=ruleFor(id,own==null?other:own,authority);
			return rule==null?own:rule.merge(own,other);
		}

		/** Part of a record names no opening event to judge it by, so only whole records merge. */
		@Override public <T extends ACell> ALattice<T> path(ACell key) { return null; }
	}
}
