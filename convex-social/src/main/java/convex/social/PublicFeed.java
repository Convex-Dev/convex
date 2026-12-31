package convex.social;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.LongSupplier;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.SignedData;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.ALatticeComponent;
import convex.lattice.MergeConflictException;
import convex.lattice.TransactionalComponent;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Root;

/**
 * Experimental complete public selection of one DID. The outer signature
 * attests to membership at a publication time. Each event retains its author's
 * signature. Only a newer complete declaration replaces a replica's selection.
 */
public final class PublicFeed extends ALatticeComponent<SignedData<AHashMap<Keyword,ACell>>> {
	private final AString owner;
	private final DIDKeyAuthorizer authority;
	private final Function<AHashMap<Keyword,ACell>,SignedData<AHashMap<Keyword,ACell>>> signer;
	private final LongSupplier clock;
	private final Declaration rule;
	private final Selection events;

	/** A new local publisher. Nothing is declared until the first publication. */
	public static PublicFeed create(AKeyPair publisher) {
		return new PublicFeed(new Root<>(),DID.forKey(publisher.getAccountKey()),DIDKeyAuthorizer.CONVEX,
			publisher::signData,System::currentTimeMillis);
	}

	/** Accept direct and hosted authors under the same policy as a local publisher. */
	public static PublicFeed replica(AString owner) {
		return replica(owner,DIDKeyAuthorizer.CONVEX);
	}

	/** A replica can receive and relay complete signed declarations without an owner key. */
	public static PublicFeed replica(AString owner,DIDKeyAuthorizer authority) {
		return new PublicFeed(new Root<>(),owner,authority,null,System::currentTimeMillis);
	}

	/** Bind trusted storage for this owner. Pass a null signer for a replica. */
	public PublicFeed(AForkableCursor<SignedData<AHashMap<Keyword,ACell>>> cursor,AString owner,
			DIDKeyAuthorizer authority,Function<AHashMap<Keyword,ACell>,SignedData<AHashMap<Keyword,ACell>>> signer,
			LongSupplier clock) {
		super(cursor);
		if (!Social.isOwnerDID(owner)) throw new IllegalArgumentException("Invalid feed owner DID");
		this.owner=owner;
		this.authority=Objects.requireNonNull(authority);
		this.signer=signer;
		this.clock=Objects.requireNonNull(clock);
		rule=new Declaration(Declaration.Kind.FEED,owner,authority);
		events=new Selection(rule.edit(cursor,signer,clock),authority);
	}

	public AString ownerDID() { return owner; }

	/** Live index. Use events().execute(...) or events().fork() to batch edits before signing. */
	public Selection events() { return events; }

	/** Publication time in epoch milliseconds, or -1 before any declaration. */
	public long timestamp() {
		var held=storage.getOrDefault(null);
		return held==null?-1:Declaration.time(held.getValue());
	}

	/** Author a fresh event, then include it in this owner's declaration. */
	public Blob post(String text) { return publish(text,null,null); }

	public Blob reply(String text,Blob parent,AString author) {
		if (!SignedSocialEvent.validID(parent) || !Social.isOwnerDID(author)) throw new IllegalArgumentException("Invalid reply");
		return publish(text,parent,author);
	}

	private Blob publish(String text,Blob parent,AString author) {
		if (signer==null) throw new IllegalStateException("No social signer");
		AHashMap<Keyword,ACell> fields=RT.ensureHashMap(SocialEvent.post(owner,clock.getAsLong(),text));
		fields=fields.assoc(SocialEvent.NONCE,SocialEvent.nonce());
		if (parent!=null) fields=fields.assoc(SocialEvent.REPLY_TO,parent).assoc(SocialEvent.REPLY_DID,author);
		if (!SocialEvent.valid(fields)) throw new IllegalArgumentException("Invalid post");
		var signed=signer.apply(fields);
		if (signed==null) throw new IllegalStateException("No authorised event signer");
		if (!fields.equals(signed.getValue())) throw new IllegalArgumentException("Signer changed the requested event");
		return events.include(signed);
	}

	public long count() { return events.count(); }
	public AHashMap<Keyword,ACell> getPost(Blob id) {
		var event=events.get(id);
		return event==null?null:RT.ensureHashMap(event.getValue());
	}

	/** Install the original envelope intact. Rejecting one bad event rejects the whole declaration. */
	@Override @SuppressWarnings("unchecked")
	public SignedData<AHashMap<Keyword,ACell>> merge(ACell incoming) {
		var held=storage.getOrDefault(null);
		var accepted=rule.merge(held,incoming);
		if (accepted==held) return held;
		var next=(SignedData<AHashMap<Keyword,ACell>>)accepted;
		// Validated independently of the final selection. A concurrent publication
		// can make this declaration stale while we check its incoming events.
		return storage.updateAndGet(current -> newer(current,next));
	}

	/** Delivery to a child path cannot establish the owner's complete declaration. */
	@Override protected SignedData<AHashMap<Keyword,ACell>> mergeAtPath(ACell value,ACell... path) {
		return storage.getOrDefault(null);
	}

