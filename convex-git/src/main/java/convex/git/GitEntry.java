package convex.git;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.util.ArrayList;

import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.fs.DLFSSnapshot;
import convex.lattice.fs.DLPath;

/**
 * Immutable view of a Git tree or file. A node is [mode, source object ID,
 * optional edits]. Edits are file bytes or a sparse child map with nil for
 * deletions. A moved subtree keeps its source ID, independent of its old path.
 */
public final class GitEntry implements DLFSSnapshot.PathResolver {
	private final GitObjects objects;
	private final int depth;
	final AVector<ACell> node;

	GitEntry(GitObjects objects,AVector<ACell> node) {
		this(objects,node,0);
	}

	private GitEntry(GitObjects objects,AVector<ACell> node,int depth) {
		this.objects=objects;
		this.node=node;
		this.depth=depth;
	}

	static AVector<ACell> node(FileMode mode,ObjectId id,ACell edits) {
		return Vectors.create(CVMLong.create(mode.getBits()),id==null?null:bytes(id),edits);
	}

	static Blob bytes(ObjectId id) {
		byte[] data=new byte[20];
		id.copyRawTo(data,0);
		return Blob.wrap(data);
	}

	static ObjectId id(ACell cell) {
		return cell==null?null:ObjectId.fromRaw(((ABlob)cell).getBytes());
	}

	static FileMode mode(AVector<ACell> node) {
		return FileMode.fromBits((int)((CVMLong)node.get(0)).longValue());
	}

	/** Git mode in the tree, including the executable bit. */
	public FileMode mode() { return mode(node); }

	/** Original Git object for an unchanged entry, or null for unpublished content. */
	public ObjectId objectId() { return node.get(2)==null?id(node.get(1)):null; }

	@Override public boolean isDirectory() { return mode()==FileMode.TREE; }
	@Override public AVector<ACell> toNode() {
		return isDirectory()?GitExport.render(this):DLFSSnapshot.PathResolver.super.toNode();
	}

	private static final Keyword MODE=Keyword.create("mode"),TYPE=Keyword.create("type"),OID=Keyword.create("oid");

	/** Git ls-tree fields. A pending file has no object ID until publication. */
	@Override public AHashMap<Keyword,ACell> metadata() {
		var oid=objectId();
		String type=isDirectory()?"tree":mode()==FileMode.GITLINK?"commit":"blob";
		String octal=isDirectory()?"040000":Integer.toOctalString(mode().getBits());
		return Maps.of(MODE,octal,TYPE,type,OID,oid==null?null:oid.name());
	}

	/** Symlinks expose their target bytes. A gitlink exposes its commit ID as hex. */
	@Override public ABlob data() {
		if (isDirectory()) return null;
		if (node.get(2)!=null) return (ABlob)node.get(2);
		if (mode()==FileMode.GITLINK) return Strings.create(objectId().name()).toBlob();
		try { return objects.readBlob(objectId()); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	@Override public long size() {
		if (isDirectory()) return 0;
		if (node.get(2)!=null) return ((ABlob)node.get(2)).count();
		if (mode()==FileMode.GITLINK) return 40;
		try { return objects.size(objectId()); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	@SuppressWarnings("unchecked")
	static AHashMap<AString,AVector<ACell>> edits(AVector<ACell> dir) {
		return dir.get(2)==null?Maps.empty():(AHashMap<AString,AVector<ACell>>)dir.get(2);
	}

	AHashMap<AString,AVector<ACell>> children() throws IOException {
		var result=objects.tree(id(node.get(1)));
		for (var change:edits(node).entrySet()) {
			var name=change.getKey();
			result=change.getValue()==null?result.dissoc(name):result.assoc(name,change.getValue());
		}
		return result;
	}

	@Override public Iterable<AString> names() {
		if (!isDirectory()) return java.util.List.of();
		try { return children().keySet(); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	private AVector<ACell> childNode(AVector<ACell> dir,AString name) throws IOException {
		var changes=edits(dir);
		if (changes.containsKey(name)) return changes.get(name);
		return objects.tree(id(dir.get(1))).get(name);
	}

	@Override public GitEntry child(AString name) {
		if (!isDirectory()) return null;
		try {
			var child=childNode(node,name);
			if (child==null) return null;
			GitBudget.depth(depth+1);
			return new GitEntry(objects,child,depth+1);
		} catch (IOException e) { throw new UncheckedIOException(e); }
	}

	@Override public GitEntry resolveRemaining(DLPath path,int start) throws IOException {
		int endDepth=depth+path.getNameCount()-start;
		GitBudget.depth(endDepth);
		var current=node;
		for (int i=start;i<path.getNameCount();i++) {
			if (mode(current)!=FileMode.TREE) throw new NotDirectoryException(path.toString());
			current=childNode(current,path.getCVMName(i));
			if (current==null) return null;
		}
		return new GitEntry(objects,current,endDepth);
	}

	// Build only the changed spine. Reverting an insertion removes its overlay.
	AVector<ACell> replace(DLPath path,AVector<ACell> replacement) throws IOException {
		int n=path.getNameCount();
		var parents=new ArrayList<AVector<ACell>>(n);
		var dir=node;
		for (int i=0;i<n;i++) {
			if (dir==null) throw new NoSuchFileException(path.toString(),null,"Missing parent directory");
			if (mode(dir)!=FileMode.TREE) throw new NotDirectoryException(path.toString());
			parents.add(dir);
			if (i+1<n) dir=childNode(dir,path.getCVMName(i));
		}
		for (int i=n-1;i>=0;i--) {
			dir=parents.get(i);
			var name=path.getCVMName(i);
			var changes=edits(dir);
			if (replacement==null && !objects.tree(id(dir.get(1))).containsKey(name)) changes=changes.dissoc(name);
			else changes=changes.assoc(name,replacement);
			if (changes.size()>GitBudget.TREE_ENTRIES) throw new IOException("Git directory edit limit exceeded");
			replacement=dir.assoc(2,changes.isEmpty()?null:changes);
		}
		return replacement;
	}
}
