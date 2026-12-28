package convex.lattice.fs;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryStream.Filter;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.ProviderMismatchException;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.WatchService;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Cells;
import convex.core.data.Hash;
import convex.core.data.prim.CVMLong;
import convex.core.data.util.BlobOutputStream;
import convex.core.store.MemoryStore;
import convex.core.store.Persister;
import convex.lattice.fs.impl.DLDirectoryStream;
import convex.lattice.fs.impl.DLFSFileAttributes;
import convex.lattice.fs.impl.DLFileChannel;

/**
 * NIO adapter for a directory tree. Reads use one {@link DLFSSnapshot} per
 * lookup and edits go through the bound component. Native implementations can
 * use stored nodes directly for live channels and directory recovery.
 */
public abstract class DLFileSystem extends FileSystem implements Cloneable, DLPath.Mount {
	@Override public final DLFileSystem fileSystem() { return this; }

	/** Bytes written per channel between blob checkpoints, including overwrites. */
	public static final int BLOB_PERSIST_INTERVAL = (int) BlobOutputStream.DEFAULT_PERSIST_INTERVAL;

	static final String SEP = "/";

	private static final Set<String> SUPPORTED_FILE_ATTRIBUTE_SET = Collections.singleton("basic");

	protected final DLFSProvider provider;
	protected final ADLFSDrive<?> drive;
	private volatile boolean open = true;
	private Set<DLWatchService> watchers;
	
	// Singleton root / empty paths
	protected final DLPath root=new DLPath(this,DLPath.EMPTY_STRINGS,true);
	protected final DLPath emptyPath=new DLPath(this);

	protected final String uriPath;
	
	protected DLFileSystem(DLFSProvider dlfsProvider, String uriPath) {
		this(dlfsProvider,uriPath,null);
	}

	protected DLFileSystem(DLFSProvider dlfsProvider,String uriPath,ADLFSDrive<?> drive) {
		this.provider=dlfsProvider;
		this.uriPath=uriPath;
		this.drive=drive;
	}

	@Override
	public DLFSProvider provider() {
		return provider;
	}

	/** Whether both views address the same working drive, rather than equal snapshots. */
	public boolean isSameDrive(DLFileSystem other) {
		return this==other;
	}

	/** Native drives identify a file by location. A mount may also recognise aliases. */
	protected boolean isSameFile(DLPath first,DLPath second) throws IOException {
		checkAccess(first);
		second.getFileSystem().checkAccess(second);
		DLPath local=localPath(second);
		return local!=null && first.absoluteNormal().equals(local);
	}

	/** Resolve a path in this mount, reusing the parsed names and normalised path. */
	protected final DLPath lookupPath(DLPath path) {
		checkOpen();
		if (path.getFileSystem()!=this) throw new ProviderMismatchException();
		return path.absoluteNormal();
	}

	/**
	 * Return an absolute, normalised path on this handle, or null if the path
	 * belongs to another working drive. Both handles must be open. No entry
	 * lookup is needed, so a proposed destination can be compared with a source
	 * or an authorised subtree before it exists. Permissions remain the caller's
	 * responsibility.
	 */
	public final DLPath localPath(DLPath path) {
		checkOpen();
		var other=path.getFileSystem();
		if (other!=this) {
			other.checkOpen();
			if (!isSameDrive(other)) return null;
		}
		return path.absoluteNormal().on(this);
	}

	/** Closes this view and its I/O handles without publishing or closing the store. */
	@Override
	public void close() throws IOException {
		Set<DLWatchService> active;
		synchronized (this) {
			open=false;
			active=watchers;
			watchers=null;
		}
		if (active!=null) active.forEach(DLWatchService::close);
	}

	/** Rejects I/O through this view after close, including through existing paths. */
	protected final void checkOpen() {
		if (!open) throw new java.nio.file.ClosedFileSystemException();
	}
	
	@Override
	public boolean isOpen() {
		return open;
	}

	@Override
	public boolean isReadOnly() {
		return drive==null || drive.isReadOnly();
	}

	/** Resolve the component's editing policy once per operation, without binding a child handle. */
	protected ADLFSDrive<?> edits() {
		checkOpen();
		if (drive==null || isReadOnly()) throw new ReadOnlyFileSystemException();
		return drive.directory();
	}

	@Override
	public String getSeparator() {
		return SEP;
	}

	@Override
	public Iterable<Path> getRootDirectories() {
		return Collections.singletonList(root);
	}

