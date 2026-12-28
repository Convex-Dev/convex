package convex.p2p;

import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import convex.auth.did.DID;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.ALattice;
import convex.lattice.ALatticeComponent;
import convex.lattice.ATimestampedComponent;
import convex.lattice.TimestampOrder;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.generic.MapLattice;

/**
 * Private application metadata about any canonical base DID. Bind one
 * directory per owner to a private slot outside published regions. The
 * embedding controls access and persistence. No network or resolution is
 * involved. A peer bookmark can refer to the same subject by
 * {@link DID#forKey}, independently of the entry's lifetime.
 *
 * <p>The slot maps DIDs to timestamped records. A live record contains
 * an open application map in {@code :metadata}. Removal leaves a
 * timestamp-only record so older replicas cannot restore it.
 */
public final class AddressBook extends ALatticeComponent<ACell> {
	private static final TimestampOrder<ACell> ORDER=new TimestampOrder<>(value -> {
		if (!(value instanceof AHashMap<?,?> record)) return null;
		for (ACell key:record.keySet()) if (!(key instanceof Keyword)) return null;
		if (record.count()!=1 && !(record.get(Keywords.METADATA) instanceof AHashMap<?,?>)) return null;
		return record.get(Keywords.TIMESTAMP);
	});

	private static final MapLattice<AString,ACell> LATTICE=new MapLattice<>(ORDER) {
		@Override public <T extends ACell> ALattice<T> path(ACell key) {
			return key instanceof AString did && DID.isCanonicalBase(did)?super.path(key):null;
		}
	};

	private final Supplier<CVMLong> clock;

	private AddressBook(AForkableCursor<ACell> storage,Supplier<CVMLong> clock) {
		super(storage);
		this.clock=Objects.requireNonNull(clock);
	}

	/** Bind to the caller's private slot. Nil is an empty directory. */
	public static AddressBook bind(AForkableCursor<ACell> slot) {
		return bind(slot,Utils::getCurrentTimestampCell);
	}

	/** Supply the application's clock for local edits, in epoch milliseconds. */
	public static AddressBook bind(AForkableCursor<ACell> slot,Supplier<CVMLong> clock) {
		return new AddressBook(slot,clock);
	}

	@Override
	public AddressBook rebind(AForkableCursor<ACell> slot) {
		return bind(slot,clock);
	}

	@Override
	public AddressBook snapshot() {
		return rebind(storage.snapshot());
	}

	@Override
	public AddressBook fork() {
		return rebind(storage.fork());
	}

	/** Observe committed changes with immutable before and after views. */
	@Override
	public Watcher<AddressBook> getWatcher() {
		return Watcher.create(storage,this::rebind);
	}

	/** The live metadata at one instant, excluding removal records. */
	public AHashMap<AString,AHashMap<ACell,ACell>> entries() {
		var all=directory(storage.getOrDefault(null));
		AHashMap<AString,AHashMap<ACell,ACell>> result=Maps.empty();
		for (var e:all.entrySet()) {
			if (!(e.getKey() instanceof AString did) || !DID.isCanonicalBase(did))
				throw new IllegalStateException("Invalid address book key");
			var metadata=metadata(checked(e.getValue()));
			if (metadata!=null) result=result.assoc(did,metadata);
		}
		return result;
	}

	/** Metadata for this exact DID, or null if absent. */
	public AHashMap<ACell,ACell> get(AString did) {
		return metadata(record(did));
	}

	/** Complete record including its timestamp, or null if never recorded. */
	public AHashMap<Keyword,ACell> record(AString did) {
		requireDID(did);
		return entry(directory(storage.getOrDefault(null)),did);
	}

	/** Replace the metadata. An empty map is still a live entry. */
	public void put(AString did,AHashMap<?,?> metadata) {
		Objects.requireNonNull(metadata,"Metadata");
		update(did,old -> RT.ensureHashMap(metadata));
	}

	/**
	 * Atomically edit one entry and return its previous value. Null denotes
	 * absence on input and removal on output. The function may be retried.
	 */
	public AHashMap<ACell,ACell> update(AString did,UnaryOperator<AHashMap<ACell,ACell>> edit) {
		requireDID(did);
		ACell before=storage.getAndUpdate(stored -> {
			var all=directory(stored);
			var old=entry(all,did);
			var previous=metadata(old);
			var next=edit.apply(previous);
			if (Utils.equals(previous,next)) return stored;
			AHashMap<Keyword,ACell> record=old==null || next==null?Maps.empty():old;
			if (next!=null) record=record.assoc(Keywords.METADATA,next);
			return all.assoc(did,ATimestampedComponent.stamp(record,clock.get()));
		});
		return metadata(entry(directory(before),did));
	}

	/** Delete the metadata for this DID only. */
	public boolean remove(AString did) {
		return update(did,old -> null)!=null;
	}

	/** Union of DIDs, keeping the entire newer record and the held one on a tie. */
	public static MapLattice<AString,ACell> lattice() {
		return LATTICE;
	}

	/**
	 * Incorporate a complete private replica that the embedding has authorised
	 * for this book. Supply the other book's value, including removal records.
	 * Ordinary incoming network delivery via merge remains disabled.
	 */
	public void mergeReplica(ACell replica) {
		if (replica==null) return;
		if (!(replica instanceof AHashMap<?,?>)) throw new IllegalArgumentException("Expected an address book map");
		storage.update(held -> reconcile(held,replica));
	}

	@Override protected ACell reconcile(ACell own,ACell other) {
		if (other==null) return own;
		AHashMap<AString,ACell> a=RT.ensureHashMap(directory(own));
		AHashMap<AString,ACell> b=RT.ensureHashMap(directory(other));
		var merged=LATTICE.merge(a,b);
		return merged==a?own:merged;
	}

	private static void requireDID(AString did) {
		if (!DID.isCanonicalBase(did)) throw new IllegalArgumentException("Expected a canonical base DID");
	}

	private static AHashMap<Keyword,ACell> entry(AHashMap<ACell,ACell> all,AString did) {
		ACell value=all.get(did);
		return value==null && !all.containsKey(did)?null:checked(value);
	}

	private static AHashMap<Keyword,ACell> checked(ACell value) {
		if (!ORDER.checkForeign(value)) throw new IllegalStateException("Invalid address book record");
		return RT.ensureHashMap(value);
	}

	private static AHashMap<ACell,ACell> metadata(AHashMap<Keyword,ACell> record) {
		if (record==null || !record.containsKey(Keywords.METADATA)) return null;
		return RT.ensureHashMap(record.get(Keywords.METADATA));
	}

	private static AHashMap<ACell,ACell> directory(ACell value) {
		if (value==null) return Maps.empty();
		var all=RT.ensureHashMap(value);
		if (all==null) throw new IllegalStateException("Expected an address book map");
		return all;
	}
}
