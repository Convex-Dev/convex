package convex.lattice.fs.impl;

import static convex.lattice.fs.impl.DLFSDirectory.checkTransferTarget;
import static convex.lattice.fs.impl.DLFSDirectory.copyTimes;
import static convex.lattice.fs.impl.DLFSDirectory.requireParent;
import static convex.lattice.fs.impl.DLFSDirectory.resolveValidUnchecked;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.DirectoryStream.Filter;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Cells;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.prim.CVMLong;
import convex.core.store.MemoryStore;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.ForkedCursor;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSCondition;
import convex.lattice.fs.DLFSLattice;
import convex.lattice.fs.DLFSLocation;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.DLFSProvider;
import convex.lattice.fs.DLFileSystem;
import convex.lattice.fs.DLPath;

/**
 * Java NIO adapter over a native directory component. Channels and directory
 * streams can access the same cursor directly for incremental writes and reads.
 */
public class DLFSLocal extends DLFileSystem {

	private final DLFSDirectory directory;
	// Cursor for filesystem root node. This may be a path into a bigger lattice
	private final AForkableCursor<AVector<ACell>> rootCursor;
	// Persists file content as it is written, or null to keep it in memory
	private final Persister persister;
	private final DLFSLocation location;

	/** Returns the supplier used for local mutation timestamps. */
	public Supplier<CVMLong> getClock() { return directory.getClock(); }

	/**
	 * Supplies mutation time. Existing forks and clones retain their own supplier;
	 * a shared dynamic supplier must support concurrent use. Merge never reads it.
	 */
	public void setClock(Supplier<CVMLong> clock) {
		directory.setClock(clock);
	}

	public DLFSLocal(DLFSProvider dlfsProvider, String uriPath, AVector<ACell> rootNode) {
		this(dlfsProvider,uriPath,Cursors.root(rootNode),null);
	}

	/**
	 * Creates a DLFSLocal backed by a lattice cursor (which may be a path into a larger lattice).
	 * File data remains heap-backed; use {@link #create(DLFSProvider, String, AForkableCursor, Persister)}
	 * for incremental blob persistence.
	 *
	 * @param dlfsProvider Provider for this filesystem
	 * @param uriPath URI path (may be null)
	 * @param cursor Lattice cursor pointing to the DLFS tree
	 */
	public DLFSLocal(DLFSProvider dlfsProvider, String uriPath, AForkableCursor<AVector<ACell>> cursor) {
		this(dlfsProvider,uriPath,cursor,null);
	}

	/**
	 * Creates a cursor-backed view which checkpoints blob branches through the
	 * supplied persister when non-null. Intended for adapters which may also operate detached.
	 */
	protected DLFSLocal(DLFSProvider dlfsProvider, String uriPath,
			AForkableCursor<AVector<ACell>> cursor, Persister persister) {
		this(dlfsProvider,uriPath,cursor,persister,DLFSLocation.at(cursor));
	}

	/** Binds a NIO view to the working location known by its domain component. */
	protected DLFSLocal(DLFSProvider dlfsProvider,String uriPath,
			AForkableCursor<AVector<ACell>> cursor,Persister persister,DLFSLocation location) {
		this(dlfsProvider,uriPath,cursor,persister,location,Utils::getCurrentTimestampCell);
	}

	/** Binds a NIO view to its component's location, persister and mutation clock. */
	protected DLFSLocal(DLFSProvider dlfsProvider,String uriPath,
			AForkableCursor<AVector<ACell>> cursor,Persister persister,DLFSLocation location,Supplier<CVMLong> clock) {
		this(dlfsProvider,uriPath,new DLFSDirectory(cursor,persister,clock),location);
	}

