package convex.lattice.fs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.NotDirectoryException;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.function.Function;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.prim.CVMLong;
import convex.core.store.Persister;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.cursor.ReadOnlyCursorException;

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

	/** The default NIO adapter exposes a read-only projection on first use. */
	protected DLFileSystem createFileSystem() { return DLFS.mount(this::entry); }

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

	// Entry handles call these with absolute, normalised logical names. A projection
	// can implement edits against its own storage without exporting a native tree.
	protected Persister contentPersister() { return null; }
	protected AVector<ACell> install(DLPath path,ABlob data,DLFSCondition condition) throws IOException { throw new ReadOnlyFileSystemException(); }
	protected void setMetadata(DLPath path,ACell metadata) throws IOException { throw new ReadOnlyFileSystemException(); }
	protected AVector<ACell> createFile(DLPath path) throws IOException { throw new ReadOnlyFileSystemException(); }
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

	public boolean isOpen() {
		var current=files;
		return current==null?!closed:current.isOpen();
	}

	@Override public synchronized void close() throws IOException {
		closed=true;
		if (files!=null) files.close();
	}
}
