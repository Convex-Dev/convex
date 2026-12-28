package convex.p2p;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.lattice.ALatticeComponent;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;

/**
 * Node references deliberately saved by one principal. The embedding supplies
 * private storage and controls its lifetime, access and persistence. Saving a
 * key has no effect on discovery, routes, access lists or publication.
 *
 * <p>The slot holds a hash map from node key to an open hash map. This component
 * owns only {@code :saved} and {@code :name}. Other settings can survive a
 * forget without making the key a bookmark.</p>
 */
public final class P2PBookmarks extends ALatticeComponent<ACell> {

	private static final Keyword SAVED=Keyword.intern("saved");

	private P2PBookmarks(AForkableCursor<ACell> slot) {
		super(slot);
	}

	/** Bind directly to a private slot. Nil is empty. The slot must support writes for edits. */
	public static P2PBookmarks bind(AForkableCursor<ACell> slot) {
		return new P2PBookmarks(slot);
	}

	@Override
	public P2PBookmarks rebind(AForkableCursor<ACell> slot) {
		return bind(slot);
	}

	/** Experimental. Observe local changes with fixed private directory views before and after each change. */
	@Override
	public Watcher<P2PBookmarks> getWatcher() {
		return Watcher.create(storage,this::rebind);
	}

	@Override
	public P2PBookmarks snapshot() {
		return rebind(storage.snapshot());
	}

	/** Immutable view of one version. An unlabelled bookmark maps to the empty string. */
	public Map<AccountKey,AString> list() {
		var saved=new HashMap<AccountKey,AString>();
		map(storage.getOrDefault(null)).forEach((key,value) -> {
			var entry=map(value);
			if (!isSaved(entry)) return;
			AccountKey node=RT.ensureAccountKey(key);
			if (node==null) throw new IllegalStateException("Invalid saved node key");
			ACell name=entry.get(Keywords.NAME);
			if (name!=null && !(name instanceof AString)) throw new IllegalStateException("Invalid bookmark name");
			saved.put(node,name==null?Strings.EMPTY:(AString)name);
		});
		return Map.copyOf(saved);
	}

	/** Save a node or replace its local name. Null or empty clears the name. */
	public void save(AccountKey key,AString name) {
		Objects.requireNonNull(key,"Node key");
		storage.update(stored -> {
			var all=map(stored);
			var entry=map(all.get(key)).assoc(SAVED,CVMBool.TRUE);
			entry=(name==null || name.isEmpty())?entry.dissoc(Keywords.NAME):entry.assoc(Keywords.NAME,name);
			return all.assoc(key,entry);
		});
	}

	/** Remove the bookmark and its name, returning whether the key was saved. */
	public boolean forget(AccountKey key) {
		Objects.requireNonNull(key,"Node key");
		ACell previous=storage.getAndUpdate(stored -> {
			var all=map(stored);
			var entry=map(all.get(key));
			if (!isSaved(entry)) return stored;
			entry=entry.dissoc(SAVED).dissoc(Keywords.NAME);
			return entry.isEmpty()?all.dissoc(key):all.assoc(key,entry);
		});
		var before=map(previous);
		return isSaved(map(before.get(key)));
	}

	private static boolean isSaved(AHashMap<ACell,ACell> entry) {
		return CVMBool.TRUE.equals(entry.get(SAVED));
	}

	private static AHashMap<ACell,ACell> map(ACell value) {
		if (value==null) return Maps.empty();
		AHashMap<ACell,ACell> result=RT.ensureHashMap(value);
		if (result==null) throw new IllegalStateException("Expected a map in bookmark storage");
		return result;
	}
}
