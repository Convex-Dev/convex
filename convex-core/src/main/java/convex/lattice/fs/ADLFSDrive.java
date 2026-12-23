package convex.lattice.fs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.cursor.ReadOnlyCursorException;

/**
 * A directory component mounted as a filesystem. V is the backing application's
 * state. The entry describes what the mount exposes at that version.
 */
public abstract class ADLFSDrive<V extends ACell> extends ADLFSMountedEntry<V> implements AutoCloseable {
	protected ADLFSDrive(AForkableCursor<V> storage,Function<V,? extends DLFSSnapshot> projection) {
		super(storage,projection);
	}

	public abstract DLFileSystem fileSystem();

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

	@Override public abstract ADLFSDrive<V> rebind(AForkableCursor<V> cursor);

	@Override public ADLFSDrive<V> snapshotComponent() { return rebind(storage.snapshot()); }

	public boolean isOpen() { return fileSystem().isOpen(); }

	@Override public void close() throws IOException { fileSystem().close(); }
}
