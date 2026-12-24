package convex.lattice.fs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.ClosedFileSystemException;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.cursor.ReadOnlyCursorException;

/**
 * A mountable directory component. V is the backing application's
 * state. The entry describes what the mount exposes at that version.
 */
public abstract class ADLFSDrive<V extends ACell> extends ADLFSMountedEntry<V> implements AutoCloseable {
	private volatile DLFileSystem files;
	private volatile boolean closed;

	protected ADLFSDrive(AForkableCursor<V> storage,Function<V,? extends DLFSSnapshot> projection) {
		super(storage,projection);
	}

	/** Construct this binding's NIO adapter on first use. */
	protected abstract DLFileSystem createFileSystem();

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

	@Override public final DLPath path() { return fileSystem().getRoot(); }
	@Override protected final ADLFSDrive<V> drive() { return this; }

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
