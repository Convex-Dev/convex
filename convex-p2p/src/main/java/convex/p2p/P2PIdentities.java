package convex.p2p;

import java.util.Map;
import java.util.function.BiFunction;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AccountKey;
import convex.core.data.SignedData;
import convex.core.util.Utils;
import convex.lattice.OwnedMap;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;

/**
 * The component at {@code :id} holds each principal's signed identity record
 * under its own key. Incoming records merge by the owner rule. Forks and transactions
 * reconcile per principal, preserving one-sided changes including removals.
 * Concurrent changes to the same record merge by the owner rule.
 *
 * <p>The application that merges {@code :id} for a host creates this component; another
 * application on the host views it, for use within its own forks and transactions.</p>
 */
public final class P2PIdentities extends OwnedMap<ACell,ACell> {

	/**
	 * Binds the identities region at the place its holder gives it.
	 *
	 * @param cursor Cursor of the {@code :id} owner map, which may be absent
	 */
	public P2PIdentities(AForkableCursor<AHashMap<ACell,SignedData<ACell>>> cursor) {
		super(P2PLattice.ID_LATTICE,cursor);
	}

	/** Validated publications held here, excluding withdrawals, keyed by principal. */
	public Map<AccountKey,IdentityInfo> publications() {
		return P2PLattice.validated(cursor().getOrDefault(null),IdentityInfo::parse);
	}

	/** The principal's validated publication, or null if absent, invalid or withdrawn. */
	public IdentityInfo publication(AccountKey owner) {
		ACell records=cursor().getOrDefault(null);
		return records instanceof AHashMap<?,?> map ? IdentityInfo.parse(owner,map.get(owner)) : null;
	}

	/**
	 * Returns the component at one principal's identity slot, wrapped in its signing boundary.
	 *
	 * @param owner Principal's key
	 * @param signer Owner-aware signer, which may serve several keys, or null for a read view
	 * @return Identity component of that principal
	 */
	public P2PIdentity identity(AccountKey owner,BiFunction<ACell,ACell,SignedData<ACell>> signer) {
		if (owner==null) throw new IllegalArgumentException("User key must not be null");
		return new P2PIdentity(authoringCursor(owner,value -> (signer==null)?null:signer.apply(owner,value)),owner);
	}

	/** Experimental. Observe local changes with fixed identity collection views before and after each change. */
	@Override
	public Watcher<P2PIdentities> getWatcher() {
		return Watcher.create(storage,this::rebind);
	}

	@Override
	public P2PIdentities snapshot() {
		return rebind(storage.snapshot());
	}

	@Override
	public P2PIdentities rebind(AForkableCursor<AHashMap<ACell,SignedData<ACell>>> cursor) {
		return new P2PIdentities(cursor);
	}

	@Override
	public P2PIdentities fork() {
		return rebind(storage.fork());
	}

	@Override
	protected AHashMap<ACell,SignedData<ACell>> reconcile(AHashMap<ACell,SignedData<ACell>> base,
			AHashMap<ACell,SignedData<ACell>> own,AHashMap<ACell,SignedData<ACell>> other) {
		if (Utils.equals(other,base)) return own;
		return reconcileEntries(base,own,other,(owner,was,mine,theirs) ->
			P2PLattice.reconcileRecord(signingFor(owner),mine,theirs));
	}
}
