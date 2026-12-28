package convex.lattice.fs;

import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.util.function.Supplier;

import convex.core.data.AString;
import convex.core.data.Strings;
import convex.lattice.cursor.Cursors;
import convex.lattice.fs.impl.DLFSLocal;
import convex.lattice.fs.impl.ViewFileSystem;

/**
 * Static API for DLFS
 */
public class DLFS {
	/** Maximum UTF-8 byte length of one path component. */
	public static final int MAX_NAME_LENGTH=255;

	private static final DLFSProvider PROVIDER=new DLFSProvider();

	/**
	 * URI scheme for DLFS
	 */
	public static final String SCHEME = "dlfs";

	public static final String ROOT_STRING = "/";

	public static DLFSProvider provider() {
		return PROVIDER;
	}

	/**
	 * Creates a standalone DLFS drive with its own root cursor.
	 * @return A new local DLFS filesystem
	 */
	public static DLFSLocal create() {
		return new DLFSLocal(PROVIDER,null,Cursors.root(DLFSLattice.INSTANCE.zero()));
	}

	/**
	 * Mounts a read-only tree. The supplier captures a directory once per lookup.
	 * Closing the mount leaves its source components open.
	 */
	public static DLFileSystem mount(Supplier<? extends DLFSEntry> directory) {
		return new ViewFileSystem(directory);
	}

	public static DLFSLocal createLocal() {
		return create();
	}

	/**
	 * Converts to a DLFS path
	 * @param path Path to check
	 * @return DLFS compatible Path instance
	 * @throws ProviderMismatchException if not a DLFS file
	 */
	public static DLPath checkPath(Path path) {
		if (path instanceof DLPath) return (DLPath) path;
		throw new ProviderMismatchException("Not a DLFS path");
	}

	public static AString checkName(String name) {
		if (name==null) return null;
		if (name.isEmpty()) return null;
		return checkName(Strings.create(name));
	}

	public static AString checkName(AString name) {
		if (name==null) return null;
		if (name.isEmpty()) return null;
		if (name.count()>MAX_NAME_LENGTH) return null;
		return name;
	}

}
