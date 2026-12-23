package convex.dlfs;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.AMapComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.ThreeWayMerge;
import convex.lattice.fs.DLFSLattice;
import convex.lattice.fs.DLFSLocation;
import convex.lattice.fs.DLFSNode;
import convex.lattice.generic.MapLattice;

/**
 * Component representing all named drives belonging to one owner.
 *
 * <p>The optional persister is handed to each drive for incremental blob checkpoints
 * during streamed writes; it is not used for anything else.</p>
 */
public final class DLFSDrives extends AMapComponent<AString, AVector<ACell>, AHashMap<AString, AVector<ACell>>> implements TransactionalComponent<AHashMap<AString, AVector<ACell>>,DLFSDrives> {
	/** State of a drive registry entry. */
	public enum DriveStatus { LIVE, DELETED, UNTRACKED }

	/** Lattice definition for one owner's map of named DLFS drives. */
	public static final MapLattice<AString, AVector<ACell>> LATTICE=
		MapLattice.create(DLFSLattice.INSTANCE);

	private final AString owner;
	private final Persister persister;
	private final Supplier<CVMLong> clock;
	private final DLFSLattice files;
	private final ThreeWayMerge<AHashMap<AString,AVector<ACell>>> registryReconciler;
	private final DLFSLocation location;
	// Cached views by name. Each change for a name runs in its compute and reads the
	// registry there, so a view is cached only while its name is live and closed only
	// once it is not; a deletion and a creation of the same name cannot split that.
	private final ConcurrentHashMap<AString,DLFSDrive> drives=new ConcurrentHashMap<>();

	/** One registry policy for drive drafts and the enclosing region's owner slots. */
	static ThreeWayMerge<AHashMap<AString,AVector<ACell>>> reconciliation(DLFSLattice files) {
		return MapLattice.create(files);
	}

	DLFSDrives(AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor,Persister persister,DLFSLocation location,AString owner,
			Supplier<CVMLong> clock,DLFSLattice files,ThreeWayMerge<AHashMap<AString,AVector<ACell>>> registryReconciler) {
		super(cursor);
		this.owner=owner;
		this.persister=persister;
		this.location=location;
		this.clock=clock;
		this.files=files;
		this.registryReconciler=registryReconciler;
	}

	/** Creates a standalone, in-memory set of drives for one owner. */
	public static DLFSDrives create() {
		return create(Utils::getCurrentTimestampCell);
	}

	/** Creates standalone unsigned drives with an explicit mutation and admission clock. */
	public static DLFSDrives create(Supplier<CVMLong> clock) {
		return connect(Cursors.root(LATTICE.zero()),null,clock);
	}

	/** Wraps an existing cursor over one owner's drive map; file data stays heap-backed. */
	public static DLFSDrives wrap(AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor) {
		return connect(cursor,null);
	}

	/** Wraps unsigned working state with an explicit clock. */
	public static DLFSDrives wrap(AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor,
			Supplier<CVMLong> clock) {
		return connect(cursor,null,clock);
	}

	/**
	 * Connects one owner's drive map at the position of a cursor, checkpointing
	 * streamed blob data through the supplied persister. The owning component hands the
	 * cursor down; signing belongs to that cursor's owner boundary.
	 *
	 * @param cursor Cursor at the drive map
	 * @param persister Persister for incremental blob checkpoints, or null for heap-only file data
	 * @return Drives component
	 */
	public static DLFSDrives connect(AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor,Persister persister) {
		return connect(cursor,persister,Utils::getCurrentTimestampCell);
	}

	/** Connects unsigned drives with an explicit clock and optional blob persister. */
	public static DLFSDrives connect(AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor,
			Persister persister,Supplier<CVMLong> clock) {
		if (cursor==null) throw new IllegalArgumentException("Drives cursor must not be null");
		var files=DLFSLattice.withClock(clock,DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW);
		return new DLFSDrives(cursor,persister,DLFSLocation.at(cursor),null,clock,files,reconciliation(files));
	}

	/** Capture one owner's entire drive map from one read. */
	@Override public DLFSDrives snapshot() { return rebind(storage.snapshot()); }

	/** Creates an isolated temporary multi-drive working component. */
	public DLFSDrives fork() {
		return rebind(storage.fork());
	}

	/** Opens an existing drive, or returns null if it is absent. */
	public DLFSDrive drive(String driveName) {
		if (!DLFSPathValidator.isValidDriveName(driveName)) return null;
		AString name=Strings.create(driveName);
		if (!isLive(name)) return null;
		return drives.compute(name,(key,existing)->{
			if (!isLive(key)) {
				// Deleted since the check above, before its eviction ran
				if (existing!=null) closeView(existing);
				return null;
			}
			if (existing!=null && existing.isOpen()) return existing;
			return new DLFSDrive(new RegistryDriveCursor(entry(key),owner,key),persister,location.child(key),clock,files);
		});
	}