	/** Adapt the existing component so changes of clock apply to both entry points. */
	protected DLFSLocal(DLFSProvider dlfsProvider,String uriPath,DLFSDirectory directory,DLFSLocation location) {
		super(dlfsProvider,uriPath);
		this.directory=directory;
		this.rootCursor=directory.rootCursor();
		this.persister=directory.contentPersister();
		this.location=java.util.Objects.requireNonNull(location);
	}

	@Override public boolean isReadOnly() { return rootCursor.isReadOnly(); }

	@Override public boolean isSameDrive(DLFileSystem other) {
		return other instanceof DLFSLocal local && location.equals(local.location);
	}

	/** Creates a view with an explicit component location and optional blob persister. */
	public static DLFSLocal create(DLFSProvider provider,String uriPath,
			AForkableCursor<AVector<ACell>> cursor,Persister persister,DLFSLocation location) {
		return new DLFSLocal(provider,uriPath,cursor,persister,location);
	}

	/**
	 * Creates a cursor-backed view with incremental blob persistence through the
	 * supplied persister. The caller keeps its store open while the view is in use.
	 *
	 * @param dlfsProvider DLFS provider
	 * @param uriPath URI path (may be null)
	 * @param cursor Cursor pointing to the DLFS tree
	 * @param persister Persister used for streamed blob persistence
	 * @return Store-backed filesystem view
	 */
	public static DLFSLocal create(DLFSProvider dlfsProvider, String uriPath,
			AForkableCursor<AVector<ACell>> cursor, Persister persister) {
		if (persister==null) throw new IllegalArgumentException("DLFS persister must not be null");
		return new DLFSLocal(dlfsProvider,uriPath,cursor,persister);
	}

	public static DLFSLocal create(DLFSProvider provider) {
		return new DLFSLocal(provider,null,DLFSNode.createDirectory(CVMLong.ZERO));
	}

	@Override
	public AVector<ACell> getNode(DLPath path) throws IOException {
		DLPath target=lookupPath(path);
		return DLFSNode.resolveNode(rootCursor.get(),target);
	}

	@Override public void setTimes(DLPath path,FileTime modified,FileTime accessed,FileTime created) throws IOException {
		DLPath target=lookupPath(path);
		// Access and creation times are unsupported. Ignore them without a lattice write.
		if (modified==null) return;
		directory.setModified(target,CVMLong.create(modified.toMillis()));
	}

	@Override public void setMetadata(DLPath path,ACell metadata) throws IOException {
		directory.setMetadata(lookupPath(path),metadata);
	}

	/**
	 * Returns the underlying cursor. Applications control mutation time with
	 * {@link #setClock(Supplier)} or supply a clock when constructing a domain adapter.
	 *
	 * @return cursor holding this drive's root node
	 */
	public AForkableCursor<AVector<ACell>> getCursor() {
		return rootCursor;
	}

	// Time comes from the configured policy. DLFS never advances it implicitly.
	protected CVMLong currentTimestamp() {
		return getClock().get();
	}

	@Override
	protected DLDirectoryStream newDirectoryStream(DLPath dir, Filter<? super Path> filter) throws IOException {
		// A readable index remains listable even if its directory header is damaged.
		DLPath target=lookupPath(dir);
		var raw=DLFSNode.resolveRaw(rootCursor.get(),target);
		if (raw==null) throw new NoSuchFileException(dir.toString());
		Index<?,?> entries=DLFSNode.checkedDirectoryEntries(raw,target);
		return DLDirectoryStream.create(dir,entries,filter);
	}

	@Override
	public SeekableByteChannel newByteChannel(DLPath path, Set<? extends OpenOption> options, FileAttribute<?>[] attrs) throws IOException {
		return DLFileChannel.create(this,options,lookupPath(path));
	}

	/**
	 * Checkpoints immutable blob branches through this filesystem's persister, if any. Part
	 * of the channel write protocol; subclasses may override it to apply their own
	 * persistence policy.
	 */
	protected ABlob checkpointBlob(ABlob data) throws IOException {
		return (persister==null)?data:persister.persist(data);
	}

