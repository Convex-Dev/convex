package convex.lattice.fs;

import java.io.UncheckedIOException;
import java.nio.file.FileSystemLoopException;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Objects;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Index;
import convex.core.data.prim.CVMLong;

/** One unfinished directory in an iterative, depth-first conversion to CAD028. */
final class NodeMaterialiser {
	private final NodeMaterialiser parent;
	private final DLFSSnapshot directory;
	private final Object identity;
	private final Iterator<AString> names;
	private AString name;
	private Index<AString,AVector<ACell>> children=Index.none();
	private CVMLong latest;

	private NodeMaterialiser(NodeMaterialiser parent,DLFSSnapshot directory,
			IdentityHashMap<DLFSSnapshot,Boolean> objects,HashSet<Object> keys) {
		this.parent=parent;
		this.directory=directory;
		this.identity=directory.identity();
		boolean loop=identity==null ? objects.put(directory,true)!=null : !keys.add(identity);
		if (loop) throw new UncheckedIOException(new FileSystemLoopException(parent.name.toString()));
		this.names=directory.names().iterator();
		this.latest=directory.updated();
	}

	/** Render one virtual entry. Its data distinguishes a file from a directory in one read. */
	static AVector<ACell> shallow(DLFSSnapshot entry) {
		ABlob bytes=entry.data();
		return bytes==null?attributes(entry,DLFSNode.createDirectory(entry.updated())):file(entry,bytes);
	}

	static AVector<ACell> materialise(DLFSSnapshot root) {
		ABlob bytes=root.data();
		if (bytes!=null) return file(root,bytes);
		// Only ancestors are active. Siblings can share an object, and equal
		// contents say nothing about identity. Never hash an entry's contents.
		var objects=new IdentityHashMap<DLFSSnapshot,Boolean>();
		var keys=new HashSet<Object>();
		var frame=new NodeMaterialiser(null,root,objects,keys);
		while (true) {
			if (!frame.names.hasNext()) {
				var node=DLFSNode.createDirectory(frame.latest).assoc(DLFSNode.POS_DIR,frame.children);
				node=attributes(frame.directory,node);
				if (frame.parent==null) return node;
				if (frame.identity==null) objects.remove(frame.directory);
				else keys.remove(frame.identity);
				frame=frame.parent;
				frame.add(node);
				continue;
			}
			frame.name=frame.names.next();
			DLFSEntry.requireName(frame.name);
			var child=Objects.requireNonNull(frame.directory.child(frame.name),"Missing listed child");
			if (child instanceof NodeEntry nativeEntry) {
				frame.add(nativeEntry.node());
				continue;
			}
			bytes=child.data();
			if (bytes!=null) frame.add(file(child,bytes));
			else frame=new NodeMaterialiser(frame,child,objects,keys);
		}
	}

	private void add(AVector<ACell> node) {
		children=children.assoc(name,node);
		var updated=DLFSNode.getUTime(node);
		if (updated.longValue()>latest.longValue()) latest=updated;
	}

	private static AVector<ACell> file(DLFSSnapshot entry,ABlob bytes) {
		return attributes(entry,DLFSNode.createEmptyFile(entry.updated()).assoc(DLFSNode.POS_DATA,bytes));
	}

	private static AVector<ACell> attributes(DLFSSnapshot entry,AVector<ACell> node) {
		ACell metadata=entry.metadata();
		if (metadata!=null) node=node.assoc(DLFSNode.POS_METADATA,metadata);
		CVMLong modified=entry.modified();
		return modified.equals(DLFSNode.getUTime(node))?node:DLFSNode.withMTime(node,modified);
	}
}
