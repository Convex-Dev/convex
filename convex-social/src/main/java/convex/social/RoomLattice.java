package convex.social;

import java.security.SecureRandom;
import java.util.Objects;
import java.util.function.BiPredicate;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.lattice.ALattice;
import convex.lattice.generic.AUnionLattice;
import convex.lattice.generic.AValueLattice;

/**
 * Admission and P2P routing for a room of signed social events. The opening
 * event fixes its identity. Replicas can combine entries without a room key.
 */
public final class RoomLattice extends ALattice<AHashMap<Keyword,ACell>> {
	public static final Keyword EVENTS=Keyword.intern("events");
	public static final Keyword ROOM=Keyword.intern("room");
	public static final Keyword REPLY_TO=Keyword.intern("reply-to");
	public static final Keyword NONCE=Keyword.intern("nonce");
	private static final int NONCE_BYTES=16;
	private static final SecureRandom RANDOM=new SecureRandom();

	private final SignedData<?> genesis;
	private final AString initialName;
	private final AString creatorDID;
	private final AString sourceDID;
	private final Blob roomID;
	private final DIDKeyAuthorizer writers;
	private final AHashMap<Keyword,ACell> empty;
	private final Events events=new Events();

	/** Create an unnamed conversation. */
	public static SignedData<AHashMap<Keyword,ACell>> createGenesis(AKeyPair creator) {
		return createGenesis(creator,null,null,null);
	}

	/** Create once per named conversation. Share the signed result with every replica. */
	public static SignedData<AHashMap<Keyword,ACell>> createGenesis(AKeyPair creator,String initialName) {
		return createGenesis(creator,initialName,null,null);
	}

	/** The signing key's DID is the default author. The source suggests a metadata authority. */
	public static SignedData<AHashMap<Keyword,ACell>> createGenesis(AKeyPair signer,String initialName,
			AString creatorDID,AString sourceDID) {
		return createGenesis(signer,initialName,creatorDID,sourceDID,null);
	}

	/** Create an opening event, optionally with a signed conversation starter. */
	public static SignedData<AHashMap<Keyword,ACell>> createGenesis(AKeyPair signer,String initialName,
			AString creatorDID,AString sourceDID,String text) {
		return createGenesis(signer,initialName,creatorDID,sourceDID,text,System.currentTimeMillis());
	}

	static SignedData<AHashMap<Keyword,ACell>> createGenesis(AKeyPair signer,String initialName,
			AString creatorDID,AString sourceDID,String text,long timestamp) {
		if (creatorDID==null) creatorDID=DID.forKey(signer.getAccountKey());
		AHashMap<Keyword,ACell> creation=Maps.of(Keywords.TYPE,ROOM,SocialEvent.AUTHOR,creatorDID,
			SocialEvent.TS,timestamp,NONCE,nonce());
		if (initialName!=null) creation=creation.assoc(Keywords.NAME,Strings.create(initialName));
		if (sourceDID!=null) creation=creation.assoc(Keywords.SOURCE,sourceDID);
		if (text!=null) creation=creation.assoc(SocialEvent.TEXT,Strings.create(text));
		validateCreation(creation);
		return signer.signData(creation);
	}

	static Blob nonce() { return Blob.createRandom(RANDOM,NONCE_BYTES); }

	static boolean validName(ACell value) {
		return value instanceof AString name && !name.isBlank();
	}

	private static void validateCreation(AHashMap<?,?> creation) {
		if (SocialEvent.time(creation)<0 || !ROOM.equals(creation.get(Keywords.TYPE)) || creation.containsKey(ROOM)
				|| !(creation.get(SocialEvent.AUTHOR) instanceof AString author) || !DID.isCanonicalBase(author)
				|| !(creation.get(NONCE) instanceof Blob nonce) || nonce.count()!=NONCE_BYTES
				|| (creation.containsKey(Keywords.NAME) && !validName(creation.get(Keywords.NAME)))
				|| (creation.containsKey(SocialEvent.TEXT) && !SocialEvent.validText(creation.get(SocialEvent.TEXT)))
				|| (creation.containsKey(Keywords.SOURCE) && (!(creation.get(Keywords.SOURCE) instanceof AString did)
					|| !DID.isCanonicalBase(did)))) {
			throw new IllegalArgumentException("Invalid room opening event");
		}
	}

	/**
	 * @param genesis The expected signed creation record. Creation confers no writer rights.
	 * @param writers Checks actor and signing key against the application's
	 * immutable authority view. Must be safe for concurrent use and retries.
	 */
	public RoomLattice(SignedData<?> genesis,BiPredicate<AString,AccountKey> writers) {
		this(genesis,DIDKeyAuthorizer.CONVEX,writers);
	}

