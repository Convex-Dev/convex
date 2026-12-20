package convex.lattice;

import convex.core.data.ACell;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.SignedData;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ThreeWayMerge;
import convex.lattice.generic.AOwnerLattice;
import convex.lattice.generic.OwnerKeyLattice;

/**
 * An owned index whose owner key must equal the signing public key. Decoded
 * 32-byte blob keys are equivalent to AccountKey values; use
 * {@link AccountKey#create(convex.core.data.ABlob)} when extracting keys from
 * decoded storage.
 */
public class KeyOwnedIndex<V extends ACell> extends OwnedIndex<AccountKey,V> {

	public KeyOwnedIndex(AForkableCursor<Index<AccountKey,SignedData<V>>> destination,ALattice<V> values) {
		super(OwnerKeyLattice.create(values),destination);
	}

	/** Binds separate payload delivery and local reconciliation functions. */
	public KeyOwnedIndex(AForkableCursor<Index<AccountKey,SignedData<V>>> destination,
			PayloadMerge<V> delivery,ThreeWayMerge<V> reconcile) {
		this(new OwnerKeyLattice<>(delivery),destination,reconcile);
	}

	private KeyOwnedIndex(AOwnerLattice<AccountKey,V,Index<AccountKey,SignedData<V>>> owners,
			AForkableCursor<Index<AccountKey,SignedData<V>>> cursor,ThreeWayMerge<V> reconcile) {
		super(owners,cursor,reconcile);
	}

	@Override public KeyOwnedIndex<V> rebind(AForkableCursor<Index<AccountKey,SignedData<V>>> cursor) {
		return new KeyOwnedIndex<>(getLattice(),cursor,payloadReconciler);
	}

	@Override public KeyOwnedIndex<V> fork() { return rebind(storage.fork()); }
}
