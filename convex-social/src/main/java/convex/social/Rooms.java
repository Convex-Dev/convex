package convex.social;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.MergeFunction;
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
	private final Map<Blob,Room.PostCounter> counters;
	private final DIDKeyAuthorizer creators;
	private final Supplier<CVMLong> clock;
	private final Supplier<DIDKeyAuthorizer> authorities;

	public Rooms(AForkableCursor<Index<Blob,ACell>> cursor) {
		this(cursor,DIDKeyAuthorizer.CONVEX);
	}

	public Rooms(AForkableCursor<Index<Blob,ACell>> cursor,DIDKeyAuthorizer creators) {
		this(cursor,creators,defaultClock());
	}

	/** Clock for private management edits only, shared by rebound views and forks. */
	public Rooms(AForkableCursor<Index<Blob,ACell>> cursor,DIDKeyAuthorizer creators,Supplier<CVMLong> clock) {
		this(cursor,creators,clock,() -> creators);
	}

	/**
	 * Separate the creation-time authority from current writer and peer bindings.
	 * The supplier must return an immutable authenticated snapshot without doing I/O.
	 */
	public Rooms(AForkableCursor<Index<Blob,ACell>> cursor,DIDKeyAuthorizer creators,Supplier<CVMLong> clock,
			Supplier<DIDKeyAuthorizer> authorities) {
		this(cursor,creators,clock,authorities,Collections.synchronizedMap(new WeakHashMap<>()));
	}

	private Rooms(AForkableCursor<Index<Blob,ACell>> cursor,DIDKeyAuthorizer creators,Supplier<CVMLong> clock,
			Supplier<DIDKeyAuthorizer> authorities,Map<Blob,Room.PostCounter> counters) {
		super(cursor);
		this.counters=counters;
		this.creators=Objects.requireNonNull(creators);
		this.clock=Objects.requireNonNull(clock);
		this.authorities=Objects.requireNonNull(authorities);
	}

	/** Use current authority snapshots for this view and its managers. Storage is shared. */
	public Rooms withAuthorities(Supplier<DIDKeyAuthorizer> authorities) {
		return new Rooms(storage,creators,clock,authorities,counters);
	}

	private static Supplier<CVMLong> defaultClock() {
		// Order rapid edits through this collection even within the same millisecond.
		var last=new AtomicLong();
		return () -> CVMLong.create(last.updateAndGet(t -> Math.max(t+1,Utils.getCurrentTimestamp())));
	}

	@Override public Rooms rebind(AForkableCursor<Index<Blob,ACell>> cursor) {
		if (cursor.isReadOnly()) {
			var fixed=authorities.get();
			return new Rooms(cursor,creators,clock,() -> fixed,counters);
		}
		return new Rooms(cursor,creators,clock,authorities,counters);
	}
	@Override public Rooms snapshot() { return rebind(storage.snapshot()); }
	@Override public Rooms fork() { return rebind(storage.fork()); }
	@Override public Watcher<Rooms> getWatcher() { return Watcher.create(storage,this::rebind); }

	private Index<Blob,ACell> index() {
		var held=storage.getOrDefault(null);
		return held==null?Index.none():held;
	}

	/** Live private entries at one instant. Use value() for backup, including removals. */
	public Index<Blob,ACell> entries() { return index().filterValues(v -> !RoomManager.removed(v)); }

	public long count() { return entries().count(); }

	/** Iterate a snapshot for a stable listing. */
	public Blob idAt(long position) { return entries().entryAt(position).getKey(); }

	// Share the count across repeated get() calls. The stored ID keeps the weak key alive.
	private Room.PostCounter counter(Blob id) {
		return counters.computeIfAbsent(id,k -> new Room.PostCounter());
	}

	/** Open a room that is already managed, or return null. */
	public RoomManager get(Blob id) {
		if (!SignedSocialEvent.validID(id)) return null;
		var entry=index().getEntry(id);
		if (entry==null) return null;
		var slot=entry.getValue();
		if (slot==null || RoomManager.removed(slot)) return null;
		var manager=new RoomManager(storage.path(id),genesis(slot),creators,clock,authorities,counter(entry.getKey()));
		if (!id.equals(manager.roomID())) throw new IllegalStateException("Mismatched room ID");
		return manager;
	}

	/** Create locally and explicitly grant the creating key permission to post. */
	public RoomManager create(AKeyPair creator,String name) {
		return create(creator,name,null);
	}

	/** Create a room with a creator-signed opening message. */
	public RoomManager create(AKeyPair creator,String name,String text) {
		return add(RoomLattice.createGenesis(creator,name,null,null,text),true);
	}

	/** Pin the exact genesis. Joining again preserves posts and all local decisions. */
	public RoomManager join(SignedData<?> genesis) {
		return add(genesis,false);
	}

	private RoomManager add(SignedData<?> genesis,boolean creating) {
		var rule=new RoomLattice(genesis,creators,(a,k) -> false);
		var id=rule.roomID();
		storage.update(held -> {
			if (held==null) held=Index.none();
			var previous=held.get(id);
			if (previous==null || RoomManager.removed(previous)) {
				return held.assoc(id,RoomManager.initial(rule,creating,clock.get()));
			}
			if (!genesis.equals(genesis(previous))) throw new IllegalArgumentException("Room ID already in use");
			return held;
		});
		return new RoomManager(storage.path(id),genesis,creators,clock,authorities,counter(id));
	}

	/** Forget the room and its grants, retaining a marker for trusted private replicas. */
	public boolean leave(Blob id) {
		if (!SignedSocialEvent.validID(id)) return false;
		var before=storage.getAndUpdate(held -> {
			if (held==null || !held.containsKey(id) || RoomManager.removed(held.get(id))) return held;
			return held.assoc(id,Maps.of(RoomManager.TS,Objects.requireNonNull(clock.get())));
		});
		return before!=null && before.containsKey(id) && !RoomManager.removed(before.get(id));
	}

	private static SignedData<?> genesis(ACell slot) {
		return (SignedData<?>)RT.getIn(slot,RoomManager.ROOM,Keywords.GENESIS);
	}

	/**
	 * Restore or combine a trusted private replica of this principal's collection.
	 * This can install grants and restore previously admitted history. Never call
	 * it on input from ordinary room peers. Incoming versions keep their stamps.
	 */
	public void mergeReplica(ACell replica) {
		if (replica==null) return;
		Index<Blob,ACell> incoming=RT.ensureIndex(replica);
		if (incoming==null) throw new IllegalArgumentException("Expected a private rooms index");
		if (incoming.isEmpty()) return;
		storage.update(held -> {
			Index<Blob,ACell> local=held==null?Index.none():held;
			var result=local.mergeDifferences(incoming,new MergeFunction<ACell>() {
				@Override public ACell merge(ACell a,ACell b) {
					throw new IllegalStateException("Room merge requires a room ID");
				}
				@Override public ACell merge(Object key,ACell a,ACell b) {
					if (b==null || !(key instanceof Blob id) || !SignedSocialEvent.validID(id)) return a;
					return mergeManager(id,a,b);
				}
			});
			return result==local?held:result;
		});
	}

	private ACell mergeManager(Blob id,ACell own,ACell incoming) {
		AHashMap<Keyword,ACell> next=RoomManager.normalise(RT.ensureHashMap(incoming));
		if (!RoomManager.validPolicy(next)) return own;
		AHashMap<Keyword,ACell> held=own==null?null:RoomManager.normalise(RT.ensureHashMap(own));
		var winner=RoomManager.ORDER.merge(held,next);
		if (RoomManager.removed(next)) return winner==next?next:own;
		if (RoomManager.removed(held) && winner==held) return own;
		AHashMap<Keyword,ACell> remote=RT.ensureHashMap(next.get(RoomManager.ROOM));
		if (remote==null || !(remote.get(Keywords.GENESIS) instanceof SignedData<?> signed)) return own;
		// Both replicas have already admitted their authors. Verify signed evidence,
		// including the room binding, even for historical writers since removed.
		var rule=new RoomLattice(signed,creators,(actor,key) ->
			!actor.startsWith("did:key:") || DIDKeyAuthorizer.CONVEX.safeAuthorises(actor,key));
		if (!id.equals(rule.roomID()) || !rule.checkForeign(remote)) return own;
		AHashMap<Keyword,ACell> local=held==null || RoomManager.removed(held)?null:RT.ensureHashMap(held.get(RoomManager.ROOM));
		if (local!=null && !rule.checkForeign(local)) throw new IllegalArgumentException("Room ID already in use");
		var combined=rule.merge(local,remote);
		if (combined==null) return own;
		if (local==null && remote.containsKey(Keywords.METADATA)) {
			var fields=new Room(new Root<>(),rule).managerMetadata(remote);
			combined=combined.assoc(Keywords.METADATA,fields);
		}
		return winner.assoc(RoomManager.ROOM,combined);
	}

	@Override protected Index<Blob,ACell> reconcile(Index<Blob,ACell> base,Index<Blob,ACell> own,Index<Blob,ACell> other) {
		return reconcileEntries(base,own,other,(id,was,mine,theirs) -> {
			if (Utils.equals(mine,theirs)) return theirs;
			if (was==null || mine==null || theirs==null || RoomManager.removed(was.getValue())
					|| RoomManager.removed(mine.getValue()) || RoomManager.removed(theirs.getValue())) {
				throw new MergeConflictException("Concurrent room join or leave");
			}
			var prior=RoomManager.normalise(RT.ensureHashMap(was.getValue()));
			var draft=RoomManager.normalise(RT.ensureHashMap(mine.getValue()));
			var dest=RoomManager.normalise(RT.ensureHashMap(theirs.getValue()));
			// A changed admission policy can invalidate a pending delivery. Retry the
			// transaction against the current grants before publishing those posts.
			if (RoomManager.admissionChanged(prior,dest) && !Utils.equals(
					RT.getIn(prior,RoomManager.ROOM,RoomLattice.EVENTS),RT.getIn(draft,RoomManager.ROOM,RoomLattice.EVENTS))) {
				throw new MergeConflictException("Concurrent room policy change");
			}
			var policy=prior.dissoc(RoomManager.ROOM);
			var winner=policy.equals(draft.dissoc(RoomManager.ROOM))?dest:
				policy.equals(dest.dissoc(RoomManager.ROOM))?draft:RoomManager.ORDER.merge(dest,draft);
			var rule=new RoomLattice(genesis(prior),creators,(a,k) -> false);
			var room=new Room(new Root<>(),rule);
			var merged=room.reconciler().merge(RT.ensureHashMap(prior.get(RoomManager.ROOM)),
				RT.ensureHashMap(draft.get(RoomManager.ROOM)),RT.ensureHashMap(dest.get(RoomManager.ROOM)));
			return theirs.withValue(winner.assoc(RoomManager.ROOM,merged));
		});
	}
}
