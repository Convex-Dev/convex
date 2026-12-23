package convex.lattice.fs;

import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.lattice.ALatticeComponent;
import convex.lattice.cursor.AForkableCursor;

/**
 * A file or directory backed by a component's native state. Bind once, then
 * read one immutable entry per operation. The projection must use only the
 * supplied snapshot, including null when the source is absent.
 */
public class DLFSEntryComponent<V extends ACell> extends ALatticeComponent<V> {
	protected final Function<V,DLFSEntry> projection;

	public DLFSEntryComponent(AForkableCursor<V> storage,Function<V,DLFSEntry> projection) {
		super(storage);
		this.projection=Objects.requireNonNull(projection);
	}

	/** A stable view of this version, or null when absent. */
	public DLFSEntry snapshot() { return projection.apply(cursor().getOrDefault(null)); }

	/** The immutable entry at the current version. */
	public DLFSEntry entry() { return snapshot(); }

	@Override public DLFSEntryComponent<V> rebind(AForkableCursor<V> cursor) {
		return new DLFSEntryComponent<>(cursor,projection);
	}
}
