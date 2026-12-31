package convex.social;

import java.util.Objects;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.SignedData;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.ALatticeComponent;
import convex.lattice.MergeConflictException;
import convex.lattice.TransactionalComponent;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.ImmutableCursor;
import convex.lattice.cursor.ProjectionCursor;
import convex.lattice.cursor.ReadOnlyCursorException;

/**
 * Experimental CAD057 component for one immutable signed event. A collection
 * can bind a slot to an expected key before the event itself arrives. The
 * application supplies an authenticated, immutable view of DID bindings.
 * Collection membership and interpretation of event types belong to callers.
 */
public final class SignedSocialEvent extends ALatticeComponent<SignedData<?>>
		implements TransactionalComponent<SignedData<?>,SignedSocialEvent> {
	private static final int TIME_BYTES=6;
	private static final int HASH_BYTES=16;
	public static final int ID_BYTES=TIME_BYTES+HASH_BYTES+Short.BYTES;

	private final Blob key;
	private final DIDKeyAuthorizer authority;

	/** Bind an empty or previously admitted index entry. Use merge for untrusted input. */
	public SignedSocialEvent(AForkableCursor<SignedData<?>> cursor,Blob indexKey,DIDKeyAuthorizer authority) {
		super(cursor);
		if (!validID(indexKey)) throw new IllegalArgumentException("Invalid event ID");
		var held=cursor.getOrDefault(null);
		if (held!=null && (!(held.getValue() instanceof AHashMap<?,?> map) || !matches(indexKey,held,map))) {
			throw new IllegalArgumentException("Event does not match its index key");
		}
		this.key=indexKey;
		this.authority=Objects.requireNonNull(authority);
	}

	/** Sign a simple post as the key's own DID, with a timestamp in epoch milliseconds. */
	public static SignedSocialEvent post(AKeyPair signer,long timestamp,String text) {
		var fields=SocialEvent.post(DID.forKey(signer.getAccountKey()),timestamp,text);
		return fromSigned(signer.signData(fields),DIDKeyAuthorizer.CONVEX);
	}

	/** Verify a signed event and derive its index key without consulting a collection. */
	public static SignedSocialEvent fromSigned(SignedData<?> signed,DIDKeyAuthorizer authority) {
		var key=verifiedKey(signed,Objects.requireNonNull(authority));
		if (key==null) throw new IllegalArgumentException("Invalid or unauthorised social event");
		return new SignedSocialEvent(Cursors.immutable(signed),key,authority);
	}

	/** The chronological ID, also available for an empty slot awaiting this event. */
	public Blob indexKey() { return key; }

	/** A live read-only view of the signed fields. Fork it to prepare a separate event. */
	public SocialEvent event() {
		if (storage instanceof ImmutableCursor<?>) return new SocialEvent(Cursors.immutable(fields()));
		var view=ProjectionCursor.create(storage,SignedSocialEvent::payload,(current,next) -> {
			throw new ReadOnlyCursorException();
		});
		return new SocialEvent(view.readOnly());
	}

	/** The signed map, or null if the event has not arrived. */
	public AHashMap<ACell,ACell> fields() {
		return payload(storage.getOrDefault(null));
	}

	private static AHashMap<ACell,ACell> payload(SignedData<?> event) {
		return event==null?null:RT.ensureHashMap(event.getValue());
	}

	/** Compute the chronological key directly, returning null if the event fails admission. */
	public static Blob verifiedKey(SignedData<?> signed,DIDKeyAuthorizer authority) {
		if (signed==null || !(signed.getValue() instanceof AHashMap<?,?> fields)) return null;
		long time=SocialEvent.time(fields);
		if (time<0 || !verify(signed,fields,authority)) return null;
		return key(signed,time);
	}

	/** Check the shape of a reference even when its target has not arrived. */
	public static boolean validID(ACell id) {
		return id instanceof Blob key && key.count()==ID_BYTES && key.shortAt(ID_BYTES-2)==0;
	}

	/** Display label from the hash prefix. Always use the full ID for lookup or confirmation. */
	public static String shortID(Blob id) {
		if (!validID(id)) throw new IllegalArgumentException("Invalid event ID");
		return id.slice(TIME_BYTES,TIME_BYTES+6).toHexString();
	}

	/** Bulk admission at a known key without creating a component or another key blob. */
	public static boolean accepts(Blob key,SignedData<?> signed,DIDKeyAuthorizer authority) {
		if (!validID(key) || signed==null || !(signed.getValue() instanceof AHashMap<?,?> fields)) return false;
		return matches(key,signed,fields) && verify(signed,fields,authority);
	}

	private static boolean matches(Blob key,SignedData<?> signed,AHashMap<?,?> fields) {
		if (SocialEvent.time(fields)!=(key.longAt(0)>>>16)) return false;
		var hash=signed.getHash();
		return hash.longAt(0)==key.longAt(TIME_BYTES) && hash.longAt(8)==key.longAt(TIME_BYTES+8);
	}

	private static boolean verify(SignedData<?> signed,AHashMap<?,?> fields,DIDKeyAuthorizer authority) {
		return SocialEvent.validContent(fields) && signed.checkSignature()
			&& authority.safeAuthorises((AString)fields.get(SocialEvent.AUTHOR),signed.getAccountKey());
	}

	/** Fast path for previously admitted events. No signature or DID checks. */
	public static Blob indexKey(SignedData<?> signed) {
		var fields=(AHashMap<?,?>)signed.getValue();
		long time=SocialEvent.time(fields);
		if (time<0) throw new IllegalArgumentException("Invalid event timestamp");
		return key(signed,time);
	}

	private static Blob key(SignedData<?> signed,long time) {
		// Leave the last two bytes zero until a classification rule is defined.
		byte[] bytes=new byte[ID_BYTES];
		Utils.writeShort(bytes,0,(short)(time>>>32));
		Utils.writeInt(bytes,2,(int)time);
		var hash=signed.getHash();
		System.arraycopy(hash.getInternalArray(),hash.getInternalOffset(),bytes,TIME_BYTES,HASH_BYTES);
		return Blob.wrap(bytes);
	}

	@Override public SignedSocialEvent rebind(AForkableCursor<SignedData<?>> cursor) {
		return new SignedSocialEvent(cursor,key,authority);
	}

	@Override public SignedSocialEvent snapshot() { return rebind(storage.snapshot()); }
	@Override public SignedSocialEvent fork() { return rebind(storage.fork()); }
	@Override public Watcher<SignedSocialEvent> getWatcher() { return Watcher.create(storage,this::rebind); }

	/** Fill this slot once. Invalid input, mismatched keys and replays leave it untouched. */
	@Override public SignedData<?> merge(ACell incoming) {
		var held=storage.getOrDefault(null);
		if (held!=null || !(incoming instanceof SignedData<?> signed) || !accepts(key,signed,authority)) return held;
		return storage.updateAndGet(current -> current==null?signed:current);
	}

	/** Concurrent fills must agree on the complete signed value, even for equal short IDs. */
	@Override protected SignedData<?> reconcile(SignedData<?> own,SignedData<?> other) {
		if (!Utils.equals(own,other)) throw new MergeConflictException("Conflicting signed events for one ID");
		return other;
	}
}
