package convex.social;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import convex.auth.did.DID;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Maps;
import convex.core.lang.RT;
import convex.lattice.MapComponent;
import convex.lattice.MergeConflictException;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;

/** Active public relationships. Each target maps to its owner's relationship metadata. */
public final class Follows extends MapComponent<AString,AHashMap<ACell,ACell>>
		implements TransactionalComponent<AHashMap<AString,AHashMap<ACell,ACell>>,Follows> {

	Follows(AForkableCursor<AHashMap<AString,AHashMap<ACell,ACell>>> cursor) { super(cursor); }

	/** Idempotent. Following an existing target preserves its metadata. */
	public void follow(AString target) {
		requireDID(target);
		entry(target).update(existing -> existing==null?Maps.empty():existing);
	}

	public void unfollow(AString target) {
		requireDID(target);
		remove(target);
	}

	public boolean isFollowing(AString target) { return containsKey(target); }

	/** Null until the first public declaration, then the current set (possibly empty). */
	public Set<AString> getActive() {
		var follows=get();
		if (follows==null) return null;
		Set<AString> result=new HashSet<>();
		follows.forEach((target,metadata) -> result.add(target));
		return result;
	}

	/** Publish an empty list even when no relationship has been declared. */
	@Override public void clear() { storage.set(Maps.empty()); }

	public void follow(AccountKey target) { follow(DID.forKey(target)); }
	public void unfollow(AccountKey target) { unfollow(DID.forKey(target)); }
	public boolean isFollowing(AccountKey target) { return isFollowing(DID.forKey(target)); }

	private static void requireDID(AString target) {
		if (!Social.isOwnerDID(target)) throw new IllegalArgumentException("Invalid follow target");
	}

	static boolean validChanges(ACell previous,ACell next) {
		AHashMap<ACell,ACell> before=previous==null?Maps.empty():RT.ensureHashMap(previous);
		AHashMap<ACell,ACell> after=RT.ensureHashMap(next);
		if (after==null) return false;
		boolean[] valid={true};
		before.visitDifferences(after,(old,entry) -> {
			if (entry!=null && (!(entry.getKey() instanceof AString target) || !Social.isOwnerDID(target)
					|| !(entry.getValue() instanceof AHashMap<?,?>))) valid[0]=false;
		});
		return valid[0];
	}

	@Override public Follows rebind(AForkableCursor<AHashMap<AString,AHashMap<ACell,ACell>>> cursor) {
		return new Follows(cursor);
	}
	@Override public Follows fork() { return rebind(storage.fork()); }
	@Override public Follows snapshot() { return rebind(storage.snapshot()); }

	@Override protected AHashMap<AString,AHashMap<ACell,ACell>> reconcile(AHashMap<AString,AHashMap<ACell,ACell>> base,
			AHashMap<AString,AHashMap<ACell,ACell>> own,AHashMap<AString,AHashMap<ACell,ACell>> other) {
		return reconcileEntries(base,own,other,(was,mine,theirs) -> {
			if (!Objects.equals(mine,theirs)) throw new MergeConflictException("Conflicting relationship edits");
			return theirs;
		});
	}
}
