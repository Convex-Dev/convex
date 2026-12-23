package convex.lattice.fs;

import java.util.function.Function;

import convex.core.data.ACell;
import convex.lattice.cursor.AForkableCursor;

/**
 * Live read-only filesystem over an application's state. Closing the mount
 * leaves the source alone. The component's value is still the backing state.
 * Share only the filesystem with readers allowed to see just the projection.
 */
public final class DLFSView<V extends ACell> extends ADLFSDrive<V> {
	public DLFSView(AForkableCursor<V> source,Function<V,? extends DLFSSnapshot> projection) {
		super(source.readOnly(),projection);
	}

	@Override protected DLFileSystem createFileSystem() { return DLFS.mount(this::entry); }

	@Override public boolean isReadOnly() { return true; }

	@Override public DLFSView<V> snapshot() { return rebind(storage.snapshot()); }

	@Override public DLFSView<V> rebind(AForkableCursor<V> cursor) {
		return new DLFSView<>(cursor,projection);
	}
}
