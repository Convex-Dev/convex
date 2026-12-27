package convex.git;

import static convex.git.GitEntry.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectChecker;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.Paths;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.util.BlobOutputStream;
import convex.core.store.Persister;
import convex.lattice.fs.DLFS;

/** The backing store is shared by all views. Only immutable tree headers are cached. */
final class GitObjects {
	private final Repository repo;
	final Persister persister;
	private final LinkedHashMap<ObjectId,AHashMap<AString,AVector<ACell>>> cache=new LinkedHashMap<>(64,0.75f,true);
	private int cachedNames;
	private volatile boolean closed;

	GitObjects(Repository repo,Persister persister) {
		this.repo=repo;
		this.persister=persister;
	}

	void close() {
		closed=true;
		synchronized (cache) { cache.clear(); }
	}

	void checkOpen() {
		if (closed) throw new java.nio.file.ClosedFileSystemException();
	}

	long size(ObjectId id) throws IOException {
		checkOpen();
		try (var reader=repo.newObjectReader()) {
			return reader.getObjectSize(id,Constants.OBJ_BLOB);
		}
	}

	ABlob readBlob(ObjectId id) throws IOException {
		checkOpen();
		try (var reader=repo.newObjectReader(); var out=BlobOutputStream.create(persister)) {
			reader.open(id,Constants.OBJ_BLOB).copyTo(out);
			return out.toBlob();
		}
	}

	static void checkName(AString name) throws IOException {
		checkName(name,new ObjectChecker());
	}

	private static byte[] checkName(AString name,ObjectChecker checker) throws IOException {
		byte[] raw=name.getBytes();
		if (DLFS.checkName(name)==null || !Strings.create(name.toString()).equals(name)) {
			throw new IOException("Git name cannot be represented by DLFS");
		}
		for (byte b:raw) {
			if (b==0 || b=='/') throw new IOException("Invalid Git path segment");
		}
		checker.checkPathSegment(raw,0,raw.length);
		return raw;
	}

	AHashMap<AString,AVector<ACell>> tree(ObjectId id) throws IOException {
		checkOpen();
		if (id==null) return Maps.empty();
		synchronized (cache) {
			var known=cache.get(id);
			if (known!=null) return known;
		}
		// Never decode a name lossily: two distinct Git paths must not alias.
		AHashMap<AString,AVector<ACell>> result=Maps.empty();
		try (var walk=new TreeWalk(repo)) {
			var checker=new ObjectChecker();
			walk.addTree(id);
			while (walk.next()) {
				var name=Strings.wrap(walk.getRawPath());
				checkName(name,checker);
				if (result.containsKey(name)) throw new IOException("Duplicate Git tree entry");
				result=result.assoc(name,node(walk.getFileMode(0),walk.getObjectId(0),null));
			}
		}
		synchronized (cache) {
			if (cache.put(id,result)==null) cachedNames+=result.size();
			while (cache.size()>256 || cachedNames>65536) cachedNames-=cache.pollFirstEntry().getValue().size();
		}
		return result;
	}

	private record Item(byte[] name,AVector<ACell> node) implements Comparable<Item> {
		@Override public int compareTo(Item other) {
			// Git orders a directory as if its name ended with a slash.
			return Paths.compare(name,0,name.length,mode(node).getBits(),
				other.name,0,other.name.length,mode(other.node).getBits());
		}
	}

	/** Only changed paths require insertion. Neither the index nor a checkout is involved. */
	ObjectId write(ObjectInserter out,AVector<ACell> node) throws IOException {
		return write(out,node,true);
	}

	private ObjectId write(ObjectInserter out,AVector<ACell> node,boolean root) throws IOException {
		if (node.get(2)==null && node.get(1)!=null) return id(node.get(1));
		if (mode(node)!=FileMode.TREE) {
			var bytes=(ABlob)node.get(2);
			try (var in=bytes.getInputStream()) {
				return out.insert(Constants.OBJ_BLOB,bytes.count(),in);
			}
		}
		var children=new GitEntry(this,node).children();
		var items=new ArrayList<Item>(children.size());
		var checker=new ObjectChecker();
		for (var e:children.entrySet()) {
			items.add(new Item(checkName(e.getKey(),checker),e.getValue()));
		}
		items.sort(null);
		var tree=new TreeFormatter();
		boolean empty=true;
		for (var item:items) {
			var child=write(out,item.node,false);
			if (child==null) continue;
			empty=false;
			tree.append(item.name,mode(item.node),child);
		}
		// Like a Git working tree, transient empty directories have no index entry.
		if (empty && !root) return null;
		return out.insert(tree);
	}
}
