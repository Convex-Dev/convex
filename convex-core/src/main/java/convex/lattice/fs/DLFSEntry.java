package convex.lattice.fs;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.LongStream;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Index;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;

/**
 * One immutable file or directory view. Implementations may compute children
 * lazily from the captured state. Names are distinct, valid path segments.
 * No lookup or listing needs to construct an entire DLFS tree.
 */
public interface DLFSEntry {
	/** File bytes, or null for a directory. */
	default ABlob data() { return null; }

	default boolean isDirectory() { return data()==null; }

	/** Live child names. Files have none. */
	default Iterable<AString> names() { return List.of(); }

	/** Direct child, or null for a missing name or a file. */
	default DLFSEntry child(AString name) { return null; }

	/** Modification time in milliseconds, or zero when unknown. */
	default CVMLong modified() { return CVMLong.ZERO; }

	/** Materialises this subtree for a DLFS consumer. Native entries return their node unchanged. */
	default AVector<ACell> snapshot() {
		CVMLong time=modified();
		ABlob bytes=data();
		if (bytes!=null) return DLFSNode.createEmptyFile(time).assoc(DLFSNode.POS_DATA,bytes);
		Index<AString,AVector<ACell>> entries=Index.none();
		CVMLong latest=time;
		for (AString name:names()) {
			requireName(name);
			var node=Objects.requireNonNull(child(name),"Missing listed child").snapshot();
			entries=entries.assoc(name,node);
			var updated=DLFSNode.getUTime(node);
			if (updated.longValue()>latest.longValue()) latest=updated;
		}
		var node=DLFSNode.createDirectory(latest).assoc(DLFSNode.POS_DIR,entries);
		return latest==time?node:DLFSNode.withMTime(node,time);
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

	@Override public ABlob data() { return DLFSNode.getData(node); }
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
