package convex.social;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.SignedData;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.ALatticeComponent;
import convex.lattice.LatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;

/**
 * An append-only conversation over an application-supplied cursor. The room
 * contains only its posts. Anyone with a replica can read the whole value.
 * Bind a distinct storage location to each room ID.
 */
public final class Room extends ALatticeComponent<Index<Blob,ACell>>
		implements TransactionalComponent<Index<Blob,ACell>,Room> {
	public static final int MAX_TEXT_BYTES=32*1024;

	/** A readable post. The actor is the subject of the signer's statement. */
	public record Post(Blob id,AString actor,AccountKey signer,long timestamp,AString text,Blob replyTo) {}

	private final RoomLattice rule;
	private final LongSupplier clock;

	public Room(AForkableCursor<Index<Blob,ACell>> cursor,RoomLattice rule) {
		this(cursor,rule,System::currentTimeMillis);
	}

	/** Supply an epoch-millisecond clock for new posts. */
	public Room(AForkableCursor<Index<Blob,ACell>> cursor,RoomLattice rule,LongSupplier clock) {
		super(cursor);
		this.rule=Objects.requireNonNull(rule);
		this.clock=Objects.requireNonNull(clock);
	}

	@Override public Room rebind(AForkableCursor<Index<Blob,ACell>> cursor) {
		return new Room(cursor,rule,clock);
	}

	@Override public Room snapshot() { return rebind(storage.snapshot()); }
	@Override public Room fork() { return rebind(storage.fork()); }
	@Override public Watcher<Room> getWatcher() { return Watcher.create(storage,this::rebind); }

	/** The incoming delivery rule, also usable in a composed application root. */
	public RoomLattice getLattice() { return rule; }

	/** Publish only the edits since the common base, preserving local retention decisions. */
	@Override protected Index<Blob,ACell> reconcile(Index<Blob,ACell> base,
			Index<Blob,ACell> own,Index<Blob,ACell> other) {
		if (Utils.equals(own,base)) return other;
		if (Utils.equals(other,base)) return own;
		// Already admitted posts are immutable. Both sides changing the same ID
		// means the same addition or the same removal. Keep the destination's copy.
		return reconcileEntries(base,own,other,(was,mine,theirs) -> theirs);
	}

	/** Incorporate a complete replica or a page. Only signed entries for this room can be added. */
	@Override public Index<Blob,ACell> merge(ACell incoming) {
		Index<Blob,ACell> page=RT.ensureIndex(incoming);
		if (page==null) return storage.getOrDefault(null);
		return storage.updateAndGet(held -> rule.merge(held,page));
	}

	@Override protected Index<Blob,ACell> mergeAtPath(ACell value,ACell... path) {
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
		if (!rule.path(id).checkForeign(signed)) throw new IllegalArgumentException("Unauthorised room post");
		storage.update(held -> (held==null?rule.zero():held).assoc(id,signed));
		return id;
	}

	/** The complete signed entry for this post, or null when unavailable. */
	public SignedData<?> envelope(Blob id) {
		if (!RoomLattice.validID(id)) throw new IllegalArgumentException("Invalid post ID");
		var held=storage.getOrDefault(null);
		return held==null?null:(SignedData<?>)held.get(id);
	}

	/** Reads a post, or null if it hasn't arrived. */
	public Post get(Blob id) {
		var signed=envelope(id);
		return signed==null?null:RoomLattice.read(id,signed);
	}

	public long count() {
		var held=storage.getOrDefault(null);
		return held==null?0:held.count();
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
		var held=storage.getOrDefault(null);
		if (held==null) return rule.zero();
		long end=before==null?held.count():held.seek(before);
		return held.slice(Math.max(0,end-limit),end);
	}

	/** Visit posts absent from an earlier snapshot, including late arrivals. */
	public void visitNewPosts(Room earlier,Consumer<Post> visitor) {
		if (!rule.roomID().equals(earlier.rule.roomID())) throw new IllegalArgumentException("Different room");
		var before=earlier.storage.getOrDefault(null);
		var after=storage.getOrDefault(null);
		if (after==null) return;
		(before==null?rule.zero():before).visitDifferences(after,null,(old,added) -> {
			if (old==null && added!=null) visitor.accept(RoomLattice.read(added.getKey(),added.getValue()));
		});
	}
}
