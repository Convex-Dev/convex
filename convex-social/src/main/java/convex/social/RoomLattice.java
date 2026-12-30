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
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.impl.LongBlob;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.ALattice;
import convex.lattice.generic.AUnionLattice;
import convex.lattice.generic.AValueLattice;

/**
 * A room record with a signed genesis, locally managed metadata and signed posts.
 * Each post key binds the author's time and the hash of the complete
 * envelope. Anyone holding two replicas can
 * combine them without signing. The embedding supplies the rule for which
 * keys may speak for which actors in this room.
 */
public final class RoomLattice extends ALattice<AHashMap<Keyword,ACell>> {
	public static final Keyword POSTS=Keyword.intern("posts");
	public static final Keyword CREATOR=Keyword.intern("creator");
	public static final Keyword NONCE=Keyword.intern("nonce");
	private static final AString CREATION=Strings.intern("convex-social-room-create-v1");
	private static final AString CONTEXT=Strings.intern("convex-social-room-post-v1");
	private static final int NONCE_BYTES=16;
	static final int ROOM_ID_BYTES=16;
	private static final SecureRandom RANDOM=new SecureRandom();
	private static final int POST_ID_BYTES=Long.BYTES+Hash.LENGTH;

	private final SignedData<?> genesis;
	private final AString initialName;
	private final AString creatorDID;
	private final AString sourceDID;
	private final Blob roomID;
	private final BiPredicate<AString,AccountKey> writers;
	private final AHashMap<Keyword,ACell> empty;
	private final Posts posts=new Posts();

	/** Create an unnamed conversation. */
	public static SignedData<AHashMap<Keyword,ACell>> createGenesis(AKeyPair creator) {
		return createGenesis(creator,null,null,null);
	}

	/** Create once per named conversation. Share the signed result with every replica. */
	public static SignedData<AHashMap<Keyword,ACell>> createGenesis(AKeyPair creator,String initialName) {
		return createGenesis(creator,initialName,null,null);
	}

	/**
	 * Sign a fresh creation map. Null omits an optional field. The creator defaults
	 * to the signing key's DID. A source names a suggested authority for metadata.
	 */
	public static SignedData<AHashMap<Keyword,ACell>> createGenesis(AKeyPair signer,String initialName,
			AString creatorDID,AString sourceDID) {
		AHashMap<Keyword,ACell> creation=Maps.of(Keywords.TYPE,CREATION,NONCE,Blob.createRandom(RANDOM,NONCE_BYTES));
		if (initialName!=null) creation=creation.assoc(Keywords.NAME,Strings.create(initialName));
		if (creatorDID!=null) creation=creation.assoc(CREATOR,creatorDID);
		if (sourceDID!=null) creation=creation.assoc(Keywords.SOURCE,sourceDID);
		validateCreation(creation);
		return signer.signData(creation);
	}

	static boolean validName(ACell value) {
		return value instanceof AString name && !name.isBlank();
	}

	private static void validateCreation(AHashMap<?,?> creation) {
		if (!CREATION.equals(creation.get(Keywords.TYPE)) || !(creation.get(NONCE) instanceof Blob nonce)
				|| nonce.count()!=NONCE_BYTES || (creation.containsKey(Keywords.NAME) && !validName(creation.get(Keywords.NAME)))) {
			throw new IllegalArgumentException("Invalid room creation");
		}
		for (Keyword field:new Keyword[]{CREATOR,Keywords.SOURCE}) {
			if (creation.containsKey(field) && (!(creation.get(field) instanceof AString did) || !DID.isCanonicalBase(did))) {
				throw new IllegalArgumentException("Invalid room DID for "+field);
			}
		}
	}

	private static AHashMap<?,?> creationFields(ACell payload) {
		if (payload instanceof AHashMap<?,?> map) return map;
		// Read earlier vector records without rewriting the signed value or its ID.
		if (payload instanceof AVector<?> v && (v.count()==2 || v.count()==3)) {
			AHashMap<Keyword,ACell> fields=Maps.of(Keywords.TYPE,v.get(0),NONCE,v.get(1));
			return v.count()==3?fields.assoc(Keywords.NAME,v.get(2)):fields;
		}
		throw new IllegalArgumentException("Invalid room creation payload");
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
		if (genesis==null || genesis.getAccountKey()==null || !genesis.checkSignature()) {
			throw new IllegalArgumentException("Invalid room genesis");
		}
		var creation=creationFields(genesis.getValue());
		validateCreation(creation);
		var creator=(AString)creation.get(CREATOR);
		if (creator!=null && !creators.safeAuthorises(creator,genesis.getAccountKey())) {
			throw new IllegalArgumentException("Unauthorised room creator");
		}
		this.genesis=genesis;
		this.initialName=(AString)creation.get(Keywords.NAME);
		this.creatorDID=creator==null?DID.forKey(genesis.getAccountKey()):creator;
		this.sourceDID=(AString)creation.get(Keywords.SOURCE);
		// Take the suffix of the verified Ed25519 signature in wire order.
		var signature=genesis.getSignature();
		this.roomID=signature.slice(signature.count()-ROOM_ID_BYTES,signature.count());
		this.writers=Objects.requireNonNull(writers);
		this.empty=Maps.of(Keywords.GENESIS,genesis,Keywords.METADATA,Maps.empty(),POSTS,Index.none());
	}

