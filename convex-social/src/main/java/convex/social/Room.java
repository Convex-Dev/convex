package convex.social;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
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
 * append-only posts. Anyone with a replica can read the whole value.
 * Bind a distinct storage location to each room ID.
 */
public final class Room extends ALatticeComponent<AHashMap<Keyword,ACell>>
		implements TransactionalComponent<AHashMap<Keyword,ACell>,Room> {
	public static final int MAX_TEXT_BYTES=32*1024;

	/** A readable post. The actor is the subject of the signer's statement. */
	public record Post(Blob id,AString actor,AccountKey signer,long timestamp,AString text,Blob replyTo) {}

	private final RoomLattice rule;
	private final LongSupplier clock;

	public Room(AForkableCursor<AHashMap<Keyword,ACell>> cursor,RoomLattice rule) {
		this(cursor,rule,System::currentTimeMillis);
	}

	/** Supply an epoch-millisecond clock for new posts. */
	public Room(AForkableCursor<AHashMap<Keyword,ACell>> cursor,RoomLattice rule,LongSupplier clock) {
		super(cursor);
		this.rule=Objects.requireNonNull(rule);
		this.clock=Objects.requireNonNull(clock);
	}

	@Override public Room rebind(AForkableCursor<AHashMap<Keyword,ACell>> cursor) {
		return new Room(cursor,rule,clock);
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

	private Index<Blob,ACell> posts() {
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
		// Already admitted posts are immutable. Both sides changing the same ID
		// means the same addition or the same removal. Keep the destination's copy.
		var merged=reconcileEntries(prior,draft,destination,(was,mine,theirs) -> theirs);
		var fields=reconcileEntries(metadata(base),metadata(own),metadata(other),(was,mine,theirs) -> {
			if (!Utils.equals(mine,theirs)) throw new MergeConflictException("Concurrent edits to the same room metadata field");
			return theirs;
		});
		return (other==null?rule.zero():other).assoc(RoomLattice.POSTS,merged).assoc(Keywords.METADATA,fields);
	}

	/** Incorporate a room record with the expected genesis. Deliver pages at the :posts path. */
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
	public Blob post(AString actor,Function<AVector<ACell>,SignedData<AVector<ACell>>> signer,
			String text,Blob replyTo) {
		long now=clock.getAsLong();
		var payload=rule.payload(actor,now,text,replyTo);
		var signed=signer.apply(payload);
		if (signed==null || !payload.equals(signed.getValue())) throw new IllegalStateException("Room post signing failed");
		Blob id=RoomLattice.postID(now,signed);
		if (!rule.postRule(id).checkForeign(signed)) throw new IllegalArgumentException("Unauthorised room post");
		storage.update(held -> (held==null?rule.zero():held).assoc(RoomLattice.POSTS,rule.entries(held).assoc(id,signed)));
		return id;
	}

	/** The complete signed entry for this post, or null when unavailable. */
	public SignedData<?> envelope(Blob id) {
		if (!RoomLattice.validID(id)) throw new IllegalArgumentException("Invalid post ID");
		return (SignedData<?>)posts().get(id);
	}

	/** Reads a post, or null if it hasn't arrived. */
	public Post get(Blob id) {
		var signed=envelope(id);
		return signed==null?null:RoomLattice.read(id,signed);
	}

	public long count() {
		return posts().count();
	}

	/** Newest first, strictly before the supplied ID. Use null for the latest page. */
	public List<Post> history(Blob before,int limit) {
		var page=entriesBefore(before,limit);
		var result=new ArrayList<Post>();
		for (long i=page.count();i>0;i--) {
			var entry=page.entryAt(i-1);
			result.add(RoomLattice.read(entry.getKey(),entry.getValue()));
		}
		return List.copyOf(result);
	}

	/** A mergeable page of signed entries. Page a snapshot for stable history. */
	public Index<Blob,ACell> entriesBefore(Blob before,int limit) {
		if (limit<0) throw new IllegalArgumentException("Negative page size");
		if (before!=null && !RoomLattice.validID(before)) throw new IllegalArgumentException("Invalid post ID");
		var held=posts();
		long end=before==null?held.count():held.seek(before);
		return held.slice(Math.max(0,end-limit),end);
	}

	/** Visit posts absent from an earlier snapshot, including late arrivals. */
	public void visitNewPosts(Room earlier,Consumer<Post> visitor) {
		if (!rule.genesis().equals(earlier.rule.genesis())) throw new IllegalArgumentException("Different room");
		earlier.posts().visitDifferences(posts(),null,(old,added) -> {
			if (old==null && added!=null) visitor.accept(RoomLattice.read(added.getKey(),added.getValue()));
		});
	}
}
