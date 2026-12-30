package convex.social;

import java.util.Objects;

import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.MapEntry;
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
 * An application's private collection of managed rooms. Each slot holds a
 * conversation and this replica's grants. Never serve the collection itself.
 * Joining is explicit and incoming data cannot add rooms or edit grants.
 */
public final class Rooms extends ALatticeComponent<Index<Blob,ACell>>
		implements TransactionalComponent<Index<Blob,ACell>,Rooms> {
	private final DIDKeyAuthorizer creators;

	public Rooms(AForkableCursor<Index<Blob,ACell>> cursor) {
		this(cursor,DIDKeyAuthorizer.CONVEX);
	}

	public Rooms(AForkableCursor<Index<Blob,ACell>> cursor,DIDKeyAuthorizer creators) {
		super(cursor);
		this.creators=Objects.requireNonNull(creators);
	}

	@Override public Rooms rebind(AForkableCursor<Index<Blob,ACell>> cursor) { return new Rooms(cursor,creators); }
	@Override public Rooms snapshot() { return rebind(storage.snapshot()); }
	@Override public Rooms fork() { return rebind(storage.fork()); }
	@Override public Watcher<Rooms> getWatcher() { return Watcher.create(storage,this::rebind); }

	private Index<Blob,ACell> index() {
		var held=storage.getOrDefault(null);
		return held==null?Index.none():held;
	}

	public long count() { return index().count(); }

	/** Iterate a snapshot for a stable listing. */
	public Blob idAt(long position) { return index().entryAt(position).getKey(); }

	/** Open a room that is already managed, or return null. */
	public RoomManager get(Blob id) {
		if (id==null || id.count()!=RoomLattice.ROOM_ID_BYTES) return null;
		var slot=index().get(id);
		if (slot==null) return null;
		var manager=new RoomManager(storage.path(id),genesis(slot),creators);
		if (!id.equals(manager.roomID())) throw new IllegalStateException("Mismatched room ID");
		return manager;
	}

	/** Create locally and explicitly grant the creating key permission to post. */
	public RoomManager create(AKeyPair creator,String name) {
		return add(RoomLattice.createGenesis(creator,name),true);
	}

	/** Pin the exact genesis. Joining again preserves posts and all local decisions. */
	public RoomManager join(SignedData<?> genesis) {
		return add(genesis,false);
	}

	private RoomManager add(SignedData<?> genesis,boolean creating) {
		var rule=new RoomLattice(genesis,creators,(a,k) -> false);
		var id=rule.roomID();
		var slot=RoomManager.initial(rule,creating);
		storage.update(held -> {
			if (held==null) held=Index.none();
			var previous=held.get(id);
			if (previous==null) return held.assoc(id,slot);
			if (!genesis.equals(genesis(previous))) throw new IllegalArgumentException("Room ID already in use");
			return held;
		});
		return new RoomManager(storage.path(id),genesis,creators);
	}

	/** Forget this local replica and its grants. Other replicas are unaffected. */
	public boolean leave(Blob id) {
		if (id==null || id.count()!=RoomLattice.ROOM_ID_BYTES) return false;
		var before=storage.getAndUpdate(held -> held==null?null:held.dissoc(id));
		return before!=null && before.containsKey(id);
	}

	private static SignedData<?> genesis(ACell slot) {
		return (SignedData<?>)RT.getIn(slot,RoomManager.ROOM,Keywords.GENESIS);
	}

	@Override protected Index<Blob,ACell> reconcile(Index<Blob,ACell> base,Index<Blob,ACell> own,Index<Blob,ACell> other) {
		return reconcileEntries(base,own,other,(id,was,mine,theirs) -> {
			if (Utils.equals(mine,theirs)) return theirs;
			if (was==null || mine==null || theirs==null) throw new MergeConflictException("Concurrent room join or leave");
			// A policy change can invalidate an admission. Retry against the new policy.
			AHashMap<Keyword,ACell> prior=RT.ensureHashMap(was.getValue());
			AHashMap<Keyword,ACell> draft=RT.ensureHashMap(mine.getValue());
			AHashMap<Keyword,ACell> dest=RT.ensureHashMap(theirs.getValue());
			var policy=prior.dissoc(RoomManager.ROOM);
			if (!policy.equals(draft.dissoc(RoomManager.ROOM)) || !policy.equals(dest.dissoc(RoomManager.ROOM))) {
				throw new MergeConflictException("Concurrent room policy change");
			}
			var rule=new RoomLattice(genesis(prior),creators,(a,k) -> false);
			var room=new Room(new Root<>(),rule);
			var merged=room.reconciler().merge(RT.ensureHashMap(prior.get(RoomManager.ROOM)),
				RT.ensureHashMap(draft.get(RoomManager.ROOM)),RT.ensureHashMap(dest.get(RoomManager.ROOM)));
			return MapEntry.create(id,dest.assoc(RoomManager.ROOM,merged));
		});
	}
}