	@Override
	public Iterable<FileStore> getFileStores() {
		// TODO should we have special stores?
		return Collections.emptyList();
	}

	@Override
	public Set<String> supportedFileAttributeViews() {
		return SUPPORTED_FILE_ATTRIBUTE_SET;
	}

	@Override
	public DLPath getPath(String first, String... more) {
		checkOpen();
		String fullPath=first;
		if ((more!=null)&&(more.length>0)) {
			fullPath=fullPath+SEP+String.join(SEP,more);
		}
		return DLPath.create(this,fullPath);
	}

	@Override
	public PathMatcher getPathMatcher(String syntaxAndPattern) {
		throw new UnsupportedOperationException("DLFS path matchers are not implemented");
	}

	@Override
	public UserPrincipalLookupService getUserPrincipalLookupService() {
		throw new UnsupportedOperationException();
	}

	/** Experimental. Creates a watch service for directories on this DLFS mount. */
	@Override
	public synchronized WatchService newWatchService() throws IOException {
		checkOpen();
		if (drive==null) throw new UnsupportedOperationException("A supplier has no stable watch location");
		if (watchers==null) watchers=new HashSet<>();
		var watcher=new DLWatchService(this);
		watchers.add(watcher);
		return watcher;
	}

	synchronized void removeWatcher(DLWatchService watcher) {
		if (watchers!=null) watchers.remove(watcher);
	}

	/**
	 * Gets the unique root path for this FileSystem
	 * @return Path instance to root
	 */
	public DLPath getRoot() {
		return root;
	}
	
	/**
	 * Gets an empty path for this FileSystem
	 * @return empty path instance
	 */
	public DLPath getEmptyPath() {
		return emptyPath;
	}

	/**
	 * Implementation for delegation by DLFSProvider
	 * @param path Path for new file
	 * @param options Options for file creation
	 * @param attrs File attributes
	 * @return ByteChannel instance
	 * @throws IOException In case of IO Error
	 */
	public SeekableByteChannel newByteChannel(DLPath path, Set<? extends OpenOption> options, FileAttribute<?>[] attrs) throws IOException {
		return DLFileChannel.create(lookupPath(path),options);
	}

	/**
	 * Installs content as a file in one atomic update of the drive, if the
	 * condition holds for the file's current entry. Readers see the old file or
	 * the new one, never part of either. The parent directory must exist.
	 *
	 * <p>A new file gets a fresh entry. An existing file keeps its metadata and
	 * any unknown trailing fields; its content and content time change. A deleted
	 * name counts as absent. The content is saved through the drive's persister, if any,
	 * before the update, so a retry under contention redoes only the install.</p>
	 *
	 * @param path File to write, in this filesystem
	 * @param content Complete new content
	 * @param condition Condition on the current entry
	 * @return The entry replaced, or null if the file was created
	 * @throws ConditionFailedException If the condition does not hold; nothing changes
	 * @throws IOException If the parent is missing or not a directory, the path is a directory, or in case of other IO error
	 */
	public AVector<ACell> install(DLPath path, ABlob content, DLFSCondition condition) throws IOException {
		return edits().install(lookupPath(path),content,condition);
	}

	/**
	 * Gets the persister that saves file content as it is written
	 * @return Persister, or null to keep content in memory
	 */
	protected Persister getContentPersister() { return edits().contentPersister(); }

	/**
	 * Creates a writer for a new version of a file. Nothing is visible until
	 * {@link DLFileWriter#commit()}, which installs the content subject to the
	 * condition; closing without commit discards it.
	 *
	 * @param path File to write, in this filesystem
	 * @param condition Condition on the file's entry when committing
	 * @return New writer
	 */
	public DLFileWriter newWriter(DLPath path, DLFSCondition condition) {
		checkOpen();
		if (path.getFileSystem()!=this) throw new IllegalArgumentException("Path belongs to another filesystem");
		// The unfinished blob lives outside the component cursor. Persist its
		// branches as it grows so Etch can release them before the atomic install.
		// Persisting the drive at the end would miss this peak in working memory.
		return new DLFileWriter(BlobOutputStream.create(getContentPersister()),data -> install(path,data,condition));
	}

	/**
	 * Writes a file from a stream, publishing it only if the stream ends cleanly.
	 *
	 * @param path File to write, in this filesystem
	 * @param in Stream of complete new content
	 * @param condition Condition on the file's entry when the stream ends
	 * @return The entry replaced, or null if the file was created
	 * @throws ConditionFailedException If the condition does not hold; nothing changes
	 * @throws IOException If the stream fails, or in case of other IO error; nothing changes
	 */
	public AVector<ACell> write(DLPath path, InputStream in, DLFSCondition condition) throws IOException {
		try (DLFileWriter writer=newWriter(path,condition)) {
			in.transferTo(writer);
			return writer.commit();
		}
	}