	/** Use an authenticated authority snapshot for an explicit creator, independently of post writers. */
	public RoomLattice(SignedData<?> genesis,DIDKeyAuthorizer creators,BiPredicate<AString,AccountKey> writers) {
		if (genesis==null || !(genesis.getValue() instanceof AHashMap<?,?> creation)) {
			throw new IllegalArgumentException("Expected a signed room opening event");
		}
		validateCreation(creation);
		this.roomID=SignedSocialEvent.verifiedKey(genesis,creators);
		if (roomID==null) throw new IllegalArgumentException("Invalid or unauthorised room opening event");
		this.genesis=genesis;
		this.initialName=(AString)creation.get(Keywords.NAME);
		this.creatorDID=(AString)creation.get(SocialEvent.AUTHOR);
		this.sourceDID=(AString)creation.get(Keywords.SOURCE);
		this.writers=Objects.requireNonNull(writers)::test;
		this.empty=Maps.of(Keywords.GENESIS,genesis,Keywords.METADATA,Maps.empty(),EVENTS,Index.none());
	}

	public SignedData<?> genesis() { return genesis; }
	public AString initialName() { return initialName; }
	public AString creatorDID() { return creatorDID; }
	public AString sourceDID() { return sourceDID; }
	public Blob roomID() { return roomID; }

	@Override public AHashMap<Keyword,ACell> zero() { return empty; }

	@Override public boolean checkForeign(AHashMap<Keyword,ACell> value) {
		// Untrusted metadata is never imported by ordinary delivery.
		return value!=null && genesis.equals(value.get(Keywords.GENESIS)) && value.get(EVENTS) instanceof Index<?,?>;
	}

	/** A local cursor cannot silently change rooms, even when both have no posts. */
	AHashMap<Keyword,ACell> local(AHashMap<Keyword,ACell> record) {
		if (record==null) return empty;
		if (!checkForeign(record)) throw new IllegalStateException("Invalid or mismatched room record");
		return record;
	}

	Index<Blob,ACell> entries(AHashMap<Keyword,ACell> record) {
		return RT.ensureIndex(local(record).get(EVENTS));
	}

	@Override public AHashMap<Keyword,ACell> merge(AHashMap<Keyword,ACell> own,AHashMap<Keyword,ACell> other) {
		if (!checkForeign(other)) return own;
		var held=entries(own);
		Index<Blob,ACell> incoming=RT.ensureIndex(other.get(EVENTS));
		var merged=events.merge(held,incoming);
		// A rejected page or single post must not initialise an absent room.
		if (own==null && !incoming.isEmpty() && merged.isEmpty()) return null;
		return (own==null?empty:own).assoc(EVENTS,merged);
	}

	@SuppressWarnings("unchecked")
	@Override public <T extends ACell> ALattice<T> path(ACell key) {
		return EVENTS.equals(key)?(ALattice<T>)events:null;
	}

	private final class Events extends AUnionLattice<Blob,ACell,Index<Blob,ACell>> {
		@Override public Index<Blob,ACell> zero() { return Index.none(); }
		@Override public boolean checkForeign(Index<Blob,ACell> value) { return value!=null; }

		@SuppressWarnings("unchecked")
		@Override public <T extends ACell> ALattice<T> path(ACell key) {
			return (ALattice<T>)eventRule(key);
		}
	}

	private AValueLattice<ACell> eventRule(ACell key) {
		if (!SignedSocialEvent.validID(key)) return null;
		return new AValueLattice<>() {
			@Override public ACell zero() { return null; }

			@Override public boolean checkForeign(ACell value) {
				return value instanceof SignedData<?> signed && linked(signed)
					&& SignedSocialEvent.accepts((Blob)key,signed,writers);
			}

			@Override public ACell merge(ACell own,ACell other) {
				return own==null && checkForeign(other)?other:own;
			}
		};
	}

	/** Apply the same admission checks when the caller has no index key yet. */
	Blob verifiedKey(SignedData<?> event) {
		return event!=null && linked(event)?SignedSocialEvent.verifiedKey(event,writers):null;
	}

	private boolean linked(SignedData<?> event) {
		if (!(event.getValue() instanceof AHashMap<?,?> fields)) return false;
		return roomID.equals(fields.get(ROOM)) && !ROOM.equals(fields.get(Keywords.TYPE))
			&& validActor(fields.get(SocialEvent.AUTHOR))
			&& (!fields.containsKey(REPLY_TO) || SignedSocialEvent.validID(fields.get(REPLY_TO)))
			&& (!fields.containsKey(SocialEvent.TEXT) || SocialEvent.POST.equals(fields.get(Keywords.TYPE))
				|| SocialEvent.validText(fields.get(SocialEvent.TEXT)));
	}

	static boolean isPost(ACell value) {
		return SocialEvent.POST.equals(((AHashMap<?,?>)((SignedData<?>)value).getValue()).get(Keywords.TYPE));
	}

	/** Only authored text posts enter the chat projection. */
	static Room.Post read(Blob id,ACell value) {
		if (!isPost(value)) return null;
		var signed=(SignedData<?>)value;
		var fields=(AHashMap<?,?>)signed.getValue();
		return new Room.Post(id,(AString)fields.get(SocialEvent.AUTHOR),signed.getAccountKey(),SocialEvent.time(fields),
			(AString)fields.get(SocialEvent.TEXT),(Blob)fields.get(REPLY_TO));
	}

	static boolean validActor(ACell value) {
		return value instanceof AString actor && actor.count()<=1024 && !actor.isBlank();
	}
}