	private static SignedData<AHashMap<Keyword,ACell>> newer(SignedData<AHashMap<Keyword,ACell>> held,
			SignedData<AHashMap<Keyword,ACell>> candidate) {
		return held==null || (candidate!=null && Declaration.time(candidate.getValue())>Declaration.time(held.getValue()))?candidate:held;
	}

	/** Concurrent complete declarations are indivisible. Only unsigned selections can combine edits. */
	@Override protected SignedData<AHashMap<Keyword,ACell>> reconcile(SignedData<AHashMap<Keyword,ACell>> own,
			SignedData<AHashMap<Keyword,ACell>> other) {
		return newer(other,own);
	}

	static boolean validChanges(ACell held,ACell next,DIDKeyAuthorizer authority) {
		Index<ABlobLike<?>,ACell> before=held==null?Index.none():RT.ensureIndex(held);
		Index<ABlobLike<?>,ACell> after=RT.ensureIndex(next);
		// Previously admitted branches already carry verified evidence. Removals
		// need only the owner's signature, even after an author rotates keys.
		try {
			before.visitDifferences(after,(old,entry) -> {
				if (entry==null) return;
				if (!(entry.getKey() instanceof Blob key) || !(entry.getValue() instanceof SignedData<?> signed)
						|| !SignedSocialEvent.accepts(key,signed,authority)) throw new InvalidEntry();
			});
			return true;
		} catch (InvalidEntry invalid) {
			return false;
		}
	}

	/** Stop the difference walk at the first rejected entry, without catching store failures. */
	private static final class InvalidEntry extends RuntimeException {
		private static final long serialVersionUID=1L;
		InvalidEntry() { super(null,null,false,false); }
	}

	@Override public PublicFeed rebind(AForkableCursor<SignedData<AHashMap<Keyword,ACell>>> cursor) {
		return new PublicFeed(cursor,owner,authority,signer,clock);
	}
	@Override public PublicFeed snapshot() { return rebind(storage.snapshot()); }
	@Override public PublicFeed fork() { return rebind(storage.fork()); }
	@Override public Watcher<PublicFeed> getWatcher() { return Watcher.create(storage,this::rebind); }

	/** An unsigned working selection. Only the parent accepts remote delivery. */
	public static final class Selection extends ALatticeComponent<Index<Blob,SignedData<?>>>
			implements TransactionalComponent<Index<Blob,SignedData<?>>,Selection> {
		private final DIDKeyAuthorizer authority;

		private Selection(AForkableCursor<Index<Blob,SignedData<?>>> cursor,DIDKeyAuthorizer authority) {
			super(cursor);
			this.authority=authority;
		}

		private Index<Blob,SignedData<?>> index() {
			var current=storage.getOrDefault(null);
			return current==null?Index.none():current;
		}

		public long count() { return index().count(); }
		public SignedData<?> get(Blob id) { return index().get(id); }

		/** Latest entries before an exclusive key, in ascending event order. Null starts at the end. */
		public Index<Blob,SignedData<?>> entriesBefore(Blob before,int limit) {
			if (limit<0 || (before!=null && !SignedSocialEvent.validID(before))) {
				throw new IllegalArgumentException("Invalid feed page");
			}
			var all=index();
			long end=before==null?all.count():all.seek(before);
			return all.slice(Math.max(0,end-limit),end);
		}

		/** Include or repost an author's exact event at its original chronological key. */
		public Blob include(SignedData<?> event) {
			var id=SignedSocialEvent.verifiedKey(event,authority);
			if (id==null) throw new IllegalArgumentException("Invalid or unauthorised feed event");
			storage.update(held -> {
				if (held==null) held=Index.none();
				var prior=held.get(id);
				if (prior==null) return held.assoc(id,event);
				if (!prior.equals(event)) throw new MergeConflictException("Conflicting events for one ID");
				return held;
			});
			return id;
		}

		/** Withdraw from this selection. Other collections retain their copies. */
		public void remove(Blob id) { storage.update(held -> held==null?null:held.dissoc(id)); }

		/** Declare an empty public set, including when no feed has been published yet. */
		public void clear() { storage.set(Index.none()); }

		@Override public Selection rebind(AForkableCursor<Index<Blob,SignedData<?>>> cursor) {
			return new Selection(cursor,authority);
		}
		@Override public Selection fork() { return rebind(storage.fork()); }
		@Override public Selection snapshot() { return rebind(storage.snapshot()); }
		@Override public Watcher<Selection> getWatcher() { return Watcher.create(storage,this::rebind); }

		@Override protected Index<Blob,SignedData<?>> reconcile(Index<Blob,SignedData<?>> base,
				Index<Blob,SignedData<?>> own,Index<Blob,SignedData<?>> other) {
			if (Utils.equals(own,base)) return other;
			if (Utils.equals(other,base)) return own;
			return reconcileEntries(base,own,other,(was,mine,theirs) -> {
				if (!Utils.equals(mine,theirs)) throw new MergeConflictException("Conflicting feed entries");
				return theirs;
			});
		}
	}
}
