package convex.dlfs;

import java.io.IOException;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Keyword;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.MergeConflictException;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.fs.DLFSNode;

/** Record view of a CAD028 named directory. Only the directory is stored in the registry. */
final class RegistryDriveCursor extends ATransformCursor<AHashMap<Keyword,ACell>,AVector<ACell>> {
	final AForkableCursor<AVector<ACell>> directory;
	private final AString owner;
	private final AString name;

	RegistryDriveCursor(AForkableCursor<AVector<ACell>> directory,AString owner,AString name) {
		super(directory);
		this.directory=directory;
		this.owner=owner;
		this.name=name;
	}

	@Override protected AHashMap<Keyword,ACell> view(AVector<ACell> root) {
		if (!DLFSNode.isValidNodeShallow(root) || !DLFSNode.isDirectory(root)) return null;
		return DLFSDriveRecord.withIdentity(DLFSDriveRecord.create(root),owner,name);
	}

	@Override protected AVector<ACell> write(AVector<ACell> current,AHashMap<Keyword,ACell> record) {
		if (!DLFSNode.isDirectory(current)) throw new MergeConflictException("Drive no longer present");
		if (record==null || !Utils.equals(owner,record.get(DLFSDriveRecord.OWNER))
				|| !Utils.equals(name,record.get(DLFSDriveRecord.NAME))) {
			throw new MergeConflictException("Change registered drive identities through the registry");
		}
		var root=DLFSDriveRecord.root(record);
		DLFSDriveRecord.requireDirectory(root);
		return root;
	}

	@Override protected AVector<ACell> persistIn(AVector<ACell> root,Persister persister) throws IOException {
		return root==null?null:persister.persist(root);
	}
}
