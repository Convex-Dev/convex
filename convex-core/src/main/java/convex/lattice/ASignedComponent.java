package convex.lattice;

import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.SignedData;
import convex.core.util.Utils;
import convex.lattice.cursor.ACursor;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.SignedCursor;
import convex.lattice.generic.SignedLattice;

/**
 * Base for signed domain views and their unsigned drafts. Domain operations use
 * the unsigned {@link #cursor()}. A live view validates and signs each changed edit
 * into its supplied destination using its explicit signer. Live instances over
 * the same path share edits immediately. Construction and reads create no state.
 *
 * <p>The owner-bound lattice supplies the rule for incoming envelopes. Incoming
 * merges preserve accepted signatures and cannot navigate inside the envelope. Local
 * changes on both sides, at a draft's sync or a transaction's commit, are a conflict
 * unless a subclass reconciles them (see {@link #reconcile(ACell,ACell)}): the
 * payload's lattice may keep one whole side. A live view's sync only reads. A domain subclass
 * can implement {@link #rebind} to retain its API on an unsigned fork: edits then
 * stay private and sync signs the reconciled batch into the original destination.
 * Neither lifecycle publishes the containing map. {@link SignedComponent} supplies
 * an unsigned draft from construction when that is the intended lifecycle.</p>
 *
 * @param <V> Unsigned domain value
 */
public abstract class ASignedComponent<V extends ACell> extends ALatticeComponent<V> {

	/** Signed storage for live envelope merging; unsigned drafts have no direct envelope destination. */
	private final ACursor<SignedData<V>> destination;
	/** A direct draft can reuse its slot's envelope without publishing to it. */
	private final ACursor<SignedData<V>> snapshotSource;
	/** Bound owner and payload rule retained when rebinding unsigned storage. */
	protected final SignedLattice<V> lattice;
	/** Shared with the draft's publication cursor, when this component can sign. */
	private final LazySignature<V> signing;

	/** Constructs a domain view at a signed path with an explicit owner rule. */
	protected ASignedComponent(ACursor<SignedData<V>> destination,SignedLattice<V> lattice,
			Function<V,SignedData<V>> signer) {
		this(destination,new LazySignature<>(lattice,signer),false);
	}

	/** A fork and the signed view it publishes through share one signing boundary. */
	ASignedComponent(ACursor<SignedData<V>> destination,LazySignature<V> signing,boolean draft) {
		super(workingCursor(destination,signing,draft));
		this.destination=draft?null:destination;
		this.snapshotSource=draft?destination:null;
		this.lattice=signing.lattice;
		this.signing=signing;
	}

	private static <T extends ACell> AForkableCursor<T> workingCursor(ACursor<SignedData<T>> destination,
			LazySignature<T> signing,boolean draft) {
		var view=SignedCursor.create(Objects.requireNonNull(destination),signing);
		return draft?view.fork():view;
	}

	/**
	 * Binds unsigned working storage with the same owner rule. Rebound domains
	 * rebuild their editing views here. The supplied cursor determines publication;
	 * this constructor neither forks nor adds another signing boundary.
	 */
	protected ASignedComponent(SignedLattice<V> lattice,AForkableCursor<V> cursor) {
		this(lattice,cursor,null);
	}

	/**
	 * Binds unsigned working storage with the same owner rule and a signer for
	 * {@link #signedValue()} and {@link #reconcileStored}.
	 * Publication is still determined by the supplied cursor.
	 *
	 * @param lattice Owner-bound rule
	 * @param cursor Unsigned working storage
	 * @param signer Signer, or null for none
	 */
	protected ASignedComponent(SignedLattice<V> lattice,AForkableCursor<V> cursor,Function<V,SignedData<V>> signer) {
		super(cursor);
		this.lattice=Objects.requireNonNull(lattice);
		this.destination=null;
		this.snapshotSource=null;
		this.signing=signer==null?null:new LazySignature<>(lattice,signer);
	}

	/**
	 * Binds unsigned working storage with a source's owner rule and signer, for a
	 * {@link #rebind}. This permits signing snapshots of the supplied storage.
	 * Use the constructor without a signer to keep signing at the destination.
	 *
	 * @param source Component whose rule and signer to keep
	 * @param cursor Unsigned working storage
	 */
	protected ASignedComponent(ASignedComponent<V> source,AForkableCursor<V> cursor) {
		super(cursor);
		this.lattice=source.lattice;
		this.destination=null;
		this.snapshotSource=null;
		this.signing=source.signing;
	}