	/** Whether the registry holds a live drive under a name. */
	private boolean isLive(AString name) {
		AHashMap<AString,AVector<ACell>> registry=cursor().getOrDefault(null);
		return registry!=null && status(registry.get(name))==DriveStatus.LIVE;
	}

	@Override
	protected AHashMap<AString,AVector<ACell>> requireMap(ACell value) {
		if (value==null) return null;
		AHashMap<AString,AVector<ACell>> registry=RT.ensureHashMap(value);
		if (registry==null) throw new IllegalStateException("Drive map must be a hash map");
		return registry;
	}

	@Override
	protected AHashMap<AString,AVector<ACell>> createContainer() {
		return Maps.empty();
	}

	/** Creates a drive subject to an atomic owner-specific count limit. */
	public DLFSDrive createDrive(String driveName, long maximumDrives) {
		if (!DLFSPathValidator.isValidDriveName(driveName) || maximumDrives<1) return null;
		return acquireDrive(driveName,maximumDrives,false);
	}

	/**
	 * Opens an existing drive or atomically creates it without a count limit.
	 * See {@link #getOrCreateDrive(String, long)} for failure and concurrency semantics.
	 */
	public DLFSDrive getOrCreateDrive(String driveName) {
		return getOrCreateDrive(driveName,Long.MAX_VALUE);
	}

	/**
	 * Opens an existing live drive without changing its contents or timestamp, or
	 * atomically creates it subject to an owner-specific live-drive limit. Concurrent
	 * creators sharing the same working state open the winning drive. Independent
	 * forks enforce the limit locally; it is not a quota across replicas.
	 *
	 * <p>Returns null for an invalid name, a malformed entry, or exhausted capacity.
	 * A non-positive limit prevents creation but still permits opening an existing
	 * drive. Deleted entries may be recreated and do not consume capacity.</p>
	 *
	 * <p>Creation uses this component's clock and signing policy. No publication is
	 * triggered. A concurrent deletion may cause this call to return null, or may
	 * delete the drive after it is returned; the returned view is not a lifetime
	 * guarantee. Deletion does not trigger another creation attempt.</p>
	 *
	 * @param driveName Name within this owner's drive map
	 * @param maximumDrives Maximum live drives allowed when creating
	 * @return Connected drive view, or null if unavailable
	 */
	public DLFSDrive getOrCreateDrive(String driveName, long maximumDrives) {
		if (!DLFSPathValidator.isValidDriveName(driveName)) return null;
		DLFSDrive existing=drive(driveName);
		if (existing!=null) return existing;
		return acquireDrive(driveName,maximumDrives,true);
	}

	private DLFSDrive acquireDrive(String driveName, long maximumDrives, boolean openExisting) {
		AString name=Strings.create(driveName);
		CVMLong operationTime=mutationTimestamp();
		AHashMap<AString,AVector<ACell>> previous=cursor().getAndUpdate(registry->{
			if (!canCreate(registry,name,maximumDrives)) return registry;
			if (registry==null) registry=Maps.empty();
			return registry.assoc(name,DLFSNode.createDirectory(operationTime));
		});
		AVector<ACell> old=(previous==null)?null:previous.get(name);
		if (status(old)==DriveStatus.LIVE) return openExisting ? drive(driveName) : null;
		if (!canCreate(previous,name,maximumDrives)) return null;
		return drive(driveName);
	}

	private static boolean canCreate(AHashMap<AString,AVector<ACell>> registry,
			AString name, long maximumDrives) {
		if (maximumDrives<1) return false;
		AVector<ACell> existing=(registry==null)?null:registry.get(name);
		if (existing!=null && status(existing)!=DriveStatus.DELETED) return false;
		return registry==null || maximumDrives==Long.MAX_VALUE || liveCount(registry)<maximumDrives;
	}

	/** Creates a drive without an application-specific count limit. */
	public DLFSDrive createDrive(String driveName) {
		return createDrive(driveName,Long.MAX_VALUE);
	}

	/** Deletes a drive and closes its cached local NIO view, unless the drive has been created again meanwhile. */
	public boolean deleteDrive(String driveName) {
		if (!DLFSPathValidator.isValidDriveName(driveName)) return false;
		AString name=Strings.create(driveName);
		CVMLong operationTime=mutationTimestamp();
		AHashMap<AString,AVector<ACell>> previous=cursor().getAndUpdate(registry->{
			if (registry==null) return null;
			AVector<ACell> root=registry.get(name);
			if (status(root)!=DriveStatus.LIVE) return registry;
			return registry.assoc(name,DLFSNode.createEmptyFile(operationTime));
		});
		boolean deleted=previous!=null && status(previous.get(name))==DriveStatus.LIVE;
		if (deleted) closeCached(name);
		return deleted;
	}

