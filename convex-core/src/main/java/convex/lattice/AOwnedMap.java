package convex.lattice;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.MapEntry;
import convex.core.data.SignedData;
import convex.core.data.prim.CVMLong;
import convex.core.util.Utils;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.SignedCursor;
import convex.lattice.cursor.ThreeWayMerge;
import convex.lattice.generic.AOwnerLattice;
import convex.lattice.generic.SignedLattice;

/**
 * A map of owner identities to signed values over supplied working storage.
 * The instance-bound owner lattice supplies one verification rule for whole-map delivery, owner-path
 * delivery and local authoring. Without an authorised signer a new payload
 * cannot be published. Incoming delivery keeps the established envelope in
 * that case, while local publication reports a conflict and preserves both
 * snapshots. Selection of an existing envelope never requires a signer.
 *
 * <p>Domain subclasses of {@link ASignedComponent} are constructed at {@link #path}
 * with an owner-bound rule from {@link #signingFor}. They share this map's working
 * state and sign each edit. Independent drafts sign on request or on sync.
 * Only draft sync installs those edits in this map's working state.
 * Construction binds the supplied cursor; call fork on a concrete collection
 * when it needs an independent publication boundary. Neither opening a view nor
 * opening a draft creates an entry. This component's
 * sync publishes the map only; it does not publish outstanding drafts.</p>
 *
 * @param <K> Owner identity type
 * @param <V> Unsigned value type
 * @param <M> Concrete map of signed values
 */