	/**
	 * Returns a signed snapshot at this component's boundary. A live view reads
	 * its existing envelope. Drafts and publication reuse the last signature
	 * while the payload matches and the owner still authorises its key.
	 * This neither publishes the draft nor advances its reconciliation baseline.
	 *
	 * @return The signed value, or null for an absent slot or a nil working payload
	 * @throws IllegalStateException If a draft needs a signature and no authorised signer is available
	 * @throws IllegalArgumentException If the payload or the signer's result is invalid
	 */
	public SignedData<V> signedValue() {
		if (destination!=null) return destination.getOrDefault(null);
		V value=storage.getOrDefault(null);
		if (value==null) return null;
		if (signing==null) throw new IllegalStateException("No authorised signer available");
		return signing.snapshot(value,snapshotSource);
	}

	private SignedData<V> sign(V value) {
		return signing==null?null:signing.apply(value);
	}

	/**
	 * Verifies a complete envelope. Live views preserve selected signatures or sign
	 * a synthesised payload; unsigned drafts merge privately without signing or
	 * re-stamping. A draft never writes directly to the original signed destination.
	 * A value that is not a signed envelope changes nothing.
	 */
	@SuppressWarnings("unchecked")
	@Override
	public V merge(ACell incoming) {
		if (incoming!=null && !(incoming instanceof SignedData<?>)) return storage.getOrDefault(null);
		SignedData<V> envelope=(SignedData<V>)incoming;
		if (destination!=null) {
			SignedData<V> result=destination.updateAndGet(own -> lattice.mergeAndSign(own,envelope,signing.signer));
			return result==null?null:result.getValue();
		}
		if (envelope==null || lattice.merge(null,envelope)==null) return storage.getOrDefault(null);
		return storage.updateAndGet(own -> lattice.payloadMerge().merge(own,envelope.getValue()));
	}

	/**
	 * Reconciles stored envelopes. An unchanged destination keeps the working
	 * envelope. A changed destination envelope that {@link #lattice} does not accept
	 * for its owner is never taken or merged: the working envelope stands, as in the
	 * lattice's own merge. An unchanged working envelope takes the destination's.
	 * Otherwise the payloads are reconciled by {@link #reconcile(ACell,ACell,ACell)}:
	 * a result equal to one side's payload keeps that side's envelope, an absent
	 * result is absent, and any other result is signed by this component's signer
	 * under {@link #lattice}.
	 *
	 * @throws MergeConflictException If the payloads cannot be reconciled, or a new
	 *         payload has no authorised signer
	 */
	@SuppressWarnings("unchecked")
	@Override
	protected ACell reconcileStored(ACell base,ACell own,ACell other) {
		if (Utils.equals(other,base)) return own;
		// Every path below takes the destination's envelope or merges its payload
		if (other!=null && !lattice.checkForeign((SignedData<V>)other)) return own;
		if (Utils.equals(own,base)) return other;
		var mine=(SignedData<V>)own;
		var theirs=(SignedData<V>)other;
		V merged=reconcile(payload((SignedData<V>)base),payload(mine),payload(theirs));
		var selected=selectEnvelope(merged,mine,theirs);
		if (selected!=null || merged==null) return selected;
		return requireSignature(sign(merged));
	}

	/** A non-null reconciliation result needs signing only when neither input covers it. */
	static <V extends ACell> SignedData<V> selectEnvelope(V merged,SignedData<V> own,SignedData<V> other) {
		if (Utils.equals(merged,payload(own))) return own;
		if (Utils.equals(merged,payload(other))) return other;
		return null;
	}

	static <V extends ACell> SignedData<V> requireSignature(SignedData<V> signed) {
		if (signed==null) throw new MergeConflictException("No authorised signer for a reconciled payload");
		return signed;
	}

	static <V extends ACell> V payload(SignedData<V> envelope) {
		return (envelope==null)?null:envelope.getValue();
	}

	/** Incoming delivery stops at the signed boundary; interior paths introduce no data. */
	@Override
	public V mergeAt(ACell incoming,ACell... path) {
		if (path.length!=0) return cursor().getOrDefault(null);
		return merge(incoming);
	}
}