	/**
	 * Replaces a complete file in one atomic update.
	 *
	 * @param path File to write, in this filesystem
	 * @param data Complete new content, copied
	 * @return true if the file was created, false if it replaced an existing file
	 * @throws IOException If the parent is missing or not a directory, the path is a directory, or in case of other IO error
	 */
	public final boolean writeAllBytes(DLPath path, byte[] data) throws IOException {
		return write(path,new ByteArrayInputStream(data),DLFSCondition.ANY)==null;
	}

	/**
	 * Implementation for delegation by DLFSProvider
	 * @return Directory stream
	 */
	protected DLDirectoryStream newDirectoryStream(DLPath dir, Filter<? super Path> filter) throws IOException {
		var entry=requireEntry(dir);
		if (!entry.isDirectory()) throw new NotDirectoryException(dir.toString());
		return DLDirectoryStream.listing(dir,entry.names(),filter);
	}

	public DLFSFileAttributes getFileAttributes(DLPath path) throws IOException {
		return DLFSFileAttributes.fromEntry(requireEntry(path));
	}

	/** Sets independent NIO file times using the filesystem's mutation policy. */
	public void setTimes(DLPath path,FileTime modified,FileTime accessed,FileTime created) throws IOException {
		var directory=edits();
		var target=lookupPath(path);
		if (modified!=null) directory.setModified(target,CVMLong.create(modified.toMillis()));
	}

	/** Replace opaque entry metadata, retaining the content modification time. */
	public void setMetadata(DLPath path,ACell metadata) throws IOException {
		edits().setMetadata(lookupPath(path),metadata);
	}

	/** Read a single version without materialising descendants of a virtual directory. */
	public DLFSSnapshot entry(DLPath path) throws IOException {
		return resolveEntry(lookupPath(path));
	}

	/** Receives an absolute, normalised path in this mount. Native drives already have a node. */
	protected DLFSSnapshot resolveEntry(DLPath path) throws IOException {
		try {
			return drive==null?DLFSEntry.of(getNode(path)):drive.directory().lookup(path);
		} catch (UncheckedIOException e) { throw e.getCause(); }
	}

	protected final DLFSSnapshot requireEntry(DLPath path) throws IOException {
		var entry=entry(path);
		if (entry==null) throw new NoSuchFileException(path.toString());
		return entry;
	}

	/**
	 * Gets DLFS node for the given path
	 * @param path Path for which to obtain DLFSNode
	 * @return DLFS node, or null if does not exist
	 */
	public abstract AVector<ACell> getNode(DLPath path) throws IOException;

	/**
	 * Implementation for delegation by DLFSProvider, create a directory
	 * @return
	 * @throws IOException 
	 */
	protected DLPath createDirectory(DLPath dir, FileAttribute<?>[] attrs) throws IOException {
		edits().createDirectory(lookupPath(dir));
		return dir;
	}

	/**
	 * Implementation for DLFSProvider delegation
	 * @param path
	 * @throws IOException 
	 */
	protected void checkAccess(DLPath path) throws IOException {
		requireEntry(path);
	}

	public void delete(DLPath path) throws IOException {
		edits().delete(lookupPath(path));
	}

	/** Select the copy depth before rendering a view. Only recursive copies need a finite subtree. */
	protected static AVector<ACell> copyNode(DLFSSnapshot entry,boolean recursive) {
		if (entry instanceof NodeEntry nativeEntry) return copyNode(nativeEntry.node(),recursive);
		return recursive?entry.toNode():NodeMaterialiser.shallow(entry);
	}

	/** Preserve native extension fields while omitting both children and tombstones on a shallow copy. */
	protected static AVector<ACell> copyNode(AVector<ACell> node,boolean recursive) {
		return !recursive && DLFSNode.isDirectory(node)?DLFSNode.withoutChildren(node):node;
	}

	/**
	 * Copies a node within this drive.
	 *
	 * @param source source path
	 * @param target target path
	 * @param recursive true to copy a complete directory subtree
	 * @throws IOException if the copy cannot be completed
	 */
	public void copy(DLPath source, DLPath target, boolean recursive) throws IOException {
		copy(source,target,recursive,false);
	}