	/**
	 * Atomically transforms the latest file data across all views of this drive.
	 * The new content is prepared, and checkpointed, outside the cursor's update, and
	 * installed by an update function, so the drive around it is built on the cells
	 * the cursor holds. A changed root with unchanged file data redoes only the
	 * install; a change to this file's data prepares the content again. A transform
	 * that leaves the content equal changes nothing.
	 */
	AVector<ACell> updateFileData(DLPath path, UnaryOperator<ABlob> transform,
			CVMLong operationTime, boolean checkpoint) throws IOException {
		checkOpen();
		while (true) {
			AVector<ACell> node=DLFSNode.resolveValidPath(rootCursor.get(),path);
			ABlob data=(node==null)?null:DLFSNode.getData(node);
			if (data==null) throw new NoSuchFileException(path.toString());
			ABlob prepared=transform.apply(data);
			if (Utils.equals(prepared,data)) return node;
			if (checkpoint) prepared=checkpointBlob(prepared);
			AVector<ACell> updated=installFileData(path,data,prepared,operationTime);
			if (updated!=null) return updated;
		}
	}

	/**
	 * Installs content prepared from a file's data, if the drive still holds the very
	 * cells it was prepared from. The prepared content shares those cells, so it goes
	 * in only over them: equal data in other cells means the cursor was switched to
	 * persisted ones, and content built on the old ones would put them back in memory.
	 *
	 * @return The file's new node, or null if its data is no longer those cells
	 */
	private AVector<ACell> installFileData(DLPath path,ABlob from,ABlob prepared,CVMLong operationTime) throws IOException {
		// Set by every run of the update function, so it reflects the run that landed
		AtomicReference<AVector<ACell>> installed=new AtomicReference<>();
		try {
			rootCursor.updateAndGet(root -> {
				AVector<ACell> node=resolveValidUnchecked(root,path);
				if (node==null || DLFSNode.getData(node)!=from) {
					installed.set(null);
					return root;
				}
				AVector<ACell> updated=DLFSNode.withData(node,prepared,operationTime);
				installed.set(updated);
				return DLFSNode.updateNode(root,path,updated,operationTime);
			});
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
		return installed.get();
	}

	@Override
	public AVector<ACell> install(DLPath path, ABlob content, DLFSCondition condition) throws IOException {
		DLPath target=lookupPath(path);
		if (target.getNameCount()==0) throw new FileSystemException(target.toString(),null,"Cannot install over the DLFS root");
		return directory.installPrepared(target,checkpointBlob(content),condition);
	}

	@Override
	protected Persister getContentPersister() {
		return persister;
	}

	@Override
	protected DLPath createDirectory(DLPath dir, FileAttribute<?>[] attrs) throws IOException {
		directory.createDirectory(lookupPath(dir));
		return dir;
	}

	@Override
	public AVector<ACell> createFile(DLPath path) throws IOException {
		return directory.createFile(lookupPath(path));
	}

	@Override
	public void delete(DLPath path) throws IOException {
		directory.delete(lookupPath(path));
	}

	@Override
	public void copy(DLPath source, DLPath target, boolean recursive) throws IOException {
		copy(source,target,recursive,false);
	}

	@Override
	public void copy(DLPath source, DLPath target, boolean recursive, boolean replaceExisting) throws IOException {
		copy(source,target,recursive,replaceExisting,false);
	}

	@Override
	public void copy(DLPath source,DLPath target,boolean recursive,boolean replaceExisting,boolean copyAttributes) throws IOException {
		checkOpen();
		if (!target.getFileSystem().isOpen()) throw new ClosedFileSystemException();
		if (!isSameDrive(target.getFileSystem())) {
			transfer(source,target,recursive,replaceExisting,false,copyAttributes);
			return;
		}
		DLPath src=lookupPath(source);
		DLPath dst=localPath(target);
		if (src.getNameCount()==0) throw new FileSystemException(src.toString(),dst.toString(),"Cannot copy the DLFS root");
		if (dst.getNameCount()==0) throw new FileAlreadyExistsException(dst.toString());

		CVMLong utime=currentTimestamp();
		try {
			rootCursor.updateAndGet(root->{
				AVector<ACell> sourceNode=resolveNodeUnchecked(root,src);
				if (sourceNode==null) throw new UncheckedIOException(new NoSuchFileException(src.toString()));
				if (src.equals(dst)) return root;
				checkTransferTarget(root,dst,replaceExisting);
				AVector<ACell> copiedNode=copyTimes(copyNode(sourceNode,recursive),utime,copyAttributes);
				return DLFSNode.updateEntry(root,dst,copiedNode,utime);
			});
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
	}

	@Override
	public void move(DLPath source, DLPath target) throws IOException {
		move(source,target,false);
	}

	@Override
	public void move(DLPath source, DLPath target, boolean replaceExisting) throws IOException {
		checkOpen();
		// A cross-drive move publishes the destination before deleting the
		// source. Reject a known read-only source before either step.
		if (isReadOnly()) throw new ReadOnlyFileSystemException();
		if (!target.getFileSystem().isOpen()) throw new ClosedFileSystemException();
		if (!isSameDrive(target.getFileSystem())) {
			transfer(source,target,true,replaceExisting,true,true);
			return;
		}
		directory.move(lookupPath(source),localPath(target),replaceExisting);
	}

	/** Copies one immutable snapshot, then conditionally removes precisely that source. */
	private void transfer(DLPath source,DLPath target,boolean recursive,boolean replaceExisting,boolean move,boolean copyAttributes) throws IOException {
		DLPath src=lookupPath(source);
		DLPath dst=target.toAbsolutePath().normalize();
		if (src.getNameCount()==0) throw new FileSystemException(src.toString(),dst.toString(),"Cannot transfer the DLFS root");
		if (dst.getNameCount()==0) throw new FileAlreadyExistsException(dst.toString());
		if (!(dst.getFileSystem() instanceof DLFSLocal destination)) {
			throw new FileSystemException(src.toString(),dst.toString(),"Unsupported DLFS destination implementation");
		}
		AVector<ACell> snapshot=DLFSNode.resolveValidPath(rootCursor.get(),src);
		if (snapshot==null) throw new NoSuchFileException(src.toString());
		// Reject obvious target failures before copying any potentially large stored graph.
		destination.checkReceive(dst,replaceExisting);
		destination.receive(dst,copyNode(snapshot,recursive),replaceExisting,copyAttributes,persister!=null);
		try {
			if (move) {
				CVMLong deletionTime=currentTimestamp();
				rootCursor.updateAndGet(root->{
					if (!Utils.equals(snapshot,resolveValidUnchecked(root,src))) {
						throw new UncheckedIOException(new FileSystemException(src.toString(),dst.toString(),
							"Source changed during move; destination copy retained"));
					}
					return DLFSNode.deleteNode(root,src,deletionTime);
				});
			}
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
	}

	/** Fails if the target cannot currently accept an entry. The install checks again. */
	void checkReceive(DLPath dst,boolean replaceExisting) throws IOException {
		checkOpen();
		if (isReadOnly()) throw new ReadOnlyFileSystemException();
		try { checkTransferTarget(rootCursor.get(),dst,replaceExisting); }
		catch (UncheckedIOException e) { throw e.getCause(); }
	}

	/**
	 * Installs a node read from another filesystem in one atomic update.
	 * @param storeBacked True if the node may hold cells from a store this drive does not own
	 */
	void receive(DLPath dst,AVector<ACell> node,boolean replaceExisting,boolean copyAttributes,boolean storeBacked) throws IOException {
		CVMLong time=currentTimestamp();
		AVector<ACell> copied=copyTimes(node,time,copyAttributes);
		// Bind the copy to this drive's store before publication; cells already
		// there are found, not written again. A heap-only drive needs direct refs,
		// so closing the source's store cannot lose data.
		if (persister!=null) {
			copied=persister.persist(copied);
		} else if (storeBacked) {
			copied=new MemoryStore().persist(copied);
		}
		AVector<ACell> prepared=copied;
		try {
			rootCursor.updateAndGet(root->{
				checkTransferTarget(root,dst,replaceExisting);
				return DLFSNode.updateEntry(root,dst,prepared,time);
			});
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
	}

	@Override
	public AVector<ACell> updateNode(DLPath dir, AVector<ACell> newNode) throws IOException {
		return updateNode(dir,newNode,currentTimestamp());
	}

	/** Updates a node using one timestamp already resolved for the logical operation. */
	AVector<ACell> updateNode(DLPath dir, AVector<ACell> newNode,
			CVMLong operationTime) throws IOException {
		DLPath target=lookupPath(dir);
		if (newNode!=null && !DLFSNode.isValidNodeShallow(newNode)) throw new IllegalArgumentException("Invalid replacement DLFS node");
		try {
			rootCursor.updateAndGet(rootNode->{
				if (target.getNameCount()!=0) requireParent(rootNode,target);
				return DLFSNode.updateNode(rootNode,target,newNode,operationTime);
			});
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
		return newNode;
	}

	@Override
	protected void checkAccess(DLPath path) throws IOException {
		requireNode(path);
	}

	// Keep native access checks allocation-free and native stat at one result object.
	private AVector<ACell> requireNode(DLPath path) throws IOException {
		var node=getNode(path);
		if (node==null) throw new NoSuchFileException(path.toString());
		return node;
	}

	@Override public DLFSFileAttributes getFileAttributes(DLPath path) throws IOException {
		return DLFSFileAttributes.create(requireNode(path));
	}

	@Override
	public Hash getRootHash() {
		checkOpen();
		return Cells.getHash(rootCursor.get());
	}

	@Override
	public void merge(AVector<ACell> other) {
		checkOpen();
		// The local filesystem merges values. Hosted components own incoming admission.
		rootCursor.updateAndGet(own -> DLFSLattice.INSTANCE.merge(own,other));
	}

	/** Creates a forked view sharing this filesystem's persister, if any. */
	@Override
	public DLFSLocal fork() {
		checkOpen();
		var working=rootCursor.fork();
		return new WorkingFileSystem(provider(),uriPath,working,persister,getClock());
	}

	/** NIO view owning an independent publication boundary. */
	private static final class WorkingFileSystem extends DLFSLocal {
		private final ForkedCursor<AVector<ACell>> working;

		WorkingFileSystem(DLFSProvider provider,String uriPath,
				ForkedCursor<AVector<ACell>> working,Persister persister,Supplier<CVMLong> clock) {
			super(provider,uriPath,working,persister,DLFSLocation.at(working),clock);
			this.working=working;
		}

		/** Publishes by the drive lattice's join where both sides changed. */
		@Override public void sync() {
			checkOpen();
			working.reconcile(DLFSLattice.INSTANCE);
		}
	}

	@Override
	public void sync() {
		checkOpen();
		// A live view is already updated. Only independent working views publish.
	}

	/** Creates an independent snapshot of the current state, checkpointing through the same persister, if any. */
	@Override
	public DLFSLocal clone() {
		checkOpen();
		AVector<ACell> root=rootCursor.get();
		AForkableCursor<AVector<ACell>> cursor=Cursors.root(root);
		return new DLFSLocal(provider(),uriPath,cursor,persister,DLFSLocation.at(cursor),getClock());
	}

	private static AVector<ACell> resolveNodeUnchecked(AVector<ACell> root, DLPath path) {
		try {
			return DLFSNode.resolveNode(root,path);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
