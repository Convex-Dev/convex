package convex.lattice.fs;

import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.prim.CVMLong;
import convex.lattice.ALatticeComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.MissingValueException;

/**
 * A file or directory backed by a component's native state. Bind once, then
 * read one immutable entry per operation. The projection must use only the
 * supplied snapshot, including null when the source is absent.
 */
public class DLFSEntryComponent<V extends ACell> extends ALatticeComponent<V> implements DLFSEntry {
	protected final Function<V,? extends DLFSSnapshot> projection;

	public DLFSEntryComponent(AForkableCursor<V> storage,Function<V,? extends DLFSSnapshot> projection) {
		super(storage);
		this.projection=Objects.requireNonNull(projection);
	}

	// One cursor read fixes the immutable source for all descendants. Taking
	// a claim or syncing children here would change the semantics of a read.
	@Override public DLFSSnapshot snapshot() { return projection.apply(cursor().getOrDefault(null)); }

	/** The immutable entry at the current version. */
	public DLFSSnapshot entry() { return snapshot(); }

	private DLFSSnapshot requireSnapshot() {
		var version=snapshot();
		if (version==null) throw new MissingValueException();
		return version;
	}

	@Override public boolean exists() { return snapshot()!=null; }
	@Override public boolean isDirectory() { return requireSnapshot().isDirectory(); }
	@Override public ABlob data() { return requireSnapshot().data(); }
	@Override public long size() { return requireSnapshot().size(); }
	@Override public Object identity() { return requireSnapshot().identity(); }
	@Override public ACell metadata() { return requireSnapshot().metadata(); }
	@Override public CVMLong modified() { return requireSnapshot().modified(); }
	@Override public CVMLong updated() { return requireSnapshot().updated(); }
	@Override public Iterable<AString> names() { return requireSnapshot().names(); }
	@Override public DLFSEntry child(AString name) { return requireSnapshot().child(name); }
	@Override public AVector<ACell> toNode() { return requireSnapshot().toNode(); }

	@Override public DLFSEntryComponent<V> rebind(AForkableCursor<V> cursor) {
		return new DLFSEntryComponent<>(cursor,projection);
	}
}
