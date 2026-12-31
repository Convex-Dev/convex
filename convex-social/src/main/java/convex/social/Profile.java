package convex.social;

import java.util.Objects;

import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.lattice.MapComponent;
import convex.lattice.MergeConflictException;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;

/**
 * A user's public profile: one timestamped record, replaced whole by the newest edit.
 * Anyone can choose any name, so show a name beside the DID it belongs to wherever
 * identity matters.
 *
 * @see SocialUser#profile()
 */
public final class Profile extends MapComponent<Keyword,ACell>
		implements TransactionalComponent<AHashMap<Keyword,ACell>,Profile> {

	/** Longest display name, in UTF-8 bytes. */
	public static final int MAX_NAME_BYTES=128;

	Profile(AForkableCursor<AHashMap<Keyword,ACell>> cursor) { super(cursor); }

	static boolean valid(ACell value) {
		if (!(value instanceof AHashMap<?,?> fields)) return false;
		if (fields.containsKey(Keywords.NAME) && !validName(fields.get(Keywords.NAME))) return false;
		for (long i=0;i<fields.count();i++) if (!(fields.entryAt(i).getKey() instanceof Keyword)) return false;
		return true;
	}

	/** The display name, or null if the profile has no valid one. */
	public AString name() {
		AHashMap<Keyword,ACell> record=RT.ensureHashMap(storage().getOrDefault(null));
		return record!=null && validName(record.get(Keywords.NAME))?(AString)record.get(Keywords.NAME):null;
	}

	/**
	 * Sets the display name, keeping other profile fields.
	 *
	 * @throws IllegalArgumentException if the name is blank or longer than {@link #MAX_NAME_BYTES}
	 */
	public void setName(String name) {
		AString value=Strings.create(Objects.requireNonNull(name,"Name must not be null"));
		if (!validName(value)) throw new IllegalArgumentException("A name must be 1 to "+MAX_NAME_BYTES+" bytes and not blank");
		put(Keywords.NAME,value);
	}

	/** Name or withdraw a node in this public profile. The first association can be the first edit. */
	public void setNode(AccountKey node,boolean listed) {
		Objects.requireNonNull(node);
		storage.update(fields -> {
			ACell old=fields==null?null:fields.get(Keywords.NODES);
			if (old!=null && !(old instanceof AVector<?>)) throw new IllegalArgumentException("Expected a vector of nodes");
			AVector<?> nodes=old==null?Vectors.empty():(AVector<?>)old;
			if (nodes.contains(node)==listed) return fields;
			AVector<ACell> keys=Vectors.empty();
			for (ACell key:nodes) if (!node.equals(key)) keys=keys.conj(key);
			if (listed) keys=keys.conj(node);
			if (fields==null) fields=Maps.empty();
			return keys.isEmpty()?fields.dissoc(Keywords.NODES):fields.assoc(Keywords.NODES,keys);
		});
	}

	/** Declare an empty profile, including before the first edit. */
	@Override public void clear() { storage.set(Maps.empty()); }

	private static boolean validName(ACell value) {
		return value instanceof AString name && name.count()<=MAX_NAME_BYTES && !name.isBlank();
	}

	@Override public Profile rebind(AForkableCursor<AHashMap<Keyword,ACell>> cursor) {
		return new Profile(cursor);
	}

	@Override public Profile fork() {
		return rebind(storage().fork());
	}

	@Override public Profile snapshot() { return rebind(storage.snapshot()); }

	@Override protected AHashMap<Keyword,ACell> reconcile(AHashMap<Keyword,ACell> base,
			AHashMap<Keyword,ACell> own,AHashMap<Keyword,ACell> other) {
		return reconcileEntries(base,own,other,(was,mine,theirs) -> {
			if (!Objects.equals(mine,theirs)) throw new MergeConflictException("Conflicting profile edits");
			return theirs;
		});
	}
}
