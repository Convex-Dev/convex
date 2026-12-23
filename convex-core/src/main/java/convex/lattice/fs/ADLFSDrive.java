package convex.lattice.fs;

import java.io.IOException;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.lattice.cursor.AForkableCursor;

/**
 * A directory component mounted as a filesystem. V is the backing application's
 * state. The entry describes what the mount exposes at that version.
 */
public abstract class ADLFSDrive<V extends ACell> extends DLFSEntryComponent<V> implements AutoCloseable {
	protected ADLFSDrive(AForkableCursor<V> storage,Function<V,DLFSEntry> projection) {
		super(storage,projection);
	}

	public abstract DLFileSystem fileSystem();

	@Override public abstract ADLFSDrive<V> rebind(AForkableCursor<V> cursor);

	public boolean isOpen() { return fileSystem().isOpen(); }

	@Override public void close() throws IOException { fileSystem().close(); }
}
