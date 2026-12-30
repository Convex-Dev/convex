package convex.social;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.cvm.Keywords;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.TimestampOrder;
import convex.lattice.cursor.AForkableCursor;

/**
 * One trusted local management view. Writers are actor/key pairs. Peers are
 * authenticated transport keys, with independent permissions in each direction.
 * Pass remote input through receive or adoptMetadata, never through the local view.
 */
public final class RoomManager {
	static final Keyword ROOM=Keyword.intern("room");
	private static final Keyword WRITERS=Keyword.intern("writers");
	static final Keyword TS=Keyword.intern("ts");
	private static final Keyword SOURCES=Keyword.intern("sources");
	private static final Keyword SHARES=Keyword.intern("shares");
	private static final Keyword OLD_RECEIVE=Keyword.intern("receive");
	private static final Keyword OLD_SHARE=Keyword.intern("share");
	private static final Keyword METADATA_FROM=Keyword.intern("metadata-from");
	static final TimestampOrder<AHashMap<Keyword,ACell>> ORDER=new TimestampOrder<>(record -> record.get(TS));

	private final AForkableCursor<AHashMap<Keyword,ACell>> slot;
	private final Room room;
	private final RoomLattice rule;
	private final DIDKeyAuthorizer creators;
	private final Supplier<CVMLong> clock;

	static AHashMap<Keyword,ACell> initial(RoomLattice rule,boolean creating,CVMLong time) {
		ASet<ACell> writers=Sets.empty();
		if (creating) writers=writers.include(Vectors.create(rule.creatorDID(),rule.genesis().getAccountKey()));
		return Maps.of(TS,Objects.requireNonNull(time),ROOM,rule.zero(),WRITERS,writers,SOURCES,Sets.empty(),SHARES,Sets.empty());
	}

	// Earlier private records had no clock. Read them at the epoch without writing on open.
	static AHashMap<Keyword,ACell> normalise(AHashMap<Keyword,ACell> record) {
		if (record==null || record.containsKey(TS) || !record.containsKey(OLD_RECEIVE)
				|| !record.containsKey(OLD_SHARE) || record.containsKey(SOURCES) || record.containsKey(SHARES)) return record;
		return record.dissoc(OLD_RECEIVE).dissoc(OLD_SHARE).assoc(TS,CVMLong.ZERO)
			.assoc(SOURCES,record.get(OLD_RECEIVE)).assoc(SHARES,record.get(OLD_SHARE));
	}

	static boolean removed(ACell value) {
		return value instanceof AHashMap<?,?> record && record.count()==1 && record.containsKey(TS);
	}

	static boolean admissionChanged(AHashMap<Keyword,ACell> prior,AHashMap<Keyword,ACell> dest) {
		return !Utils.equals(prior.get(WRITERS),dest.get(WRITERS)) || !Utils.equals(prior.get(SOURCES),dest.get(SOURCES));
	}

	private static boolean validKey(ACell value) {
		return value instanceof ABlob key && key.count()==AccountKey.LENGTH;
	}

	static boolean validPolicy(AHashMap<Keyword,ACell> record) {
		if (!ORDER.checkForeign(record)) return false;
		if (removed(record)) return true;
		if (!(record.get(WRITERS) instanceof ASet<?> writers) || !(record.get(SOURCES) instanceof ASet<?> sources)
				|| !(record.get(SHARES) instanceof ASet<?> shares)) return false;
		for (ACell pair:writers) {
			if (!(pair instanceof AVector<?> v) || v.count()!=2 || !(v.get(0) instanceof AString actor)
					|| actor.count()>1024 || actor.isBlank() || !validKey(v.get(1))) return false;
		}
		for (ACell key:sources) if (!validKey(key)) return false;
		for (ACell key:shares) if (!validKey(key)) return false;
		return !record.containsKey(METADATA_FROM) || validKey(record.get(METADATA_FROM));
	}

