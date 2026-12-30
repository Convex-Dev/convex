package convex.social;

import java.security.SecureRandom;
import java.util.Objects;
import java.util.function.BiPredicate;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.impl.LongBlob;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.lattice.ALattice;
import convex.lattice.generic.AUnionLattice;
import convex.lattice.generic.AValueLattice;

/**
 * One room's union of independently signed posts. Each key binds the author's
 * time and the hash of the complete envelope. Anyone holding two replicas can
 * combine them without signing. The embedding supplies the rule for which
 * keys may speak for which actors in this room.
 */
public final class RoomLattice extends AUnionLattice<Blob,ACell,Index<Blob,ACell>> {
	private static final AString CONTEXT=Strings.intern("convex-social-room-post-v1");
	private static final int NONCE_BYTES=16;
	private static final SecureRandom RANDOM=new SecureRandom();
	private static final int ID_BYTES=Long.BYTES+Hash.LENGTH;

	private final Blob roomID;
	private final BiPredicate<AString,AccountKey> writers;

	/** A fresh room identifier, independent of names and hosting nodes. */
	public static Blob newID() {
		return Blob.createRandom(RANDOM,Hash.LENGTH);
	}

	/**
	 * @param roomID A stable 32-byte identifier shared by all replicas
	 * @param writers Checks actor and signing key against the application's
	 * immutable authority view. Must be safe for concurrent use and retries.
	 */
	public RoomLattice(Blob roomID,BiPredicate<AString,AccountKey> writers) {
		if (roomID==null || roomID.count()!=Hash.LENGTH) throw new IllegalArgumentException("Expected a 32-byte room ID");
		this.roomID=roomID;
		this.writers=Objects.requireNonNull(writers);
	}

	public Blob roomID() { return roomID; }

	static Blob postID(long time,SignedData<?> signed) {
		return LongBlob.create(time).append(signed.getHash()).toFlatBlob();
	}

	static boolean validID(ACell id) {
		return id instanceof Blob b && b.count()==ID_BYTES && b.longAt(0)>=0;
	}

	@Override public Index<Blob,ACell> zero() { return Index.none(); }

	@Override public boolean checkForeign(Index<Blob,ACell> value) { return value!=null; }

	@SuppressWarnings("unchecked")
	@Override public <T extends ACell> ALattice<T> path(ACell key) {
		if (!validID(key)) return null;
		return (ALattice<T>)new AValueLattice<ACell>() {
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

	// [context room actor timestamp nonce text reply-to]. Replies may arrive first.
	private boolean validPayload(AVector<?> post) {
		return post.count()==7 && CONTEXT.equals(post.get(0)) && roomID.equals(post.get(1))
				&& post.get(2) instanceof AString actor && actor.count()<=1024 && !actor.isBlank()
				&& AInteger.isLong(post.get(3)) && ((AInteger)post.get(3)).longValue()>=0
				&& post.get(4) instanceof Blob nonce && nonce.count()==NONCE_BYTES
				&& post.get(5) instanceof AString text && text.count()<=Room.MAX_TEXT_BYTES && !text.isBlank()
				&& (post.get(6)==null || validID(post.get(6)));
	}
}