	/**
	 * Copies a node within this drive, optionally replacing an existing target.
	 *
	 * @param source source path
	 * @param target target path
	 * @param recursive true to copy a complete directory subtree
	 * @param replaceExisting true to replace an existing target
	 * @throws IOException if the copy cannot be completed
	 */
	public void copy(DLPath source, DLPath target, boolean recursive, boolean replaceExisting) throws IOException {
		copy(source,target,recursive,replaceExisting,false);
	}

	/** Copies with optional preservation of independent file timestamps. */
	public void copy(DLPath source,DLPath target,boolean recursive,boolean replaceExisting,boolean copyAttributes) throws IOException {
		var destination=target.getFileSystem();
		var dst=destination.lookupPath(target);
		if (destination.isReadOnly()) throw new ReadOnlyFileSystemException();
		var entry=requireEntry(source);
		if (lookupPath(source).equals(localPath(dst))) return;
		if (dst.getNameCount()==0) throw new FileAlreadyExistsException(dst.toString());
		if (copyAttributes) throw new UnsupportedOperationException("Cannot install attributes with projected content");
		if (entry.isDirectory()) {
			if (recursive) throw new UnsupportedOperationException("Cannot install a projected subtree");
			destination.edits().createDirectory(dst);
			return;
		}
		ABlob data=entry.data();
		// A heap-only destination must remain readable after the source store closes.
		if (destination!=this && destination.getContentPersister()==null) data=new MemoryStore().persist(data);
		try {
			destination.install(dst,data,replaceExisting?DLFSCondition.ABSENT_OR_REGULAR_FILE:DLFSCondition.ABSENT);
		} catch (ConditionFailedException e) { throw new FileAlreadyExistsException(dst.toString()); }
	}

	/**
	 * Moves a node within this drive.
	 *
	 * @param source source path
	 * @param target target path
	 * @throws IOException if the move cannot be completed
	 */
	public void move(DLPath source, DLPath target) throws IOException {
		move(source,target,false);
	}

	/**
	 * Moves a node within this drive, optionally replacing an existing target.
	 *
	 * @param source source path
	 * @param target target path
	 * @param replaceExisting true to replace an existing target
	 * @throws IOException if the move cannot be completed
	 */
	public void move(DLPath source, DLPath target, boolean replaceExisting) throws IOException {
		var src=lookupPath(source);
		// A transfer may publish a destination before deleting the source.
		if (isReadOnly()) throw new ReadOnlyFileSystemException();
		var dst=localPath(target);
		if (dst==null) moveAcrossDrives(src,target,replaceExisting);
		else edits().move(src,dst,replaceExisting);
	}

	/** A cross-drive move needs a conditional delete of the captured source version. */
	protected void moveAcrossDrives(DLPath source,DLPath target,boolean replaceExisting) throws IOException {
		throw new FileSystemException(source.toString(),target.toString(),"Cannot move between these drives");
	}

	public Hash getRootHash() {
		try {
			return Cells.getHash(requireEntry(root).toNode());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	public Hash getNodeHash(DLPath p) throws IOException {
		AVector<ACell> node=getNode(p);
		if (node==null) return null;
		return Cells.getHash(node);
	}

	/**
	 * Creates an empty file exclusively.
	 * @param path Path for which to create DLFSNode
	 * @return New file node, or null for a projection with no stored node
	 * @throws IOException In event of IOError
	 */
	public AVector<ACell> createFile(DLPath path) throws IOException {
		return edits().createFile(lookupPath(path));
	}

	/**
	 * Updates a node, returning the new node 
	 * @param path Path for which to update DLFSNode
	 * @param newNode NEw node to put in place
	 * @return The new node
	 */
	public abstract AVector<ACell> updateNode(DLPath path, AVector<ACell> newNode) throws IOException;
	

	/**
	 * Merges another DLFS drive into this one
	 * @param other Root node of other DLFS drive
	 */
	public abstract void merge(AVector<ACell> other);

	public void replicate(DLFileSystem other) throws IOException {
		merge(other.getNode(other.getRoot()));
	}

	/**
	 * Creates an independent fork for isolated batch operations.
	 * Changes to the fork do not affect this filesystem until {@link #sync()}
	 * is called on the fork.
	 * @return A new forked filesystem with its own local cursor
	 */
	public abstract DLFileSystem fork();

	/**
	 * Syncs local changes back to the parent cursor using lattice merge.
	 * Only meaningful on forked filesystems — calling on a root filesystem is a no-op.
	 */
	public abstract void sync();

	@Override
	public abstract DLFileSystem clone();
	
}