	RoomManager(AForkableCursor<AHashMap<Keyword,ACell>> slot,SignedData<?> genesis,DIDKeyAuthorizer creators,
			Supplier<CVMLong> clock) {
		this.slot=slot;
		this.clock=clock;
		this.creators=creators;
		this.rule=new RoomLattice(genesis,creators,this::canPost);
		this.room=new Room(slot.path(ROOM),rule);
	}

	/** Live local component for authoring, observation and history. */
	public Room room() { return room; }
	public Blob roomID() { return rule.roomID(); }
	public SignedData<?> genesis() { return rule.genesis(); }

	/** Version of the private settings. Changes to the enclosed room leave this unchanged. */
	public long timestamp() { return ORDER.applyAsLong(normalise(slot.get())); }

	/** Snapshot of the actor and signing key grants, including venue attestations. */
	public record Writer(AString actor,AccountKey key) {}

	public Set<Writer> writers() {
		var result=new HashSet<Writer>();
		for (ACell pair:grants(WRITERS)) {
			var grant=(AVector<?>)pair;
			result.add(new Writer((AString)grant.get(0),AccountKey.parse(grant.get(1))));
		}
		return Set.copyOf(result);
	}

	public Set<AccountKey> sources() { return peers(SOURCES); }
	public Set<AccountKey> shares() { return peers(SHARES); }

	private Set<AccountKey> peers(Keyword field) {
		var result=new HashSet<AccountKey>();
		for (ACell peer:grants(field)) result.add(AccountKey.parse(peer));
		return Set.copyOf(result);
	}

	private ASet<ACell> grants(Keyword field) {
		var held=slot.getOrDefault(null);
		return current(held)?RT.ensureSet(normalise(held).get(field)):Sets.empty();
	}

	private boolean current(AHashMap<Keyword,ACell> held) {
		return held!=null && rule.genesis().equals(RT.getIn(held,ROOM,Keywords.GENESIS));
	}

	private boolean allowed(Keyword field,ACell value) {
		return value!=null && grants(field).contains(value);
	}

	private void editPolicy(UnaryOperator<AHashMap<Keyword,ACell>> edit) {
		slot.update(held -> {
			if (!current(held)) throw new IllegalStateException("Room no longer managed");
			var previous=normalise(held);
			var next=edit.apply(previous);
			return Utils.equals(previous,next)?held:next.assoc(TS,Objects.requireNonNull(clock.get()));
		});
	}

	private void grant(Keyword field,ACell value,boolean enabled) {
		Objects.requireNonNull(value);
		editPolicy(held -> {
			var entries=RT.ensureSet(held.get(field));
			return held.assoc(field,enabled?entries.include(value):entries.exclude(value));
		});
	}

	/** Grant or remove the key's own did:key identity. */
	public void setWriter(AccountKey key,boolean enabled) {
		setWriter(DID.forKey(key),key,enabled);
	}

	/** Explicitly trust a key to attest to this actor, e.g. a venue signing for an agent. */
	public void setWriter(AString actor,AccountKey key,boolean enabled) {
		if (actor==null || actor.isBlank() || actor.count()>1024) throw new IllegalArgumentException("Invalid actor");
		grant(WRITERS,Vectors.create(actor,Objects.requireNonNull(key)),enabled);
	}

	public boolean canPost(AString actor,AccountKey key) {
		return allowed(WRITERS,Vectors.create(actor,key));
	}

	public void setSource(AccountKey peer,boolean enabled) { grant(SOURCES,peer,enabled); }
	public void setShare(AccountKey peer,boolean enabled) { grant(SHARES,peer,enabled); }
	public boolean acceptsFrom(AccountKey peer) { return allowed(SOURCES,peer); }
	public boolean sharesWith(AccountKey peer) { return allowed(SHARES,peer); }

	/** Pin a trusted metadata sender independently of post relays. Null restores local management. */
	public void setMetadataSource(AccountKey peer) {
		editPolicy(held -> peer==null?held.dissoc(METADATA_FROM):held.assoc(METADATA_FROM,peer));
	}

