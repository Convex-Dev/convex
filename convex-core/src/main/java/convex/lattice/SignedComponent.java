package convex.lattice;

import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.SignedData;
import convex.lattice.cursor.ACursor;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.SignedCursor;
import convex.lattice.generic.SignedLattice;

/**
 * An owned unsigned working subtree which publishes a signed envelope.
 *
 * <p>Lightweight domain components use this component's working cursor. Their
 * updates stay private and unsigned. {@link #signedValue()} and sync share
 * the last signature. Sync first reconciles the working value. A changed
 * payload needs a new signature under the bound owner rule.</p>
 *
 * <p>This component composes an ordinary fork with a {@link SignedCursor} over its
 * destination. The fork reconciles unsigned values; the cursor signs on publication.
 * Sync stops there. The destination may be a host path or a slot in an owned map's working
 * state. In the latter case the map must subsequently sync to publish outward;
 * syncing the map never implicitly publishes this draft. This component retains
 * no parent component or store.</p>
 *
 * <p>Use {@link SignedWrapper} to give an ordinary component this draft's
 * signing boundary. Domain components may also extend this class to add
 * operations over {@link #cursor()}, inheriting verification, batched signing and publication.
 * Choose this boundary explicitly when edits should remain unsigned until sync.</p>
 *
 * @param <V> Unsigned working value
 */
public class SignedComponent<V extends ACell> extends ASignedComponent<V> {

	/**
	 * Creates private unsigned working state over a signed destination. The lattice
	 * should be the owner-bound instance from the destination's lattice definition,
	 * such as {@code owners.signingFor(owner)}. The supplied signer is used for
	 * publication and re-signing; a dynamic signer may resolve keys when called.
	 * For a domain view which signs each atomic edit immediately, extend
	 * {@link ASignedComponent} over the destination instead.
	 */
	public SignedComponent(SignedLattice<V> lattice, ACursor<SignedData<V>> destination,
			Function<V,SignedData<V>> signer) {
		super(destination,new LazySignature<>(lattice,signer),true);
	}

	/**
	 * Binds existing unsigned working storage, including a transaction draft or a
	 * nested fork. Signing remains at the original signed destination, not at each
	 * intermediate unsigned commit.
	 */
	protected SignedComponent(SignedLattice<V> lattice,AForkableCursor<V> cursor) {
		super(lattice,cursor);
	}

	/**
	 * Binds existing unsigned working storage with a source's owner rule and signer,
	 * for a {@link #rebind}. Signing remains at the original signed destination.
	 */
	protected SignedComponent(SignedComponent<V> source,AForkableCursor<V> cursor) {
		super(source,cursor);
	}

	@Override public SignedComponent<V> rebind(AForkableCursor<V> cursor) {
		return new SignedComponent<>(this,cursor);
	}

	@Override public SignedComponent<V> fork() { return rebind(storage.fork()); }

}
