package convex.lattice.fs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NotDirectoryException;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.function.Consumer;
import java.util.function.Function;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.prim.CVMLong;
import convex.core.store.Persister;
import convex.lattice.Watch;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.fs.impl.ViewFileSystem;

/**
 * A mountable directory component. V is the backing application's
 * state. The entry describes what the mount exposes at that version.
 */
public abstract class ADLFSDrive<V extends ACell> extends ADLFSMountedEntry<V> implements AutoCloseable, DLPath.Mount {
	private final DLPath root=new DLPath(this,DLPath.EMPTY_STRINGS,true);
	private volatile DLFileSystem files;
	private volatile boolean closed;

	protected ADLFSDrive(AForkableCursor<V> storage,Function<V,? extends DLFSSnapshot> projection) {
		super(storage,projection);
	}

	/** Bind the adapter to this component, including its editing policy and draft cursor. */
	protected DLFileSystem createFileSystem() { return new ViewFileSystem(this); }

	/** Existing adapter, or null if no filesystem has been requested. */
	protected final DLFileSystem mountedFileSystem() { return files; }

	public final DLFileSystem fileSystem() {
		var current=files;
		return current==null?mount():current;
	}

	private synchronized DLFileSystem mount() {
		if (closed) throw new ClosedFileSystemException();
		if (files==null) files=createFileSystem();
		return files;
	}

	@Override public final DLPath path() { return root; }
	@Override protected final ADLFSDrive<V> drive() { return this; }
	@Override public boolean isReadOnly() { return true; }

	final void checkOpen() {
		if (!isOpen()) throw new ClosedFileSystemException();
	}

	/** A drive record can delegate all path operations to its directory component. */
	protected ADLFSDrive<?> directory() { return this; }

	/** Override for a structural difference walk over a drive's native storage. */
	protected Watch watchDirectory(DLPath path,Consumer<DLFSChange> listener) {
		return watch((before,after)->{
			try {
				var a=projectDirectory(before.exists()?before.value():null,path);
				var b=projectDirectory(after.exists()?after.value():null,path);
				DLFSChange.visit(a,b,listener);
			} catch (IOException e) {
				listener.accept(DLFSChange.OVERFLOW);
			}
		});
	}

	private DLFSSnapshot projectDirectory(V state,DLPath path) throws IOException {
		var root=projection.apply(state);
		try { return root==null?null:root.resolve(path,0); }
		catch (NotDirectoryException e) { return null; }
	}

	// Entry handles call these with absolute, normalised logical names. A projection
	// can implement edits against its own storage without exporting a native tree.
	protected Persister contentPersister() { return null; }

	/**
	 * Test the condition and replace the file in a single component update.
	 * Supply the current file as a node, or null for absence, and return that
	 * same previous value on success. Throw {@link ConditionFailedException}
	 * on a mismatch. Seekable writes use this check to retry a concurrent edit.
	 * Implementations with a content persister should save data before the update.
	 */
	protected AVector<ACell> install(DLPath path,ABlob data,DLFSCondition condition) throws IOException { throw new ReadOnlyFileSystemException(); }
	protected void setMetadata(DLPath path,ACell metadata) throws IOException { throw new ReadOnlyFileSystemException(); }
	protected void setModified(DLPath path,CVMLong modified) throws IOException { throw new ReadOnlyFileSystemException(); }

	/**
	 * Create exclusively. Return the new node if stored natively. A projection
	 * has no such node, and reading back after the install could see a later edit.
	 */
	protected AVector<ACell> createFile(DLPath path) throws IOException {
		try { install(path,Blob.EMPTY,DLFSCondition.ABSENT); }
		catch (ConditionFailedException e) { throw new FileAlreadyExistsException(path.toString()); }
		return null;
	}
	protected void createDirectory(DLPath path) throws IOException { throw new ReadOnlyFileSystemException(); }
	protected void delete(DLPath path) throws IOException { throw new ReadOnlyFileSystemException(); }
	protected void move(DLPath source,DLPath target,boolean replaceExisting) throws IOException { throw new ReadOnlyFileSystemException(); }

	/** Resolve a logical path against one version, without exporting the tree. */
	protected DLFSSnapshot lookup(DLPath path) throws IOException {
		DLFSSnapshot current;
		try {
			current=entry();
			if (current==null) return null;
			if (!current.isDirectory()) throw new NotDirectoryException("/");
		} catch (IllegalArgumentException e) {
			throw new DLFSCorruptionException("/",e.getMessage());
		}
		try { return current.resolve(path,0); }
		catch (IllegalArgumentException e) { throw new DLFSCorruptionException(path.toString(),e.getMessage()); }
	}

	/**
	 * Component storage for one logical path. A virtual entry has no physical
	 * cell of its own. Only an explicit value request materialises its tree.
	 * Drives storing native nodes can supply their actual path cursor so that
	 * inherited component persistence operates on just that node.
	 */
	protected AForkableCursor<AVector<ACell>> entryCursor(DLPath path) {
		return new ATransformCursor<AVector<ACell>,V>(cursor().readOnly()) {
			@Override protected AVector<ACell> view(V state) {
				var root=projection.apply(state);
				try {
					var entry=root==null?null:root.resolve(path,0);
					return entry==null?null:entry.toNode();
				} catch (IOException e) { throw new UncheckedIOException(e); }
			}

			@Override protected Object viewValue(V state) {
				var node=view(state);
				return node==null?MISSING:node;
			}

			@Override protected V write(V state,AVector<ACell> node) { throw new ReadOnlyCursorException(); }
		};
	}

	/** Physical path for a CAD028 directory tree, including scoped persistence. */
	protected static AForkableCursor<AVector<ACell>> nodeCursor(AForkableCursor<AVector<ACell>> directory,DLPath path) {
		ACell[] keys=new ACell[2*path.getNameCount()];
		for (int i=0;i<path.getNameCount();i++) {
			keys[2*i]=CVMLong.create(DLFSNode.POS_DIR);
			keys[2*i+1]=path.getCVMName(i);
		}
		return directory.path(keys);
	}

	@Override public abstract ADLFSDrive<V> rebind(AForkableCursor<V> cursor);

	@Override public ADLFSDrive<V> snapshot() { return rebind(storage.snapshot()); }

	@Override public ADLFSDrive<V> fork() { return rebind(storage.fork()); }

	public boolean isOpen() {
		var current=files;
		return current==null?!closed:current.isOpen();
	}

	@Override public synchronized void close() throws IOException {
		closed=true;
		if (files!=null) files.close();
	}
}