	/** Opt in to a key verified for the creator-designated source. */
	public void followSource(AccountKey peer,DIDKeyAuthorizer authorizer) {
		if (!authorizer.safeAuthorises(room.sourceDID(),peer)) throw new IllegalArgumentException("Unverified room source");
		setMetadataSource(peer);
	}

	public boolean trustsMetadataFrom(AccountKey peer) {
		return trustsMetadataFrom(peer,slot.getOrDefault(null));
	}

	public AccountKey metadataSource() {
		var held=slot.getOrDefault(null);
		return current(held)?AccountKey.parse(held.get(METADATA_FROM)):null;
	}

	private boolean trustsMetadataFrom(AccountKey peer,AHashMap<Keyword,ACell> held) {
		return peer!=null && current(held) && peer.equals(held.get(METADATA_FROM));
	}

	private Room sharedSnapshot(AccountKey peer) {
		var snapshot=slot.snapshot();
		var held=snapshot.getOrDefault(null);
		if (peer==null || !current(held) || !((ASet<?>)normalise(held).get(SHARES)).contains(peer)) return null;
		return new Room(snapshot.path(ROOM),rule);
	}

	/** A bounded room page for an allowed recipient, without metadata or local grants. */
	public AHashMap<Keyword,ACell> pageFor(AccountKey peer,Blob before,int limit) {
		var snapshot=sharedSnapshot(peer);
		if (snapshot==null) return null;
		return rule.zero().assoc(RoomLattice.POSTS,snapshot.entriesBefore(before,limit));
	}

	/** A single observed post, even when it sorts before the latest page. */
	public AHashMap<Keyword,ACell> postFor(AccountKey peer,Blob id) {
		var snapshot=sharedSnapshot(peer);
		if (snapshot==null) return null;
		var post=snapshot.envelope(id);
		return post==null?null:rule.zero().assoc(RoomLattice.POSTS,Index.create(id,post));
	}

	/** Export the current metadata explicitly. No posts or local policy are included. */
	public AHashMap<Keyword,ACell> metadataFor(AccountKey peer) {
		var snapshot=sharedSnapshot(peer);
		if (snapshot==null) return null;
		return Maps.of(Keywords.GENESIS,rule.genesis(),Keywords.METADATA,snapshot.metadata());
	}

	/**
	 * Accept a record or page from an authenticated peer. A true result means the
	 * delivery passed the peer and room checks. Each post still needs admission.
	 */
	public boolean receive(AccountKey peer,ACell value) {
		AHashMap<Keyword,ACell> incoming=RT.ensureHashMap(value);
		if (peer==null || !rule.checkForeign(incoming) || !acceptsFrom(peer)) return false;
		var before=slot.getAndUpdate(held -> {
			if (!current(held) || !((ASet<?>)normalise(held).get(SOURCES)).contains(peer)) return held;
			// Use one immutable view of grants for this attempt, including every post in a page.
			var writers=(ASet<?>)held.get(WRITERS);
			var admission=new RoomLattice(rule.genesis(),creators,(actor,key) -> writers.contains(Vectors.create(actor,key)));
			var merged=admission.merge(RT.ensureHashMap(held.get(ROOM)),incoming);
			return held.assoc(ROOM,merged);
		});
		return current(before) && ((ASet<?>)normalise(before).get(SOURCES)).contains(peer);
	}

	/** Explicit adoption after the caller has checked transport identity and freshness. */
	public boolean adoptMetadata(AccountKey peer,ACell record) {
		if (!trustsMetadataFrom(peer)) return false;
		var fields=room.managerMetadata(record);
		var before=slot.getAndUpdate(held -> {
			if (!trustsMetadataFrom(peer,held)) return held;
			var local=RT.ensureHashMap(held.get(ROOM));
			return held.assoc(ROOM,local.assoc(Keywords.METADATA,fields));
		});
		return trustsMetadataFrom(peer,before);
	}
}