public abstract class AOwnedMap<K extends ACell,V extends ACell,M extends AMap<K,SignedData<V>>>
		extends ALatticeComponent<M> {

	private final AOwnerLattice<K,V,M> owners;
	private final convex.core.util.ThreeWayMerge<MapEntry<K,SignedData<V>>> entryReconciler=this::reconcileEntry;
	/** Child policy shared across owner slots. Rebind it if it depends on working storage. */
	protected final ThreeWayMerge<V> payloadReconciler;

	/** A supplied lattice can also reconcile. Delivery functions alone confer no local policy. */
	protected AOwnedMap(AOwnerLattice<K,V,M> owners,AForkableCursor<M> cursor) {
		this(owners,cursor,owners.payloadMerge() instanceof ALattice<V> lattice?lattice:AOwnedMap::requireOneSided);
	}

	private static <V extends ACell> V requireOneSided(V base,V own,V other) {
		if (Utils.equals(own,base)) return other;
		if (Utils.equals(other,base)) return own;
		throw new MergeConflictException("Concurrent edits require a payload reconciliation rule");
	}

	/** Binds a child's reconciliation function independently of incoming delivery. */
	protected AOwnedMap(AOwnerLattice<K,V,M> owners,AForkableCursor<M> cursor,ThreeWayMerge<V> payloadReconciler) {
		super(cursor);
		this.owners=Objects.requireNonNull(owners);
		this.payloadReconciler=Objects.requireNonNull(payloadReconciler);
	}

	/** Returns the owner map, or null for absent storage; rejects incompatible storage. */
	@SuppressWarnings("unchecked")
	private M requireMap(ACell value) {
		if (value==null) return null;
		try {
			if (owners.checkForeign((M)value)) return (M)value;
		} catch (ClassCastException e) {
			throw new IllegalStateException("Incompatible owner map",e);
		}
		throw new IllegalStateException("Incompatible owner map");
	}

	public final AOwnerLattice<K,V,M> getLattice() { return owners; }

	/**
	 * Creates storage for a changed local owner-slot write when the map is absent.
	 * Return a non-null compatible map, optionally with initial entries, or throw to
	 * require explicit initialisation. This hook must be pure: atomic updates may
	 * retry it. Reads do not call it. Every local owner-slot write calls it while the
	 * map is absent, including one that changes nothing, and is refused if it throws.
	 * Incoming delivery and publication continue to use the merge policy.
	 */
	protected M createContainer() { return owners.zero(); }

	/** The same owner-bound rule used for delivery, publication and local authoring. */
	public final SignedLattice<V> signingFor(K owner) { return rule(owner); }

	/**
	 * Merges verified envelopes using this component's merge policy. A value that is not
	 * a map of this collection's representation changes nothing.
	 */
	@SuppressWarnings("unchecked")
	@Override
	public M merge(ACell incoming) {
		if (incoming!=null) {
			try {
				if (!owners.checkForeign((M)incoming)) return storage.getOrDefault(null);
			} catch (ClassCastException e) {
				return storage.getOrDefault(null);
			}
		}
		M other=(M)incoming;
		return storage.updateAndGet(own -> mergeWorkingValues(own,other));
	}

	/** Optional authoring capability for delivery and publication. */
	protected BiFunction<? super K,V,SignedData<V>> signer() { return null; }

	/**
	 * Reconciles concurrent edits at one owner. Override to delegate to a domain
	 * child with a different policy. Use only the supplied snapshots, as publication
	 * may retry. A missing envelope contributes a null payload.
	 */
	protected V reconcilePayload(K owner,V base,V own,V other) {
		return payloadReconciler.merge(base,own,other);
	}

	/** Preserve one-sided edits and removals. Only contested slots need an owner rule. */
	@Override
	protected M reconcile(M base,M own,M other) {
		if (Utils.equals(other,base)) return own;
		return reconcileEntries(base,own,other,entryReconciler);
	}

	@SuppressWarnings("unchecked")
	private MapEntry<K,SignedData<V>> reconcileEntry(MapEntry<K,SignedData<V>> base,
			MapEntry<K,SignedData<V>> own,MapEntry<K,SignedData<V>> other) {
		if (own==null && other==null) return null;
		var slot=other==null?own:other;
		var rule=rule(slot.getKey());
		K owner=(K)rule.getOwner();
		var mine=own==null?null:own.getValue();
		var theirs=other==null?null:other.getValue();
		if (theirs!=null && !rule.checkForeign(theirs)) return own;
		V merged=reconcilePayload(owner,ASignedComponent.payload(base==null?null:base.getValue()),
			ASignedComponent.payload(mine),ASignedComponent.payload(theirs));
		var selected=ASignedComponent.selectEnvelope(merged,mine,theirs);
		if (selected==null) {
			if (merged==null) return null;
			var author=signer();
			selected=ASignedComponent.requireSignature(author==null?null:rule.sign(merged,v -> author.apply(owner,v)));
		}
		return slot.withValue(selected);
	}

	/** Incoming delivery can retain an established envelope when signing is unavailable. */
	protected M mergeValues(M own,M other) {
		var author=signer();
		return author==null?owners.merge(own,other):owners.mergeAndSign(own,other,author);
	}

	private M mergeWorkingValues(M own,M other) {
		M merged=mergeValues(own,other);
		// Empty or wholly rejected delivery must not materialise an absent collection.
		return own==null && merged!=null && merged.isEmpty()?null:merged;
	}

	/** Delivers one complete owner envelope; paths inside an envelope introduce no data. */
	@SuppressWarnings({"unchecked","rawtypes"})
	@Override
	protected M mergeAtPath(ACell value,ACell... path) {
		if (path.length!=1) return cursor().getOrDefault(null);
		SignedLattice<V> rule=owners.signingFor(path[0]);
		if (rule==null) return cursor().getOrDefault(null);
		// Keep foreign values untyped until the same entry validation as whole-map delivery.
		AMap incoming=owners.zero();
		return merge((M)incoming.assoc(rule.getOwner(),value));
	}

	/** Returns the current signed entry, or null when absent. Rejects incompatible storage. */
	public SignedData<V> get(K owner) {
		M map=requireMap(cursor().getOrDefault(null));
		return map==null?null:map.get(owner);
	}

	/**
	 * Returns the signed storage path for an owner, for direct domain construction.
	 * The path, and the authoring views and drafts built on it, are bound through
	 * {@link #cursor()} when opened, so local edits apply this collection's editing policy.
	 * A missing containing map is created by {@link #createContainer()} on a changed
	 * write; where that throws, every write is refused. Access rejects incompatible
	 * containers. Navigation does not sign or grant authority; a signed component
	 * binds the owner rule separately.
	 */
	protected AForkableCursor<SignedData<V>> path(K owner) {
		return slot(rule(owner));
	}

	/**
	 * Opens an unsigned editing view with an explicit signer, checked against the
	 * same owner rule as incoming delivery. A retry can reuse this view's last
	 * signature for an unchanged payload while its key remains authorised.
	 * The collection itself gains no signer and keeps its public merge policy.
	 */
	protected AForkableCursor<V> authoringCursor(K owner,Function<V,SignedData<V>> signer) {
		SignedLattice<V> rule=rule(owner);
		return SignedCursor.create(slot(rule),new LazySignature<>(rule,signer));
	}

	/**
	 * Opens an independent draft with explicit signing capabilities. Its sync signs
	 * into this map's working state; this map's sync subsequently publishes outward.
	 */
	public SignedComponent<V> draft(K owner,Function<V,SignedData<V>> signer) {
		SignedLattice<V> rule=rule(owner);
		return createDraft(rule,slot(rule),signer);
	}

	/**
	 * Opens a private draft whose child supplies domain operations and reconciliation.
	 * The factory must bind directly to the unsigned cursor it receives. Only syncing
	 * the returned wrapper installs the signed result in this collection.
	 */
	public <C extends ALatticeComponent<V>> SignedWrapper<V,C> draft(K owner,
			Function<V,SignedData<V>> signer,Function<AForkableCursor<V>,C> factory) {
		SignedLattice<V> rule=rule(owner);
		return new SignedWrapper<>(rule,slot(rule),signer,factory);
	}

	/** Opens a private child draft that stamps and signs only at the owner boundary. */
	public <T extends ACell,C extends ALatticeComponent<T>> TimestampedDraft<V,T,C> timestampedDraft(K owner,
			Function<V,SignedData<V>> signer,TimestampedFormat<V,T> format,Supplier<CVMLong> clock,
			Function<AForkableCursor<T>,C> factory) {
		var rule=rule(owner);
		return new TimestampedDraft<>(rule,slot(rule),signer,format,clock,factory);
	}

	/**
	 * Creates the draft {@link #draft(ACell, Function)} opens. Override to supply a draft that
	 * reconciles changes on both sides; the default refuses them.
	 *
	 * @param rule Owner-bound rule for the draft's entry
	 * @param slot Signed entry the draft publishes into
	 * @param signer Signing capability for publication
	 * @return New draft over the entry
	 */
	protected SignedComponent<V> createDraft(SignedLattice<V> rule,AForkableCursor<SignedData<V>> slot,
			Function<V,SignedData<V>> signer) {
		return new SignedComponent<>(rule,slot,signer);
	}

	private SignedLattice<V> rule(K owner) {
		SignedLattice<V> rule=owners.signingFor(Objects.requireNonNull(owner));
		if (rule==null) throw new IllegalArgumentException("Invalid owner: "+owner);
		return rule;
	}

	/** An owner's entry, bound through the editing view as it is now. */
	@SuppressWarnings("unchecked")
	private AForkableCursor<SignedData<V>> slot(SignedLattice<V> rule) {
		var entries=new AMapComponent<K,SignedData<V>,M>(cursor()) {
			@Override protected M requireMap(ACell value) { return AOwnedMap.this.requireMap(value); }
			@Override protected M createContainer() { return AOwnedMap.this.createContainer(); }
		};
		return entries.entry((K)rule.getOwner());
	}
}