	/** Atomically renames a drive within this owner's drive map. */
	public boolean renameDrive(String oldName, String newName) {
		if (!DLFSPathValidator.isValidDriveName(oldName)
				|| !DLFSPathValidator.isValidDriveName(newName)) return false;
		if (oldName.equals(newName)) return driveStatus(oldName)==DriveStatus.LIVE;
		AString oldKey=Strings.create(oldName);
		AString newKey=Strings.create(newName);
		CVMLong operationTime=mutationTimestamp();
		AHashMap<AString,AVector<ACell>> previous=cursor().getAndUpdate(registry->{
			if (registry==null) return null;
			AVector<ACell> root=registry.get(oldKey);
			if (status(root)!=DriveStatus.LIVE) return registry;
			AVector<ACell> target=registry.get(newKey);
			DriveStatus targetStatus=status(target);
			if (targetStatus==DriveStatus.LIVE || (target!=null && targetStatus!=DriveStatus.DELETED)) return registry;
			AVector<ACell> movedRoot=DLFSNode.withMTime(root,DLFSNode.getMTime(root)).assoc(DLFSNode.POS_UTIME,operationTime);
			AVector<ACell> tombstone=DLFSNode.createEmptyFile(operationTime);
			return registry.assoc(newKey,movedRoot).assoc(oldKey,tombstone);
		});
		if (previous==null || status(previous.get(oldKey))!=DriveStatus.LIVE) return false;
		AVector<ACell> oldTarget=previous.get(newKey);
		DriveStatus targetStatus=status(oldTarget);
		if (targetStatus==DriveStatus.LIVE || (oldTarget!=null && targetStatus!=DriveStatus.DELETED)) return false;
		closeCached(oldKey);
		return true;
	}

	/** Returns sorted drive names belonging to this owner. */
	public List<String> driveNames() {
		AHashMap<AString,AVector<ACell>> registry=cursor().getOrDefault(null);
		if (registry==null || registry.isEmpty()) return List.of();
		List<String> result=new ArrayList<>((int)Math.min(Integer.MAX_VALUE,registry.count()));
		for (AString name: registry.keySet()) {
			if (status(registry.get(name))==DriveStatus.LIVE) result.add(name.toString());
		}
		result.sort(String::compareTo);
		return result;
	}

	/** Returns whether a name is live, deleted, or has never been tracked. */
	public DriveStatus driveStatus(String driveName) {
		if (!DLFSPathValidator.isValidDriveName(driveName)) return DriveStatus.UNTRACKED;
		AHashMap<AString,AVector<ACell>> registry=cursor().getOrDefault(null);
		return status((registry==null)?null:registry.get(Strings.create(driveName)));
	}

	private static DriveStatus status(AVector<ACell> root) {
		if (root==null) return DriveStatus.UNTRACKED;
		if (!DLFSNode.isValidNodeShallow(root)) return DriveStatus.UNTRACKED;
		if (DLFSNode.isDirectory(root)) return DriveStatus.LIVE;
		if (DLFSNode.isRegularFile(root)
				&& DLFSNode.getData(root).count()==0
				&& DLFSNode.getMetadata(root)==null) return DriveStatus.DELETED;
		return DriveStatus.UNTRACKED;
	}

	private static long liveCount(AHashMap<AString,AVector<ACell>> registry) {
		long count=0;
		for (AString name:registry.keySet()) {
			if (status(registry.get(name))==DriveStatus.LIVE) count++;
		}
		return count;
	}

	/**
	 * Returns the caller-controlled write timestamp without modification.
	 * Ordering distinct mutations is the responsibility of the application which
	 * supplies the clock.
	 */
	private CVMLong mutationTimestamp() {
		return clock.get();
	}

	/** Closes the cached view of a name a deletion or rename took away, unless the name is live again. */
	private void closeCached(AString name) {
		drives.computeIfPresent(name,(key,drive)->{
			if (isLive(key)) return drive;
			closeView(drive);
			return null;
		});
	}

	private static void closeView(DLFSDrive drive) {
		try {
			drive.close();
		} catch (IOException e) {
			// DLFS views own no external resources; the lattice mutation succeeded.
		}
	}
	@Override
	public DLFSDrives rebind(AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor) {
		return new DLFSDrives(cursor,persister,DLFSLocation.at(cursor),owner,clock,files,registryReconciler);
	}

	/** Reconciles this component's draft using its domain merge rule. */
	@Override
	protected AHashMap<AString, AVector<ACell>> reconcile(
			AHashMap<AString, AVector<ACell>> base,
			AHashMap<AString, AVector<ACell>> own,
			AHashMap<AString, AVector<ACell>> other) {
		return registryReconciler.merge(base,own,other);
	}
}
