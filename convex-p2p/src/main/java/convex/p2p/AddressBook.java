package convex.p2p;

import java.util.Objects;
import java.util.function.UnaryOperator;

import convex.auth.did.DID;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.lang.RT;
import convex.lattice.ALatticeComponent;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;

/**
 * Private application metadata about any canonical base DID. Bind one
 * directory per owner to a private slot outside published regions. The
 * embedding controls access and persistence. No network or resolution is
 * involved. A peer bookmark can refer to the same subject by
 * {@link DID#forKey}, independently of the entry's lifetime.
 *
 * <p>The slot is a hash map from DID strings to open hash maps. All
 * metadata keys and values belong to the application.
 */
public final class AddressBook extends ALatticeComponent<ACell> {
	private AddressBook(AForkableCursor<ACell> storage) {
		super(storage);
	}

	/** Bind to the caller's private slot. Nil is an empty directory. */
	public static AddressBook bind(AForkableCursor<ACell> slot) {
		return new AddressBook(slot);
	}

	@Override
	public AddressBook rebind(AForkableCursor<ACell> slot) {
		return bind(slot);
	}

	@Override
	public AddressBook snapshot() {
		return bind(storage.snapshot());
	}

	/** Observe committed changes with immutable before and after views. */
	@Override
	public Watcher<AddressBook> getWatcher() {
		return Watcher.create(storage,AddressBook::bind);
	}

	/** The complete private directory at one instant. */
	public AHashMap<AString,AHashMap<ACell,ACell>> entries() {
		ACell value=storage.getOrDefault(null);
		var all=directory(value);
		all.forEach((key,entry) -> {
			if (!(key instanceof AString did) || !DID.isCanonicalBase(did))
				throw new IllegalStateException("Invalid address book key");
			metadata(entry);
		});
		return RT.ensureHashMap(all);
	}

	/** Metadata for this exact DID, or null if absent. */
	public AHashMap<ACell,ACell> get(AString did) {
		requireDID(did);
		return entry(directory(storage.getOrDefault(null)),did);
	}

	/** Replace the entire entry. An empty map is still an entry. */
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
			var next=edit.apply(old);
			if (next==null) return old==null?stored:all.dissoc(did);
			return all.assoc(did,next);
		});
		return entry(directory(before),did);
	}

	/** Delete the metadata for this DID only. */
	public boolean remove(AString did) {
		return update(did,old -> null)!=null;
	}

	private static void requireDID(AString did) {
		if (!DID.isCanonicalBase(did)) throw new IllegalArgumentException("Expected a canonical base DID");
	}

	private static AHashMap<ACell,ACell> entry(AHashMap<ACell,ACell> all,AString did) {
		ACell value=all.get(did);
		return value==null && !all.containsKey(did)?null:metadata(value);
	}

	private static AHashMap<ACell,ACell> metadata(ACell value) {
		var entry=RT.ensureHashMap(value);
		if (value==null || entry==null) throw new IllegalStateException("Expected a metadata map");
		return entry;
	}

	private static AHashMap<ACell,ACell> directory(ACell value) {
		if (value==null) return Maps.empty();
		var all=RT.ensureHashMap(value);
		if (all==null) throw new IllegalStateException("Expected an address book map");
		return all;
	}
}
