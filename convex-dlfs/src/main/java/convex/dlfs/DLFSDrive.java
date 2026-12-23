package convex.dlfs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.Objects;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Keyword;
import convex.core.data.prim.CVMLong;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.MergeConflictException;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.ProjectionCursor;
import convex.lattice.fs.ADLFSDrive;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLFSView;
import convex.lattice.fs.DLFSLattice;
import convex.lattice.fs.DLFSLocation;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.DLFileSystem;
import convex.lattice.fs.DLPath;
import convex.lattice.fs.impl.DLFSLocal;

/**
 * A working copy of one unsigned {@link DLFSDriveRecord}. The optional owner
 * and name are data. Signing and acceptance of another party's version belong
 * to the enclosing application. {@link #value()} is an immutable snapshot.
 *
 * <p>The filesystem edits only the root directory. A registered drive edits
 * its existing CAD028 slot directly. Its name and any owner DID are derived
 * from the registry. Use {@link #copy()} for independent edits to that identity.</p>
 */
public final class DLFSDrive extends ADLFSDrive<AHashMap<Keyword,ACell>>
		implements TransactionalComponent<AHashMap<Keyword,ACell>,DLFSDrive> {
	private final Persister persister;
	private final DLFSLattice lattice;
	private final DLFSLocation location;
	private final AForkableCursor<AVector<ACell>> directory;
	private final Supplier<CVMLong> initialClock;

	/** Creates an anonymous, in-memory drive. */
	public static DLFSDrive create() {
		return create(Utils::getCurrentTimestampCell);
	}

	/** Creates an anonymous drive with one reading of the supplied clock. */
	public static DLFSDrive create(Supplier<CVMLong> clock) {
		var root=DLFSNode.createDirectory(Objects.requireNonNull(clock.get()));
		return connect(Cursors.root(DLFSDriveRecord.create(root)),null,clock);
	}

	/** Opens an independent working copy of an immutable drive snapshot. */
	public static DLFSDrive fromRecord(AHashMap<Keyword,ACell> record) {
		return wrap(Cursors.root(record));
	}

	/** Opens an existing record on the supplied storage. */
	public static DLFSDrive wrap(AForkableCursor<AHashMap<Keyword,ACell>> storage) {
		return connect(storage,null,Utils::getCurrentTimestampCell);
	}

	/** Binds an existing record directly, with optional incremental blob persistence. */
	public static DLFSDrive connect(AForkableCursor<AHashMap<Keyword,ACell>> storage,Persister persister,
			Supplier<CVMLong> clock) {
		if (!DLFSDriveRecord.isValid(storage.getOrDefault(null))) throw new IllegalArgumentException("Invalid drive record");
		return new DLFSDrive(storage,persister,DLFSLocation.at(storage),clock,
			DLFSLattice.withClock(clock,DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW));
	}

	DLFSDrive(AForkableCursor<AHashMap<Keyword,ACell>> storage,Persister persister,DLFSLocation location,
			Supplier<CVMLong> clock,DLFSLattice lattice) {
		super(storage,record -> record==null?null:DLFSEntry.of(DLFSDriveRecord.root(record)));
		this.persister=persister;
		this.location=location;
		this.lattice=lattice;
		// A live registry already stores the directory. Keep map construction off
		// its file access path. A private record shares the filesystem operation's
		// clock reading and updates both fields in the same atomic write.
		this.directory=cursor() instanceof RegistryDriveCursor slot?slot.directory:
			new DirectoryCursor(cursor());
		this.initialClock=Objects.requireNonNull(clock);
	}

	private static final class DirectoryCursor extends ATransformCursor<AVector<ACell>,AHashMap<Keyword,ACell>> {
		DirectoryCursor(AForkableCursor<AHashMap<Keyword,ACell>> record) { super(record); }

		@Override protected AVector<ACell> view(AHashMap<Keyword,ACell> record) {
			return record==null?null:DLFSDriveRecord.root(record);
		}

		@Override protected AHashMap<Keyword,ACell> write(AHashMap<Keyword,ACell> record,AVector<ACell> root) {
			return DLFSDriveRecord.withRoot(record,root,DLFSNode.getUTime(root));
		}

		// The directory is physically stored. A generic ProjectionCursor would
		// discard the persisted representation. Install the equal root directly
		// so a later rename's timestamp survives and the saved branches can go soft.
		@Override protected AHashMap<Keyword,ACell> persistIn(AHashMap<Keyword,ACell> record,Persister persister) throws IOException {
			if (record==null) return null;
			var root=view(record);
			var saved=persister.persist(root);
			return saved==root?record:record.assoc(DLFSDriveRecord.ROOT,saved);
		}
	}

	@Override protected AForkableCursor<AVector<ACell>> entryCursor(DLPath path) {
		// Only this implementation knows the physical route. Each directory
		// stores an Index in slot zero. PathCursor handles scoped persistence
		// without treating the switch of representation as a filesystem edit.
		ACell[] keys=new ACell[2*path.getNameCount()];
		for (int i=0;i<path.getNameCount();i++) {
			keys[2*i]=CVMLong.create(DLFSNode.POS_DIR);
			keys[2*i+1]=path.getCVMName(i);
		}
		return directory.path(keys);
	}

	/** The immutable CAD028 directory node, independent of the drive's identity. */
	public AVector<ACell> root() {
		return directory.get();
	}

	/** The claimed owner DID or null. */
	public AString owner() {
		return (AString)value().get(DLFSDriveRecord.OWNER);
	}

	/** The name within the owner's namespace, or null for an unnamed drive. */
	public String name() {
		AString name=(AString)value().get(DLFSDriveRecord.NAME);
		return name==null?null:name.toString();
	}

	/** Timestamp of the current drive version. */
	public CVMLong timestamp() {
		return DLFSDriveRecord.timestamp(value());
	}

	/** Assigns or clears the owner claim, preserving the name. */
	public void setOwner(AString owner) {
		DLFSDriveRecord.checkOwner(owner);
		storage.updateAndGet(record -> identify(record,owner,(AString)record.get(DLFSDriveRecord.NAME)));
	}

	/** Assigns or clears the name, preserving the owner claim. */
	public void setName(String name) {
		AString checked=DLFSDriveRecord.checkedName(name);
		storage.updateAndGet(record -> identify(record,(AString)record.get(DLFSDriveRecord.OWNER),checked));
	}

	/** Sets both fields atomically. Null removes the corresponding field. */
	public void setIdentity(AString owner,String name) {
		DLFSDriveRecord.checkOwner(owner);
		AString checked=DLFSDriveRecord.checkedName(name);
		storage.updateAndGet(record -> identify(record,owner,checked));
	}

	private AHashMap<Keyword,ACell> identify(AHashMap<Keyword,ACell> record,AString owner,AString name) {
		if (Utils.equals(owner,record.get(DLFSDriveRecord.OWNER)) && Utils.equals(name,record.get(DLFSDriveRecord.NAME))) return record;
		if (storage instanceof RegistryDriveCursor) throw new IllegalStateException("Registry controls drive identity");
		return DLFSDriveRecord.withIdentity(record,owner,name).assoc(DLFSDriveRecord.TIMESTAMP,now());
	}

	private Supplier<CVMLong> clock() {
		var mounted=(HostedFileSystem)mountedFileSystem();
		return mounted==null?initialClock:mounted.getClock();
	}

	private CVMLong now() { return Objects.requireNonNull(clock().get()); }

	/** This working root and its logical path. */
	public DLFSLocation location() { return location; }

	/** NIO view over this drive, retained across changes of identity. */
	@Override protected DLFileSystem createFileSystem() { return new HostedFileSystem(this,directory,initialClock); }

	@Override public boolean isReadOnly() { return storage.isReadOnly(); }

	/**
	 * Mounts one live directory as a separate read-only filesystem. The view's
	 * value is the selected directory alone. The path stays fixed if the name
	 * is removed or recreated. Mounts have independent lifetimes.
	 */
	public DLFSView<AVector<ACell>> subtree(String path) throws IOException {
		var fileSystem=fileSystem();
		var base=fileSystem.getPath(path).toAbsolutePath().normalize();
		var node=fileSystem.getNode(base);
		if (node==null) throw new NoSuchFileException(path);
		if (!DLFSNode.isDirectory(node)) throw new NotDirectoryException(path);
		var selected=ProjectionCursor.create(directory,root -> {
			try {
				var current=DLFSNode.resolveNode(root,base);
				return DLFSNode.isDirectory(current)?current:null;
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		},(root,value) -> { throw new ReadOnlyFileSystemException(); });
		return new DLFSView<>(selected,DLFSEntry::of);
	}

	/** An independent writable copy sharing the immutable snapshot and persister, with no sync destination. */
	public DLFSDrive copy() { return rebind(Cursors.root(value())); }

	/** Capture the whole record, including identity. NIO is mounted only on demand. */
	@Override public DLFSDrive snapshot() { return rebind(storage.snapshot()); }

	/**
	 * A writable draft whose sync targets this drive. A snapshot refuses
	 * publication, leaving the draft available for further edits or capture.
	 */
	@Override public DLFSDrive fork() { return rebind(storage.fork()); }

	private static final class HostedFileSystem extends DLFSLocal {
		private final DLFSDrive drive;

		HostedFileSystem(DLFSDrive drive,AForkableCursor<AVector<ACell>> root,Supplier<CVMLong> clock) {
			super(DLFS.provider(),null,root,drive.persister,drive.location,clock);
			this.drive=drive;
		}

		@Override public boolean isReadOnly() { return drive.isReadOnly(); }

		@Override public void merge(AVector<ACell> incoming) {
			checkOpen();
			if (!DLFSNode.isValidNodeShallow(incoming) || !DLFSNode.isDirectory(incoming)) return;
			if (drive.storage instanceof RegistryDriveCursor slot) {
				slot.directory.updateAndGet(own -> drive.lattice.merge(own,incoming));
				return;
			}
			drive.storage.updateAndGet(record -> {
				var root=DLFSDriveRecord.root(record);
				var merged=drive.lattice.merge(root,incoming);
				return Utils.equals(root,merged)?record:DLFSDriveRecord.withRoot(record,merged,drive.now());
			});
		}

		@Override public DLFSLocal clone() {
			checkOpen();
			return (DLFSLocal)drive.copy().fileSystem();
		}

		@Override public void sync() {
			checkOpen();
			drive.sync();
		}

		@Override public DLFSLocal fork() {
			checkOpen();
			return (DLFSLocal)drive.fork().fileSystem();
		}
	}

	@Override public DLFSDrive rebind(AForkableCursor<AHashMap<Keyword,ACell>> cursor) {
		return new DLFSDrive(cursor,persister,DLFSLocation.at(cursor),clock(),lattice);
	}

	// Treat owner and name as a pair. Never manufacture an identity from two
	// concurrent changes. Files can still reconcile across a one-sided rename.
	@Override protected AHashMap<Keyword,ACell> reconcile(AHashMap<Keyword,ACell> base,
			AHashMap<Keyword,ACell> own,AHashMap<Keyword,ACell> other) {
		if (Utils.equals(own,base)) return other;
		if (Utils.equals(other,base)) return own;
		if (own==null || other==null) throw new MergeConflictException("Drive removed during editing");
		var mine=attributes(own);
		var theirs=attributes(other);
		var selected=own;
		if (!Utils.equals(mine,theirs)) {
			var before=base==null?null:attributes(base);
			if (Utils.equals(mine,before)) selected=other;
			else if (!Utils.equals(theirs,before)) throw new MergeConflictException("Conflicting drive identities");
		}
		var merged=lattice.merge(base==null?null:DLFSDriveRecord.root(base),DLFSDriveRecord.root(own),DLFSDriveRecord.root(other));
		if (Utils.equals(merged,DLFSDriveRecord.root(selected))) return selected;
		if (Utils.equals(mine,theirs) && Utils.equals(merged,DLFSDriveRecord.root(other))) return other;
		return DLFSDriveRecord.withRoot(selected,merged,now());
	}

	private static AHashMap<Keyword,ACell> attributes(AHashMap<Keyword,ACell> record) {
		return record.dissoc(DLFSDriveRecord.ROOT).dissoc(DLFSDriveRecord.TIMESTAMP);
	}
}
