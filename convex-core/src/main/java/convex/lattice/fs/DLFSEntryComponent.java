package convex.lattice.fs;

import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Path;
import convex.core.data.prim.CVMLong;
import convex.lattice.ALatticeComponent;
import convex.lattice.NoSuchPathException;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.MissingValueException;
import convex.lattice.cursor.ReadOnlyCursor;
import convex.lattice.fs.impl.DLFSDirectory;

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

	@Override public DLFSEntryComponent<V> snapshot() { return rebind(storage.snapshot()); }

	@Override public DLFSEntryComponent<V> fork() { return rebind(storage.fork()); }

	@Override public DLFSEntryComponent<?> resolve(AString... segments) {
		return (DLFSEntryComponent<?>)super.resolve(segments);
	}

	@Override public DLFSEntryComponent<?> resolve(Path path) {
		return (DLFSEntryComponent<?>)super.resolve(path);
	}

	@Override public DLFSEntryComponent<?> resolve(AString[] segments,int start,int end) {
		return (DLFSEntryComponent<?>)super.resolve(segments,start,end);
	}

	// One cursor read fixes the source for this operation and all its descendants.
	// Keep component allocation off the ordinary read path.
	@Override public DLFSSnapshot entry() { return projection.apply(cursor().getOrDefault(null)); }

	private DLFSSnapshot requireSnapshot() {
		var version=entry();
		if (version==null) throw new MissingValueException();
		return version;
	}

	@Override public boolean exists() { return entry()!=null; }
	@Override public boolean isDirectory() { return requireSnapshot().isDirectory(); }
	@Override public ABlob data() { return requireSnapshot().data(); }
	@Override public long size() { return requireSnapshot().size(); }
	@Override public Object identity() { return requireSnapshot().identity(); }
	@Override public ACell metadata() { return requireSnapshot().metadata(); }
	@Override public CVMLong modified() { return requireSnapshot().modified(); }
	@Override public CVMLong updated() { return requireSnapshot().updated(); }
	@Override public Iterable<AString> names() { return requireSnapshot().names(); }
	@Override public DLFSEntryComponent<?> child(AString name) {
		var child=requireSnapshot().child(name);
		return child==null?null:capture(child);
	}
	@Override public AVector<ACell> toNode() { return requireSnapshot().toNode(); }

	@Override public DLFSEntryComponent<V> rebind(AForkableCursor<V> cursor) {
		return new DLFSEntryComponent<>(cursor,projection);
	}

	/** Detach just the selected entry, without retaining a path or mount. */
	static DLFSEntryComponent<AVector<ACell>> capture(DLFSSnapshot version) {
		return new Captured(version);
	}

	private static final class Captured extends DLFSEntryComponent<AVector<ACell>> {
		private final DLFSSnapshot version;

		Captured(DLFSSnapshot version) {
			super(binding(version),DLFSEntry::of);
			this.version=version;
		}

		// A virtual directory may be huge or cyclic. Its immutable projection
		// fixes the version. Only an explicit request for a CVM value exports it.
		private static AForkableCursor<AVector<ACell>> binding(DLFSSnapshot version) {
			if (version==null) return Cursors.absent();
			if (version instanceof NodeEntry nativeEntry) return Cursors.immutable(nativeEntry.node());
			return ReadOnlyCursor.computed(version::toNode);
		}

		@Override public DLFSSnapshot entry() { return version; }
		@Override public DLFSEntryComponent<AVector<ACell>> snapshot() { return this; }

		@Override public DLFSEntryComponent<AVector<ACell>> fork() {
			// A fork reads its initial value. Never implicitly export an arbitrary
			// virtual tree (which might be cyclic) just to obtain working storage.
			if (version!=null && !(version instanceof NodeEntry)) {
				throw new UnsupportedOperationException("Fork the backing component or explicitly export with toNode()");
			}
			return super.fork();
		}

		@Override public DLFSEntryComponent<AVector<ACell>> rebind(AForkableCursor<AVector<ACell>> cursor) {
			return DLFSNode.isDirectory(cursor.getOrDefault(null))
				?new DLFSDirectory(cursor):new DetachedFile(cursor);
		}

		// Walk the fixed projection directly. No mount or intermediate component
		// is needed, and a missing suffix stays missing for this version.
		@Override public DLFSEntryComponent<?> resolve(AString[] segments,int start,int end) {
			Objects.checkFromToIndex(start,end,segments.length);
			if (start==end) return this;
			var selected=version;
			for (int i=start;i<end;i++) {
				DLFSEntry.requireName(segments,i,end);
				if (selected!=null) selected=selected.child(segments[i]);
			}
			return capture(selected);
		}
	}
}
