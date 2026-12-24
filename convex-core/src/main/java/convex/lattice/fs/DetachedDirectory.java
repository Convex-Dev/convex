package convex.lattice.fs;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.fs.impl.DLFSLocal;

/** A detached directory already is a complete CAD028 root. No drive record is needed. */
final class DetachedDirectory extends ADLFSDrive<AVector<ACell>> {
	DetachedDirectory(AForkableCursor<AVector<ACell>> cursor) { super(cursor,DLFSEntry::of); }

	@Override public boolean isReadOnly() { return storage.isReadOnly(); }
	@Override public DetachedDirectory rebind(AForkableCursor<AVector<ACell>> cursor) { return new DetachedDirectory(cursor); }
	@Override protected AForkableCursor<AVector<ACell>> entryCursor(DLPath path) { return nodeCursor(cursor(),path); }

	@Override protected DLFileSystem createFileSystem() {
		return new DLFSLocal(DLFS.provider(),null,cursor()) {
			@Override public void sync() { checkOpen(); DetachedDirectory.this.sync(); }
		};
	}

	@Override protected AVector<ACell> reconcile(AVector<ACell> own,AVector<ACell> other) {
		return DLFSLattice.INSTANCE.merge(own,other);
	}
}
