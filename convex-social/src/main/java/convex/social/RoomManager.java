package convex.social;

import static convex.social.RoomLattice.validActor;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import convex.auth.did.DID;
import convex.auth.did.DIDKey;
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
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.TimestampOrder;
import convex.lattice.cursor.AForkableCursor;

/**
 * One trusted local management view. Writers and peers are identified by DID.
 * The authenticated key must be authorised by a current authority snapshot.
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
	private static final Keyword OLD_DELEGATES=Keyword.intern("delegates");
	private static final Keyword METADATA_FROM=Keyword.intern("metadata-from");
	static final TimestampOrder<AHashMap<Keyword,ACell>> ORDER=new TimestampOrder<>(record -> record.get(TS));

	private final AForkableCursor<AHashMap<Keyword,ACell>> slot;
	private final Room room;
	private final RoomLattice rule;
	private final DIDKeyAuthorizer creators;
	private final Supplier<CVMLong> clock;
	private final Supplier<DIDKeyAuthorizer> authorities;

	static AHashMap<Keyword,ACell> initial(RoomLattice rule,boolean creating,CVMLong time) {
		ASet<ACell> writers=Sets.empty();
		if (creating) writers=writers.include(rule.creatorDID());
		return Maps.of(TS,Objects.requireNonNull(time),ROOM,rule.zero(),WRITERS,writers,SOURCES,Sets.empty(),SHARES,Sets.empty());
	}

	// Earlier records used raw keys. Convert only on read or a real management edit.
	// A grant to a particular signer for another actor cannot become a grant
	// to all keys of either DID. These require an explicit new writer decision.
	static AHashMap<Keyword,ACell> normalise(AHashMap<Keyword,ACell> record) {
		if (record==null || removed(record)) return record;
		if (!record.containsKey(TS) && record.containsKey(OLD_RECEIVE) && record.containsKey(OLD_SHARE)
				&& !record.containsKey(SOURCES) && !record.containsKey(SHARES)) {
			record=record.dissoc(OLD_RECEIVE).dissoc(OLD_SHARE).assoc(TS,CVMLong.ZERO)
				.assoc(SOURCES,record.get(OLD_RECEIVE)).assoc(SHARES,record.get(OLD_SHARE));
		}
		if (record.containsKey(ROOM) && record.containsKey(OLD_DELEGATES)) record=record.dissoc(OLD_DELEGATES);
		if (record.get(WRITERS) instanceof ASet<?> old && !old.isEmpty() && old.get(0) instanceof AVector<?>) {
			ASet<AString> writers=Sets.empty();
			for (var item:old) {
				if (!(item instanceof AVector<?> v) || v.count()!=2 || !(v.get(0) instanceof AString actor)
						|| !validKey(v.get(1))) return record;
				var signer=DID.forKey(AccountKey.parse(v.get(1)));
				if (actor.equals(signer)) writers=writers.include(actor);
			}
			record=record.assoc(WRITERS,writers);
		}
		record=upgradePeers(upgradePeers(record,SOURCES),SHARES);
		var sender=record.get(METADATA_FROM);
		return validKey(sender)?record.assoc(METADATA_FROM,DID.forKey(AccountKey.parse(sender))):record;
	}

	private static AHashMap<Keyword,ACell> upgradePeers(AHashMap<Keyword,ACell> record,Keyword field) {
		if (!(record.get(field) instanceof ASet<?> old) || old.isEmpty() || !validKey(old.get(0))) return record;
		ASet<AString> peers=Sets.empty();
		for (var key:old) {
			if (!validKey(key)) return record;
			peers=peers.include(DID.forKey(AccountKey.parse(key)));
		}
		return record.assoc(field,peers);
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

	private static boolean validDID(ACell value) {
		return value instanceof AString did && DID.isCanonicalBase(did)
			&& (!did.startsWith("did:key:") || DID.keyFromDID(did)!=null);
	}

	private static boolean validWriter(ACell value) {
		if (!(value instanceof AString did) || !validActor(did)) return false;
		return did.startsWith("did:key:")?DIDKey.controllerKey(did)!=null:DID.isCanonicalBase(did);
	}

	private static AString requireDID(AString did) {
		if (!validDID(did)) throw new IllegalArgumentException("Expected a canonical base DID");
		return did;
	}

	static boolean validPolicy(AHashMap<Keyword,ACell> record) {
		if (!ORDER.checkForeign(record)) return false;
		if (removed(record)) return true;
		if (!(record.get(WRITERS) instanceof ASet<?> writers) || !(record.get(SOURCES) instanceof ASet<?> sources)
				|| !(record.get(SHARES) instanceof ASet<?> shares)) return false;
		for (ACell did:writers) if (!validWriter(did)) return false;
		for (ACell did:sources) if (!validDID(did)) return false;
		for (ACell did:shares) if (!validDID(did)) return false;
		return !record.containsKey(METADATA_FROM) || validDID(record.get(METADATA_FROM));
	}

	RoomManager(AForkableCursor<AHashMap<Keyword,ACell>> slot,SignedData<?> genesis,DIDKeyAuthorizer creators,
			Supplier<CVMLong> clock,Supplier<DIDKeyAuthorizer> authorities,Room.PostCounter counter) {
		this.slot=slot;
		this.clock=clock;
		this.creators=creators;
		this.authorities=authorities;
		this.rule=new RoomLattice(genesis,creators,this::canPost);
		this.room=new Room(slot.path(ROOM),rule,System::currentTimeMillis,counter);
	}

	/** Live local component for authoring, observation and history. */
	public Room room() { return room; }
	public Blob roomID() { return rule.roomID(); }
	public SignedData<?> genesis() { return rule.genesis(); }

	/** Version of the private settings. Changes to the enclosed room leave this unchanged. */
	public long timestamp() { return ORDER.applyAsLong(normalise(slot.get())); }

	public Set<AString> writers() { return identities(WRITERS); }
	public Set<AString> sources() { return identities(SOURCES); }
	public Set<AString> shares() { return identities(SHARES); }

	private Set<AString> identities(Keyword field) {
		var result=new HashSet<AString>();
		for (ACell did:grants(field)) result.add((AString)did);
		return Set.copyOf(result);
	}

	private ASet<ACell> grants(Keyword field) {
		var held=slot.getOrDefault(null);
		return current(held)?RT.ensureSet(normalise(held).get(field)):Sets.empty();
	}

	private boolean current(AHashMap<Keyword,ACell> held) {
		return held!=null && rule.genesis().equals(RT.getIn(held,ROOM,Keywords.GENESIS));
	}

	private static boolean authorised(DIDKeyAuthorizer view,AString did,AccountKey key) {
		if (did==null || key==null) return false;
		// Direct key grants remain pinned even with a permissive external resolver.
		if (did.startsWith("did:key:")) return DIDKeyAuthorizer.STRICT.safeAuthorises(did,key);
		return view!=null && view.safeAuthorises(did,key);
	}

	private boolean allowed(AHashMap<Keyword,ACell> held,Keyword field,AccountKey key,DIDKeyAuthorizer view) {
		if (key==null || !current(held)) return false;
		var peers=(ASet<?>)normalise(held).get(field);
		if (peers.isEmpty()) return false;
		if (peers.contains(DID.forKey(key))) return true;
		if (view==null || view==DIDKeyAuthorizer.CONVEX || view==DIDKeyAuthorizer.STRICT) return false;
		for (ACell peer:peers) {
			var did=(AString)peer;
			if (!did.startsWith("did:key:") && view.safeAuthorises(did,key)) return true;
		}
		return false;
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
	public void setWriter(AccountKey key,boolean enabled) { setWriter(DID.forKey(key),enabled); }

	public void setWriter(AString did,boolean enabled) {
		if (!validWriter(did)) throw new IllegalArgumentException("Invalid writer DID");
		grant(WRITERS,did,enabled);
	}

	/** The room admits the actor DID. Its identity authority supplies the signer binding. */
	public boolean canPost(AString actor,AccountKey key) {
		var held=slot.getOrDefault(null);
		return current(held) && canPost(normalise(held),actor,key,authorities.get());
	}

	private static boolean canPost(AHashMap<Keyword,ACell> policy,AString actor,AccountKey key,DIDKeyAuthorizer view) {
		if (actor==null || !((ASet<?>)policy.get(WRITERS)).contains(actor)) return false;
		// The key controls its hosted identities, but the grant only covers this exact actor.
		if (actor.startsWith("did:key:")) {
			if (!DIDKeyAuthorizer.CONVEX.safeAuthorises(actor,key)) return false;
			// Direct grants pin their own key. A custom authority can further restrict hosted actors.
			if (view==DIDKeyAuthorizer.CONVEX || DID.forKey(key).equals(actor)) return true;
		}
		return view!=null && view.safeAuthorises(actor,key);
	}

	public void setSource(AString did,boolean enabled) { grant(SOURCES,requireDID(did),enabled); }
	public void setShare(AString did,boolean enabled) { grant(SHARES,requireDID(did),enabled); }
	public void setSource(AccountKey peer,boolean enabled) { setSource(DID.forKey(peer),enabled); }
	public void setShare(AccountKey peer,boolean enabled) { setShare(DID.forKey(peer),enabled); }
	public boolean acceptsFrom(AccountKey peer) { return allowed(slot.getOrDefault(null),SOURCES,peer,authorities.get()); }
	public boolean sharesWith(AccountKey peer) { return allowed(slot.getOrDefault(null),SHARES,peer,authorities.get()); }

	/** Choose a DID or direct key for metadata. Null restores local management. */
	public void setMetadataSource(ACell identity) {
		var did=identity instanceof AccountKey key?DID.forKey(key):identity;
		if (did!=null && !validDID(did)) throw new IllegalArgumentException("Invalid metadata source DID");
		editPolicy(held -> did==null?held.dissoc(METADATA_FROM):held.assoc(METADATA_FROM,did));
	}

	/** Opt in to the creator-designated source DID, including future authorised keys. */
	public void followSource() {
		if (room.sourceDID()==null) throw new IllegalStateException("No room source");
		setMetadataSource(room.sourceDID());
	}

	/** Verify the designated source once and pin just this key. */
	public void followSource(AccountKey peer,DIDKeyAuthorizer authorizer) {
		if (!authorised(authorizer,room.sourceDID(),peer)) throw new IllegalArgumentException("Unverified room source");
		setMetadataSource(peer);
	}

	public boolean trustsMetadataFrom(AccountKey peer) {
		return authorised(authorities.get(),metadataSource(),peer);
	}

	public AString metadataSource() { return metadataSource(slot.getOrDefault(null)); }

	private AString metadataSource(AHashMap<Keyword,ACell> held) {
		return current(held)?(AString)normalise(held).get(METADATA_FROM):null;
	}

	private Room sharedSnapshot(AccountKey peer) {
		var snapshot=slot.snapshot();
		var held=snapshot.getOrDefault(null);
		if (!allowed(held,SHARES,peer,authorities.get())) return null;
		return new Room(snapshot.path(ROOM),rule);
	}

	/** A bounded room page for an allowed recipient, without metadata or local grants. */
	public AHashMap<Keyword,ACell> pageFor(AccountKey peer,Blob before,int limit) {
		var snapshot=sharedSnapshot(peer);
		if (snapshot==null) return null;
		return rule.zero().assoc(RoomLattice.EVENTS,snapshot.entriesBefore(before,limit));
	}

	/** A single observed event of any type, even when it sorts before the latest page. */
	public AHashMap<Keyword,ACell> postFor(AccountKey peer,Blob id) {
		var snapshot=sharedSnapshot(peer);
		if (snapshot==null) return null;
		var post=snapshot.envelope(id);
		return post==null?null:rule.zero().assoc(RoomLattice.EVENTS,Index.create(id,post));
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
		var view=authorities.get();
		if (!rule.checkForeign(incoming) || !allowed(slot.getOrDefault(null),SOURCES,peer,view)) return false;
		var before=slot.getAndUpdate(held -> {
			if (!allowed(held,SOURCES,peer,view)) return held;
			// Use one immutable view of grants for this attempt, including every post in a page.
			var policy=normalise(held);
			var admission=new RoomLattice(rule.genesis(),creators,(actor,key) -> canPost(policy,actor,key,view));
			var merged=admission.merge(RT.ensureHashMap(held.get(ROOM)),incoming);
			return held.assoc(ROOM,merged);
		});
		return allowed(before,SOURCES,peer,view);
	}

	/** Explicit adoption after the caller has checked transport identity and freshness. */
	public boolean adoptMetadata(AccountKey peer,ACell record) {
		var view=authorities.get();
		if (!authorised(view,metadataSource(),peer)) return false;
		var fields=room.managerMetadata(record);
		var before=slot.getAndUpdate(held -> {
			if (!authorised(view,metadataSource(held),peer)) return held;
			var local=RT.ensureHashMap(held.get(ROOM));
			return held.assoc(ROOM,local.assoc(Keywords.METADATA,fields));
		});
		return authorised(view,metadataSource(before),peer);
	}
}
