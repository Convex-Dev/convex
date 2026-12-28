package convex.dlfs;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;

import convex.auth.did.DID;
import convex.core.cvm.Address;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.LatticeContext;
import convex.lattice.OwnedMap;
import convex.lattice.SignedWrapper;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.fs.DLFSLattice;
import convex.lattice.fs.DLFSLocation;
import convex.lattice.generic.MapLattice;
import convex.lattice.generic.OwnerMapLattice;

/**
 * Multi-owner DLFS region with explicit verification, authoring and clock policy.
 *
 * <p>The owner rule is shared by incoming delivery, local writes and fork
 * reconciliation. A signer is a capability, not authority: its result must pass
 * that rule. If a new signature is unavailable, delivery keeps the established
 * envelope and a fork needing that signature cannot publish.
 * Indirect owner identities require an explicit verifier.</p>
 *
 * <p>Policy is bound at construction and retained by forks and transaction views.
 * Callbacks must support concurrent use and retries inside atomic updates.
 * The optional persister is passed to drives for incremental blob checkpoints.</p>
 */
public final class DLFSRegion extends OwnedMap<ACell,AHashMap<AString,AVector<ACell>>> implements TransactionalComponent<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>,DLFSRegion> {

	/** The standard rule is shared by region and application construction. */
	static final BiPredicate<ACell,AccountKey> KEY_OWNER=(owner,key) -> key.equals(owner);

	/** Standard direct-key ownership, independent of authoring capabilities. */
	public static final OwnerMapLattice<ACell,AHashMap<AString,AVector<ACell>>> LATTICE=
		OwnerMapLattice.create(DLFSDrives.LATTICE,KEY_OWNER);

	private final Persister persister;
	private final DLFSLocation location;
	private final Supplier<CVMLong> clock;
	private final DLFSLattice files;
	private final BiFunction<ACell,AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer;

	DLFSRegion(AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor,
			Persister persister,DLFSLocation location,BiPredicate<ACell,AccountKey> verifier,
			BiFunction<ACell,AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer,
			Supplier<CVMLong> clock,long maxFutureSkew) {
		this(cursor,persister,location,verifier,signer,clock,DLFSLattice.withClock(clock,maxFutureSkew));
	}

	private DLFSRegion(AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor,
			Persister persister,DLFSLocation location,BiPredicate<ACell,AccountKey> verifier,
			BiFunction<ACell,AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer,
			Supplier<CVMLong> clock,DLFSLattice files) {
		super(cursor,MapLattice.create(files),verifier,DLFSDrives.reconciliation(files));
		this.persister=persister;
		this.location=Objects.requireNonNull(location);
		this.clock=Objects.requireNonNull(clock);
		this.files=files;
		this.signer=signer;
	}

	/** Connects a direct-key relay with a wall clock and no authoring capability. */
	public static DLFSRegion connect(AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor,
			Persister persister) {
		return connect(cursor,persister,null,Utils::getCurrentTimestampCell);
	}

	/** Connects direct-key ownership with a candidate signer, such as {@code keyPair::signData}. */
	public static DLFSRegion connect(AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor,
			Persister persister,Function<AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer,
			Supplier<CVMLong> clock) {
		return connect(cursor,persister,KEY_OWNER,
			signer==null?null:(owner,value) -> signer.apply(value),clock,DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW);
	}

	/**
	 * Connects custom ownership (for example an application-resolved DID).
	 * The author may return null for owners it cannot sign for. Verification must
	 * use locally available authority data, without network work inside an update.
	 */
	public static DLFSRegion connect(AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor,
			Persister persister,BiPredicate<ACell,AccountKey> verifier,
			BiFunction<ACell,AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer,
			Supplier<CVMLong> clock,long maxFutureSkew) {
		return new DLFSRegion(cursor,persister,DLFSLocation.at(cursor),verifier,signer,clock,maxFutureSkew);
	}

	// Do not invent DIDs for application-specific owner keys.
	private static AString ownerDID(ACell owner) {
		if (owner instanceof AString did) return DID.isCanonicalBase(did)?did:null;
		if (owner instanceof Address address) return Strings.create("did:convex:"+address.longValue());
		AccountKey key=LatticeContext.ownerAccountKey(owner);
		return key==null?null:DID.forKey(key);
	}

	/** Opens an unsigned drive-map view through this region's one signing boundary. */
	public DLFSDrives drives(ACell owner) {
		return drives(owner,value -> signer==null?null:signer.apply(owner,value));
	}

	/**
	 * Open this owner's live registry with a signer scoped to the returned view.
	 * All live views share the region's location and verifier. The region itself
	 * retains its original signing policy, including when it only receives updates.
	 */
	public DLFSDrives drives(ACell owner,
			Function<AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> author) {
		var drivesCursor=authoringCursor(owner,author);
		return new DLFSDrives(drivesCursor,persister,location.child(owner),ownerDID(owner),clock,files,payloadReconciler);
	}

	/** Capture all owner envelopes together, without reopening or signing individual drives. */
	@Override public DLFSRegion snapshot() { return rebind(storage.snapshot()); }

	/**
	 * Opens a private batch of edits to one owner's drives. File and registry
	 * operations stay unsigned. The wrapper can sign a private snapshot on request
	 * or publish the reconciled registry into this region on sync.
	 */
	public SignedWrapper<AHashMap<AString,AVector<ACell>>,DLFSDrives> draftDrives(ACell owner) {
		return draftDrives(owner,value -> signer==null?null:signer.apply(owner,value));
	}

	/**
	 * Open an independent unsigned draft with its own candidate signer. Only
	 * requesting a signature or publishing the wrapper can invoke the signer.
	 */
	public SignedWrapper<AHashMap<AString,AVector<ACell>>,DLFSDrives> draftDrives(ACell owner,
			Function<AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> author) {
		return draft(owner,author,
			cursor -> new DLFSDrives(cursor,persister,DLFSLocation.at(cursor),ownerDID(owner),clock,files,payloadReconciler));
	}

	/** Creates isolated working state with the same ownership and authoring policy. */
	public DLFSRegion fork() {
		return rebind(storage.fork());
	}

	private DLFSRegion(DLFSRegion source,
			AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor) {
		super(source.getLattice(),cursor,source.payloadReconciler);
		persister=source.persister;
		location=DLFSLocation.at(cursor);
		clock=source.clock;
		files=source.files;
		signer=source.signer;
	}

	@Override
	public DLFSRegion rebind(AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor) {
		return new DLFSRegion(this,cursor);
	}

	@Override
	protected BiFunction<ACell,AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer() {
		return signer;
	}
}
