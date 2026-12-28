package convex.dlfs;

import java.util.Objects;

import convex.auth.did.DID;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.fs.DLFSNode;

/**
 * Immutable unsigned drive records. A DID and name identify the subject of
 * a version. Neither field establishes who authored or authorised it.
 * The directory under {@code :root} is the CAD028 Drive State.
 */
public final class DLFSDriveRecord {
	private DLFSDriveRecord() {}

	public static final Keyword ROOT=Keyword.intern("root");
	public static final Keyword OWNER=Keywords.OWNER;
	public static final Keyword NAME=Keywords.NAME;
	public static final Keyword TIMESTAMP=Keywords.TIMESTAMP;

	/** Adopts an existing directory without copying or changing its contents. */
	public static AHashMap<Keyword,ACell> create(AVector<ACell> root) {
		requireDirectory(root);
		return Maps.of(ROOT,root,TIMESTAMP,DLFSNode.getUTime(root));
	}

	/** Checks the record and directory header without walking the tree or resolving the DID. */
	public static boolean isValid(ACell value) {
		if (!(value instanceof AHashMap<?,?> record)) return false;
		if (!AInteger.isLong(record.get(TIMESTAMP))) return false;
		if (!directory(RT.ensureVector(record.get(ROOT)))) return false;
		if (record.containsKey(OWNER) && (!(record.get(OWNER) instanceof AString owner) || !DID.isCanonicalBase(owner))) return false;
		if (record.containsKey(NAME) && (!(record.get(NAME) instanceof AString name) || !validName(name))) return false;
		return true;
	}

	private static boolean directory(AVector<ACell> root) {
		return DLFSNode.isValidNodeShallow(root) && DLFSNode.isDirectory(root);
	}

	static void requireDirectory(AVector<ACell> root) {
		if (!directory(root)) throw new IllegalArgumentException("A drive root must be a DLFS directory");
	}

	private static boolean validName(AString name) {
		if (name.count()>4L*DLFSPathValidator.MAX_DRIVE_NAME_LENGTH) return false;
		String text=name.toString();
		return DLFSPathValidator.isValidDriveName(text) && name.equals(Strings.create(text));
	}

	static AString checkedName(String name) {
		if (name==null) return null;
		if (!DLFSPathValidator.isValidDriveName(name)) throw new IllegalArgumentException("Invalid drive name");
		AString result=Strings.create(name);
		if (!name.equals(result.toString())) throw new IllegalArgumentException("Invalid drive name encoding");
		return result;
	}

	static void checkOwner(AString owner) {
		if (owner!=null && !DID.isCanonicalBase(owner)) throw new IllegalArgumentException("Expected a canonical owner DID");
	}

	/** Returns the root of an already validated record. */
	public static AVector<ACell> root(AHashMap<Keyword,ACell> record) {
		return RT.ensureVector(record.get(ROOT));
	}

	/** Returns the version timestamp of an already validated record. */
	public static CVMLong timestamp(AHashMap<Keyword,ACell> record) {
		return RT.ensureLong(record.get(TIMESTAMP));
	}

	static AHashMap<Keyword,ACell> withRoot(AHashMap<Keyword,ACell> record,AVector<ACell> root,CVMLong time) {
		requireDirectory(root);
		return record.assoc(ROOT,root).assoc(TIMESTAMP,Objects.requireNonNull(time));
	}

	static AHashMap<Keyword,ACell> withIdentity(AHashMap<Keyword,ACell> record,AString owner,AString name) {
		record=owner==null?record.dissoc(OWNER):record.assoc(OWNER,owner);
		return name==null?record.dissoc(NAME):record.assoc(NAME,name);
	}
}
