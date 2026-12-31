package convex.social;

import java.security.SecureRandom;
import java.util.Objects;
import java.util.function.Function;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.util.Utils;
import convex.lattice.MapComponent;
import convex.lattice.MergeConflictException;
import convex.lattice.PayloadMerge;
import convex.lattice.SignedWrapper;
import convex.lattice.TransactionalComponent;
import convex.lattice.Watcher;
import convex.lattice.cursor.ACursor;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Root;
import convex.lattice.generic.SignedLattice;

/**
 * Editable unsigned fields of one experimental CAD057 event. A draft can be
 * incomplete until signed. Only a {@link SignedSocialEvent} has an index ID.
 */
public final class SocialEvent extends MapComponent<ACell,ACell>
		implements TransactionalComponent<AHashMap<ACell,ACell>,SocialEvent> {
	public static final int MAX_TEXT_BYTES=32*1024;
	public static final Keyword AUTHOR=Keyword.intern("author");
	public static final Keyword TS=Keyword.intern("ts");
	public static final Keyword REPOST=Keyword.intern("repost");
	public static final Keyword POST=Keyword.intern("post");
	public static final Keyword TEXT=Keyword.intern("text");
	public static final Keyword REPLY_TO=Keyword.intern("reply-to");
	public static final Keyword REPLY_DID=Keyword.intern("reply-did");
	public static final Keyword NONCE=Keyword.intern("nonce");
	static final int NONCE_BYTES=16;
	private static final SecureRandom RANDOM=new SecureRandom();

	static Blob nonce() { return Blob.createRandom(RANDOM,NONCE_BYTES); }

	public SocialEvent(AForkableCursor<AHashMap<ACell,ACell>> cursor) {
		super(cursor);
	}

	/** Create the unsigned map directly, without a cursor or signer. */
	public static AHashMap<ACell,ACell> post(AString author,long timestamp,String text) {
		return Maps.of(Keywords.TYPE,POST,AUTHOR,author,TS,timestamp,TEXT,text);
	}

	/** An editable local post. No signing key is retained. */
	public static SocialEvent draft(AString author,long timestamp,String text) {
		return new SocialEvent(new Root<>(post(author,timestamp,text)));
	}

	/** Edit a private draft over a signed staging slot. Never use an indexed event as the destination. */
	public static SignedWrapper<AHashMap<ACell,ACell>,SocialEvent> draft(
			ACursor<SignedData<AHashMap<ACell,ACell>>> destination,AString author,DIDKeyAuthorizer authority,
			Function<AHashMap<ACell,ACell>,SignedData<AHashMap<ACell,ACell>>> signer) {
		if (!DID.isCanonicalBase(author)) throw new IllegalArgumentException("Invalid event author");
		PayloadMerge<AHashMap<ACell,ACell>> payload=PayloadMerge.of(
			m -> valid(m) && author.equals(m.get(AUTHOR)),(held,incoming) -> held==null?incoming:held);
		var rule=SignedLattice.create(payload).withOwner(author,authority::verifiesOwner);
		return new SignedWrapper<>(rule,destination,signer,SocialEvent::new);
	}

	public void setText(String text) { put(TEXT,Strings.create(Objects.requireNonNull(text))); }
	public void setTimestamp(long timestamp) { put(TS,CVMLong.create(timestamp)); }

	/** Sign a snapshot. Further edits to this draft cannot change the returned event. */
	public SignedSocialEvent sign(AKeyPair signer) {
		return sign(signer,DIDKeyAuthorizer.CONVEX);
	}

	/** Sign for an author whose DID is resolved by the supplied authority. */
	public SignedSocialEvent sign(AKeyPair signer,DIDKeyAuthorizer authority) {
		var fields=get();
		if (!valid(fields)) throw new IllegalArgumentException("Invalid social event");
		return SignedSocialEvent.fromSigned(signer.signData(fields),authority);
	}

	static long time(AHashMap<?,?> fields) {
		var value=fields.get(TS);
		if (!AInteger.isLong(value)) return -1;
		long time=((AInteger)value).longValue();
		return time>=0 && time<=0xffff_ffff_ffffL?time:-1;
	}

	static boolean valid(AHashMap<?,?> fields) {
		return fields!=null && time(fields)>=0 && validContent(fields);
	}

	static boolean validContent(AHashMap<?,?> fields) {
		if (!(fields.get(Keywords.TYPE) instanceof Keyword type) || !(fields.get(AUTHOR) instanceof AString)) return false;
		if (POST.equals(type)) return validText(fields.get(TEXT));
		if (REPOST.equals(type)) return SignedSocialEvent.validID(fields.get(Keywords.TARGET));
		return true;
	}

	static boolean validText(ACell value) {
		return value instanceof AString text && text.count()<=MAX_TEXT_BYTES && !text.isBlank();
	}

	@Override public SocialEvent rebind(AForkableCursor<AHashMap<ACell,ACell>> cursor) { return new SocialEvent(cursor); }
	@Override public SocialEvent snapshot() { return rebind(storage.snapshot()); }
	@Override public SocialEvent fork() { return rebind(storage.fork()); }
	@Override public Watcher<SocialEvent> getWatcher() { return Watcher.create(storage,this::rebind); }

	@Override protected AHashMap<ACell,ACell> reconcile(AHashMap<ACell,ACell> base,
			AHashMap<ACell,ACell> own,AHashMap<ACell,ACell> other) {
		if (Utils.equals(own,base)) return other;
		if (Utils.equals(other,base)) return own;
		return reconcileEntries(base,own,other,(was,mine,theirs) -> {
			if (!Utils.equals(mine,theirs)) throw new MergeConflictException("Conflicting edits to an event field");
			return theirs;
		});
	}
}
