package convex.lattice.fs;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.lattice.NoSuchPathException;

/**
 * A file or directory, live or captured. Names belong to the parent. An entry
 * can appear at several names and need not have a filesystem path of its own.
 * Live components may change between calls. Capture once for related reads.
 * A read-only live view still follows its source.
 */
public interface DLFSEntry {
	/**
	 * Capture this entry. A component stays bound to the observed version,
	 * including absence. The result and its descendants must remain
	 * immutable. This is a read, with no sync,
	 * signing or implicit transaction across independent components.
	 */
	DLFSEntry snapshot();

	/** Immutable filesystem projection at this version, or null for an absent name. */
	DLFSSnapshot entry();

	boolean exists();
	boolean isDirectory();
	/** File bytes, or null for a directory. */
	ABlob data();
	long size();
	Object identity();
	ACell metadata();
	CVMLong modified();
	CVMLong updated();
	Iterable<AString> names();
	/** Direct child, or null for a missing name or a file. */
	DLFSEntry child(AString name);

	/** Materialise a finite tree as a CAD028 node. This may render every file. */
	AVector<ACell> toNode();

	/** Whether the entry exposes edits. Individual operations can still be refused. */
	default boolean isReadOnly() { return true; }
	default void setData(ABlob data) { throw new ReadOnlyFileSystemException(); }
	default void setMetadata(ACell metadata) { throw new ReadOnlyFileSystemException(); }
	default void write(InputStream input) throws IOException { throw new ReadOnlyFileSystemException(); }
	default DLFileWriter newWriter(DLFSCondition condition) { throw new ReadOnlyFileSystemException(); }
	default DLFSEntry createFile(String name) { throw new ReadOnlyFileSystemException(); }
	default DLFSEntry createDirectory(String name) { throw new ReadOnlyFileSystemException(); }
	default void move(String from,String to) { throw new ReadOnlyFileSystemException(); }
	default void delete() { throw new ReadOnlyFileSystemException(); }

	/** Wraps one native node. No descendant is visited. */
	static DLFSSnapshot of(AVector<ACell> node) {
		if (node==null) return null;
		if (!DLFSNode.isValidNodeShallow(node)) throw new IllegalArgumentException("Invalid DLFS node");
		return new NodeEntry(node);
	}

	/** A file over an immutable blob. */
	static DLFSSnapshot file(ABlob bytes,CVMLong time) {
		Objects.requireNonNull(bytes);
		Objects.requireNonNull(time);
		// Projections may recreate this wrapper on every read. Compare by
		// value so an unrelated edit does not signal a change to this file.
		record File(ABlob data,CVMLong modified) implements DLFSSnapshot {}
		return new File(bytes,time);
	}

	/**
	 * Capture a directory of independently implemented children. Omit absent
	 * names and sample aliases of the same live handle once. For a common
	 * point in time across different handles, supply views of one captured root.
	 */
	static DLFSSnapshot directory(Map<AString,? extends DLFSEntry> entries) {
		var captured=new HashMap<AString,DLFSSnapshot>();
		IdentityHashMap<DLFSEntry,DLFSSnapshot> seen=null;
		for (var pair:entries.entrySet()) {
			AString name=pair.getKey();
			requireName(name);
			DLFSEntry child=Objects.requireNonNull(pair.getValue());
			if (child instanceof DLFSSnapshot frozen) {
				captured.put(name,frozen);
			} else {
				if (seen==null) seen=new IdentityHashMap<>();
				if (!seen.containsKey(child)) seen.put(child,child.entry());
				var version=seen.get(child);
				if (version!=null) captured.put(name,version);
			}
		}
		var children=Map.copyOf(captured);
		return new DLFSSnapshot() {
			@Override public Iterable<AString> names() { return children.keySet(); }
			@Override public DLFSSnapshot child(AString name) { return children.get(name); }
		};
	}

	static void requireName(AString[] request,int index,int end) {
		try {
			requireName(Objects.requireNonNull(request[index]));
		} catch (IllegalArgumentException e) {
			throw new NoSuchPathException(request,index,end);
		}
	}

	static void requireName(AString name) {
		if (DLFS.checkName(name)==null) throw new IllegalArgumentException("Invalid directory entry name");
		String s=name.toString();
		if (s.equals(".") || s.equals("..") || s.indexOf('/')>=0 || s.indexOf(0)>=0 || !Strings.create(s).equals(name)) {
			throw new IllegalArgumentException("Invalid directory entry name");
		}
	}
}
