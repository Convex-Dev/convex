package convex.lattice.fs;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.LongStream;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;

/**
 * One immutable file or directory view. Implementations may compute children
 * lazily from the captured state. Names are distinct, valid path segments.
 * No lookup or listing needs to construct an entire DLFS tree. An entry
 * describes one version. Names belong to its parent, so several names may
 * refer to the same object.
 */
public interface DLFSEntry {
	/** File bytes, or null for a directory. */
	default ABlob data() { return null; }

	/** Override for generated files to avoid computing their contents just to determine their kind. */
	default boolean isDirectory() { return data()==null; }

	/** File length in bytes, zero for directories. May be known without rendering the file. */
	default long size() {
		ABlob bytes=data();
		return bytes==null?0:bytes.count();
	}

	/**
	 * Optional stable object identity within a mount. Equal keys denote aliases
	 * even across edits. Implementations composing independent sources must
	 * scope keys to their source. A native node has no identity beyond its path.
	 */
	default Object identity() { return null; }

	/** Opaque application metadata, or null. */
	default ACell metadata() { return null; }

	/** Live child names. Files have none. */
	default Iterable<AString> names() { return List.of(); }

	/** Direct child, or null for a missing name or a file. */
	default DLFSEntry child(AString name) { return null; }

	/** Content modification time in milliseconds, or zero when unknown. */
	default CVMLong modified() { return CVMLong.ZERO; }

	/** Update time for DLFS merge ordering. Metadata edits may advance this alone. */
	default CVMLong updated() { return modified(); }

	/**
	 * Materialises a finite subtree for a DLFS consumer. Native entries return
	 * their node unchanged. Virtual aliases expand at each path. A directory
	 * reachable from itself must expose an identity or reuse the entry object
	 * so snapshotting can detect the loop and fail.
	 * @throws java.io.UncheckedIOException wrapping a java.nio.file.FileSystemLoopException on a cycle
	 */
	default AVector<ACell> snapshot() {
		return EntrySnapshot.materialise(this);
	}

	/** Wraps one native node. No descendant is visited. */
	static DLFSEntry of(AVector<ACell> node) {
		return node==null?null:new NodeEntry(node);
	}

	/** A file over an immutable blob. */
	static DLFSEntry file(ABlob bytes,CVMLong time) {
		Objects.requireNonNull(bytes);
		Objects.requireNonNull(time);
		return new DLFSEntry() {
			@Override public ABlob data() { return bytes; }
			@Override public CVMLong modified() { return time; }
		};
	}

	/** Composes a directory from independently implemented entries. */
	static DLFSEntry directory(Map<AString,? extends DLFSEntry> entries) {
		var children=Map.copyOf(entries);
		children.keySet().forEach(DLFSEntry::requireName);
		return new DLFSEntry() {
			@Override public Iterable<AString> names() { return children.keySet(); }
			@Override public DLFSEntry child(AString name) { return children.get(name); }
		};
	}

	static void requireName(AString name) {
		if (DLFS.checkName(name)==null) throw new IllegalArgumentException("Invalid directory entry name");
		String s=name.toString();
		if (s.equals(".") || s.equals("..") || s.indexOf('/')>=0 || s.indexOf(0)>=0 || !Strings.create(s).equals(name)) {
			throw new IllegalArgumentException("Invalid directory entry name");
		}
	}
}

/** The only field is the original immutable node. */
record NodeEntry(AVector<ACell> node) implements DLFSEntry {
	NodeEntry {
		if (!DLFSNode.isValidNodeShallow(node)) throw new IllegalArgumentException("Invalid DLFS node");
	}

	@Override public boolean isDirectory() { return DLFSNode.isDirectory(node); }
	@Override public ABlob data() { return DLFSNode.getData(node); }
	@Override public ACell metadata() { return DLFSNode.getMetadata(node); }
	@Override public CVMLong updated() { return DLFSNode.getUTime(node); }
	@Override public CVMLong modified() { return DLFSNode.getMTime(node); }
	@Override public AVector<ACell> snapshot() { return node; }

	@Override public DLFSEntry child(AString name) {
		var children=DLFSNode.getDirectoryEntries(node);
		if (children==null) return null;
		ACell value=DLFSNode.getRawEntry(children,name);
		if (value==null) return null;
		return new NodeEntry(RT.ensureVector(value));
	}

	@Override public Iterable<AString> names() {
		var children=DLFSNode.getDirectoryEntries(node);
		if (children==null) return List.of();
		return () -> LongStream.range(0,children.count()).mapToObj(i -> children.entryAt(i).getKey()).iterator();
	}
}