	public SignedData<?> genesis() { return genesis; }
	public AString initialName() { return initialName; }
	public AString creatorDID() { return creatorDID; }
	public AString sourceDID() { return sourceDID; }
	public Blob roomID() { return roomID; }

	static Blob postID(long time,SignedData<?> signed) {
		return LongBlob.create(time).append(signed.getHash()).toFlatBlob();
	}

	static boolean validID(ACell id) {
		return id instanceof Blob b && b.count()==POST_ID_BYTES && b.longAt(0)>=0;
	}

	@Override public AHashMap<Keyword,ACell> zero() { return empty; }

	@Override public boolean checkForeign(AHashMap<Keyword,ACell> value) {
		// Untrusted metadata is never imported by ordinary delivery.
		return value!=null && genesis.equals(value.get(Keywords.GENESIS)) && value.get(POSTS) instanceof Index<?,?>;
	}

	/** A local cursor cannot silently change rooms, even when both have no posts. */
	AHashMap<Keyword,ACell> local(AHashMap<Keyword,ACell> record) {
		if (record==null) return empty;
		if (!checkForeign(record)) throw new IllegalStateException("Invalid or mismatched room record");
		return record;
	}

	Index<Blob,ACell> entries(AHashMap<Keyword,ACell> record) {
		return RT.ensureIndex(local(record).get(POSTS));
	}

	@Override public AHashMap<Keyword,ACell> merge(AHashMap<Keyword,ACell> own,AHashMap<Keyword,ACell> other) {
		if (!checkForeign(other)) return own;
		var held=entries(own);
		Index<Blob,ACell> incoming=RT.ensureIndex(other.get(POSTS));
		var merged=posts.merge(held,incoming);
		// A rejected page or single post must not initialise an absent room.
		if (own==null && !incoming.isEmpty() && merged.isEmpty()) return null;
		return (own==null?empty:own).assoc(POSTS,merged);
	}

	@SuppressWarnings("unchecked")
	@Override public <T extends ACell> ALattice<T> path(ACell key) {
		return POSTS.equals(key)?(ALattice<T>)posts:null;
	}

	private final class Posts extends AUnionLattice<Blob,ACell,Index<Blob,ACell>> {
		@Override public Index<Blob,ACell> zero() { return Index.none(); }
		@Override public boolean checkForeign(Index<Blob,ACell> value) { return value!=null; }

		@SuppressWarnings("unchecked")
		@Override public <T extends ACell> ALattice<T> path(ACell key) {
			return (ALattice<T>)postRule(key);
		}
	}

	AValueLattice<ACell> postRule(ACell key) {
		if (!validID(key)) return null;
		return new AValueLattice<>() {
			@Override public ACell zero() { return null; }

			@Override public boolean checkForeign(ACell value) {
				if (!(value instanceof SignedData<?> signed) || signed.getAccountKey()==null) return false;
				if (!(signed.getValue() instanceof AVector<?> post) || !validPayload(post)) return false;
				long time=((AInteger)post.get(3)).longValue();
				return key.equals(postID(time,signed)) && signed.checkSignature()
						&& writers.test((AString)post.get(2),signed.getAccountKey());
			}

			@Override public ACell merge(ACell own,ACell other) {
				return own==null && checkForeign(other)?other:own;
			}
		};
	}

	AVector<ACell> payload(AString actor,long time,String text,Blob replyTo) {
		AVector<ACell> post=Vectors.create(CONTEXT,roomID,actor,CVMLong.create(time),
			Blob.createRandom(RANDOM,NONCE_BYTES),Strings.create(text),replyTo);
		if (!validPayload(post)) throw new IllegalArgumentException("Invalid room post");
		return post;
	}

	/** Decode an entry that has already passed admission. */
	static Room.Post read(Blob id,ACell value) {
		var signed=(SignedData<?>)value;
		var post=(AVector<?>)signed.getValue();
		return new Room.Post(id,(AString)post.get(2),signed.getAccountKey(),id.longAt(0),
			(AString)post.get(5),(Blob)post.get(6));
	}

	static boolean validActor(ACell value) {
		return value instanceof AString actor && actor.count()<=1024 && !actor.isBlank();
	}

	// [context room actor timestamp nonce text reply-to]. Replies may arrive first.
	private boolean validPayload(AVector<?> post) {
		return post.count()==7 && CONTEXT.equals(post.get(0)) && roomID.equals(post.get(1))
				&& validActor(post.get(2))
				&& AInteger.isLong(post.get(3)) && ((AInteger)post.get(3)).longValue()>=0
				&& post.get(4) instanceof Blob nonce && nonce.count()==NONCE_BYTES
				&& post.get(5) instanceof AString text && text.count()<=Room.MAX_TEXT_BYTES && !text.isBlank()
				&& (post.get(6)==null || validID(post.get(6)));
	}
}
