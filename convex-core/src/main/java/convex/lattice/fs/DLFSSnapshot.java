package convex.lattice.fs;

import java.io.IOException;
import java.nio.file.NotDirectoryException;
import java.util.List;
import java.util.Objects;
import java.util.stream.LongStream;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;

/**
 * Immutable filesystem projection returned by {@link DLFSEntry#entry()}.
 * Descendants must come from the captured state, even when looked up
 * or rendered later. A projection needs no parent,
 * mount or transaction. Store-backed cells still need their store.
 */
public interface DLFSSnapshot extends DLFSEntry {
	@Override default DLFSSnapshot snapshot() { return this; }
	@Override default DLFSSnapshot entry() { return this; }
	@Override default boolean exists() { return true; }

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

	/** Names present in this version. Files have none. */
	default Iterable<AString> names() { return List.of(); }

	/** Direct child, or null for a missing name or a file. */
	default DLFSSnapshot child(AString name) { return null; }

	/**
	 * Resolve the names of a normalised path from this entry, starting at
	 * {@code start}. An empty suffix selects this entry. Ordinary directories
	 * need only implement child lookup. Implement {@link PathResolver} to
	 * take over the rest of the same path at any depth.
	 * @return The entry, or null if missing
	 */
	default DLFSSnapshot resolve(DLPath path,int start) throws IOException {
		int end=path.getNameCount();
		Objects.checkFromToIndex(start,end,end);
		DLFSSnapshot entry=this;
		for (int i=start;i<end && entry!=null;i++) {
			if (entry instanceof PathResolver resolver) return resolver.resolveRemaining(path,i);
			if (!entry.isDirectory()) throw new NotDirectoryException(path.toString());
			entry=entry.child(path.getCVMName(i));
		}
		return entry;
	}

	/**
	 * Optional bulk lookup for an entry that can consume a non-empty suffix
	 * directly. Resolve from this snapshot. Return null for a missing name
	 * and throw NotDirectoryException when traversing through a file.
	 */
	@FunctionalInterface
	interface PathResolver extends DLFSSnapshot {
		DLFSSnapshot resolveRemaining(DLPath path,int start) throws IOException;
	}

	/** Content modification time in milliseconds, or zero when unknown. */
	default CVMLong modified() { return CVMLong.ZERO; }

	/** Update time for DLFS merge ordering. Metadata edits may advance this alone. */
	default CVMLong updated() { return modified(); }

	/**
	 * Materialises a finite subtree for a DLFS consumer. Native entries return
	 * their node unchanged. Virtual aliases expand at each path. A directory
	 * reachable from itself must expose an identity or reuse the entry object
	 * so materialisation can detect the loop and fail.
	 * @throws java.io.UncheckedIOException wrapping a java.nio.file.FileSystemLoopException on a cycle
	 */
	default AVector<ACell> toNode() {
		return NodeMaterialiser.materialise(this);
	}
}

/** The only field is the original, shallow-validated immutable node. */
record NodeEntry(AVector<ACell> node) implements DLFSSnapshot.PathResolver {
	@Override public boolean isDirectory() { return DLFSNode.isDirectory(node); }
	@Override public ABlob data() { return DLFSNode.getData(node); }
	@Override public ACell metadata() { return DLFSNode.getMetadata(node); }
	@Override public CVMLong updated() { return DLFSNode.getUTime(node); }
	@Override public CVMLong modified() { return DLFSNode.getMTime(node); }
	@Override public AVector<ACell> toNode() { return node; }

	@Override public DLFSSnapshot resolveRemaining(DLPath path,int start) throws IOException {
		var result=DLFSNode.resolveEntry(node,path,start,path.getNameCount());
		return result==null?null:new NodeEntry(result);
	}

	@Override public DLFSSnapshot child(AString name) {
		var children=DLFSNode.getDirectoryEntries(node);
		if (children==null) return null;
		ACell value=DLFSNode.getRawEntry(children,name);
		if (value==null) return null;
		AVector<ACell> child=RT.ensureVector(value);
		if (child==null) throw new IllegalArgumentException("Invalid DLFS node");
		return DLFSEntry.of(child);
	}

	@Override public Iterable<AString> names() {
		var children=DLFSNode.getDirectoryEntries(node);
		if (children==null) return List.of();
		return () -> LongStream.range(0,children.count()).mapToObj(i -> children.entryAt(i).getKey()).iterator();
	}
}
