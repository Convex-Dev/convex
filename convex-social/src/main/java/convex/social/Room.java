package convex.social;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

import convex.auth.did.DID;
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
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.ALatticeComponent;
import convex.lattice.LatticeComponent;
import convex.lattice.MergeConflictException;
import convex.lattice.TransactionalComponent;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;

/**
 * A conversation with a signed creation record, unsigned metadata and
 * individually signed social events. Anyone with a replica can read the whole value.
 * Bind a distinct storage location to each room ID.
 */
public final class Room extends ALatticeComponent<AHashMap<Keyword,ACell>>
		implements TransactionalComponent<AHashMap<Keyword,ACell>,Room> {
	public static final int MAX_TEXT_BYTES=SocialEvent.MAX_TEXT_BYTES;

	/** An authored text post. The actor is the subject of the signer's statement. */
	public record Post(Blob id,AString actor,AccountKey signer,long timestamp,AString text,Blob replyTo) {}

	private final PostCounter counter;
	private final RoomLattice rule;
	private final LongSupplier clock;

	public Room(AForkableCursor<AHashMap<Keyword,ACell>> cursor,RoomLattice rule) {
		this(cursor,rule,System::currentTimeMillis);
	}

	/** Supply an epoch-millisecond clock for new posts. */
	public Room(AForkableCursor<AHashMap<Keyword,ACell>> cursor,RoomLattice rule,LongSupplier clock) {
		this(cursor,rule,clock,new PostCounter());
	}

	Room(AForkableCursor<AHashMap<Keyword,ACell>> cursor,RoomLattice rule,LongSupplier clock,PostCounter counter) {
		super(cursor);
		this.counter=counter;
		this.rule=Objects.requireNonNull(rule);
		this.clock=Objects.requireNonNull(clock);
	}

	@Override public Room rebind(AForkableCursor<AHashMap<Keyword,ACell>> cursor) {
		return new Room(cursor,rule,clock,counter);
	}

	@Override public Room snapshot() { return rebind(storage.snapshot()); }
	@Override public Room fork() { return rebind(storage.fork()); }
	@Override public Watcher<Room> getWatcher() { return Watcher.create(storage,this::rebind); }

	/** The incoming delivery rule, also usable in a composed application root. */
	public RoomLattice getLattice() { return rule; }

	/** Store the room's identity before the first post. Opening a view alone writes nothing. */
	public void initialise() {
		storage.update(rule::local);
	}

	/** Identity of the conversation and the event ID of its opening statement. */
	public Blob roomID() { return rule.roomID(); }

	/** The signed opening event, kept separately from the ordered contributions. */
	public SignedData<?> genesis() { return rule.genesis(); }

	/** Name signed at creation, or null for an unnamed room. */
	public AString initialName() { return rule.initialName(); }

	/** Creator identity, defaulting to the genesis signer's did:key. */
	public AString creatorDID() { return rule.creatorDID(); }

	/** Creator-designated metadata source, or null when none was named. */
	public AString sourceDID() { return rule.sourceDID(); }

	/** The manager's current display name, falling back to the signed initial name. */
	public AString name() {
		var override=metadata().get(Keywords.NAME);
		return override instanceof AString name?name:initialName();
	}

	/** Unsigned application data. Grant write access only to the current manager. */
	public AHashMap<ACell,ACell> metadata() {
		return metadata(storage.getOrDefault(null));
	}

	private AHashMap<ACell,ACell> metadata(AHashMap<Keyword,ACell> record) {
		// Earlier records have no metadata field. ensureHashMap treats nil as empty.
		var map=RT.ensureHashMap(rule.local(record).get(Keywords.METADATA));
		if (map==null) throw new IllegalStateException("Invalid room metadata");
		return map;
	}

	/** Atomic local management edit. The function may run more than once. */
	public void updateMetadata(UnaryOperator<AHashMap<ACell,ACell>> edit) {
		storage.update(held -> {
			var next=edit.apply(metadata(held));
			checkMetadata(next);
			return (held==null?rule.zero():held).assoc(Keywords.METADATA,next);
		});
	}

	private static void checkMetadata(AHashMap<?,?> next) {
		if (next==null || (next.containsKey(Keywords.NAME) && !RoomLattice.validName(next.get(Keywords.NAME)))) {
			throw new IllegalArgumentException("Invalid room metadata or name");
		}
	}

	/**
	 * Replace metadata from a manager snapshot after the application has authorised
	 * its source and freshness. Checks the exact genesis. Imports no posts.
	 */
	public void adoptMetadata(ACell managerRecord) {
		var next=managerMetadata(managerRecord);
		storage.update(held -> rule.local(held).assoc(Keywords.METADATA,next));
	}

	AHashMap<?,?> managerMetadata(ACell managerRecord) {
		if (!(managerRecord instanceof AHashMap<?,?> record) || !rule.genesis().equals(record.get(Keywords.GENESIS))
				|| !(record.get(Keywords.METADATA) instanceof AHashMap<?,?> map)) {
			throw new IllegalArgumentException("Expected metadata for this room");
		}
		checkMetadata(map);
		return map;
	}

	/** Snapshot of the current event index, excluding the opening event. */
	public Index<Blob,ACell> events() {
		return rule.entries(storage.getOrDefault(null));
	}

	/** Publish only the edits since the common base, preserving local retention decisions. */
	@Override protected AHashMap<Keyword,ACell> reconcile(AHashMap<Keyword,ACell> base,
			AHashMap<Keyword,ACell> own,AHashMap<Keyword,ACell> other) {
		var prior=rule.entries(base);
		var draft=rule.entries(own);
		var destination=rule.entries(other);
		if (Utils.equals(own,base)) return other;
		if (Utils.equals(other,base)) return own;
		var merged=reconcileEntries(prior,draft,destination,(was,mine,theirs) -> {
			if (!Utils.equals(mine,theirs)) throw new MergeConflictException("Conflicting events for one ID");
			return theirs;
		});
		var fields=reconcileEntries(metadata(base),metadata(own),metadata(other),(was,mine,theirs) -> {
			if (!Utils.equals(mine,theirs)) throw new MergeConflictException("Concurrent edits to the same room metadata field");
			return theirs;
		});
		return (other==null?rule.zero():other).assoc(RoomLattice.EVENTS,merged).assoc(Keywords.METADATA,fields);
	}

	/** Incorporate a room record with the expected genesis. Deliver pages at the :events path. */
	@Override public AHashMap<Keyword,ACell> merge(ACell incoming) {
		AHashMap<Keyword,ACell> record=RT.ensureHashMap(incoming);
		if (record==null) return storage.getOrDefault(null);
		return storage.updateAndGet(held -> rule.merge(held,record));
	}

	@Override protected AHashMap<Keyword,ACell> mergeAtPath(ACell value,ACell... path) {
		return merge(LatticeComponent.reduce(rule,value,path));
	}

	/** Post as the signing key's own did:key identity. */
	public Blob post(AKeyPair author,String text) {
		return post(DID.forKey(author.getAccountKey()),author::signData,text,null);
	}

	/**
	 * Post as an actor, optionally replying to an earlier post ID. The signer
	 * must cover exactly this payload and be authorised for the actor.
	 * @return Stable post ID for replies, lookup and single-entry delivery
	 */
	public Blob post(AString actor,Function<AHashMap<ACell,ACell>,SignedData<AHashMap<ACell,ACell>>> signer,
			String text,Blob replyTo) {
		var fields=SocialEvent.post(actor,clock.getAsLong(),text);
		if (replyTo!=null) {
			if (!SignedSocialEvent.validID(replyTo)) throw new IllegalArgumentException("Invalid reply target");
			fields=fields.assoc(RoomLattice.REPLY_TO,replyTo);
		}
		return publish(fields,signer);
	}

	/** Share a reference under a new signature. The target can belong to any collection. */
	public Blob repost(AKeyPair author,Blob target) {
		return repost(DID.forKey(author.getAccountKey()),author::signData,target);
	}

	public Blob repost(AString actor,Function<AHashMap<ACell,ACell>,SignedData<AHashMap<ACell,ACell>>> signer,
			Blob target) {
		return publish(Maps.of(Keywords.TYPE,SocialEvent.REPOST,SocialEvent.AUTHOR,actor,
			SocialEvent.TS,clock.getAsLong(),Keywords.TARGET,target),signer);
	}

	private Blob publish(AHashMap<ACell,ACell> fields,
			Function<AHashMap<ACell,ACell>,SignedData<AHashMap<ACell,ACell>>> signer) {
		if (!SocialEvent.valid(fields) || !RoomLattice.validActor(fields.get(SocialEvent.AUTHOR))
				|| !DID.isCanonicalBase((AString)fields.get(SocialEvent.AUTHOR))) {
			throw new IllegalArgumentException("Invalid room event");
		}
		// Distinguish independent sends of identical text within one millisecond.
		var payload=fields.assoc(RoomLattice.ROOM,roomID()).assoc(RoomLattice.NONCE,RoomLattice.nonce());
		var signed=signer.apply(payload);
		if (signed==null || !payload.equals(signed.getValue())) throw new IllegalStateException("Room event signing failed");
		return include(signed);
	}

	/** Add an independently signed event that explicitly names this room. */
	public Blob include(SignedData<?> event) {
		Blob id=rule.verifiedKey(event);
		if (id==null) throw new IllegalArgumentException("Invalid or unauthorised event for this room");
		storage.update(held -> {
			var record=rule.local(held);
			Index<Blob,ACell> entries=RT.ensureIndex(record.get(RoomLattice.EVENTS));
			var prior=entries.get(id);
			if (prior==null) return record.assoc(RoomLattice.EVENTS,entries.assoc(id,event));
			if (!prior.equals(event)) throw new MergeConflictException("Conflicting events for one ID");
			return record;
		});
		return id;
	}

	/** The complete signed entry for any event in the index, or null when unavailable. */
	public SignedData<?> envelope(Blob id) {
		if (!SignedSocialEvent.validID(id)) throw new IllegalArgumentException("Invalid post ID");
		return (SignedData<?>)events().get(id);
	}

	/** Read a chat post. Missing entries and non-chat events return null. */
	public Post get(Blob id) {
		var signed=envelope(id);
		return signed==null?null:RoomLattice.read(id,signed);
	}

	/** Count text posts. The first call scans the index, subsequent calls can visit just the changes. */
	public long count() { return counter.count(events()); }

	// Reuse a projection across views without persisting a second index or retaining evicted history.
	static final class PostCounter {
		private record PostCount(WeakReference<Index<Blob,ACell>> index,long count) {}
		private volatile PostCount cachedCount;

		long count(Index<Blob,ACell> current) {
			var prior=cachedCount;
			var before=prior==null?null:prior.index.get();
			if (before==current) return prior.count;
			long[] count={before==null?0:prior.count};
			if (before==null) before=Index.none();
			before.visitDifferences(current,(old,added) -> {
				if (old!=null && RoomLattice.isPost(old.getValue())) count[0]--;
				if (added!=null && RoomLattice.isPost(added.getValue())) count[0]++;
			});
			cachedCount=new PostCount(new WeakReference<>(current),count[0]);
			return count[0];
		}
	}

	private static long pageEnd(Index<Blob,ACell> held,Blob before,int limit) {
		if (limit<0) throw new IllegalArgumentException("Negative page size");
		if (before!=null && !SignedSocialEvent.validID(before)) throw new IllegalArgumentException("Invalid event ID");
		return before==null?held.count():held.seek(before);
	}

	/** Text posts newest first, strictly before the supplied ID. Use null for the latest page. */
	public List<Post> history(Blob before,int limit) {
		var all=events();
		var result=new ArrayList<Post>();
		for (long i=pageEnd(all,before,limit);i>0 && result.size()<limit;i--) {
			var entry=all.entryAt(i-1);
			var post=RoomLattice.read(entry.getKey(),entry.getValue());
			if (post!=null) result.add(post);
		}
		return List.copyOf(result);
	}

	/** A mergeable chronological page of all event types. Page a snapshot for stable history. */
	public Index<Blob,ACell> entriesBefore(Blob before,int limit) {
		var held=events();
		long end=pageEnd(held,before,limit);
		return held.slice(Math.max(0,end-limit),end);
	}

	/** Visit new events of every type, including those before the previous newest ID. */
	public void visitNewEvents(Room earlier,BiConsumer<Blob,SignedData<?>> visitor) {
		if (!genesis().equals(earlier.genesis())) throw new IllegalArgumentException("Different room");
		earlier.events().visitDifferences(events(),(old,added) -> {
			if (old==null && added!=null) visitor.accept(added.getKey(),(SignedData<?>)added.getValue());
		});
	}

	/** Visit text posts absent from an earlier snapshot, including late arrivals. */
	public void visitNewPosts(Room earlier,Consumer<Post> visitor) {
		visitNewEvents(earlier,(id,event) -> {
			var post=RoomLattice.read(id,event);
			if (post!=null) visitor.accept(post);
		});
	}
}
