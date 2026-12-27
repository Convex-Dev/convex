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
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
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
			GitBudget.blob(reader.getObjectSize(id,Constants.OBJ_BLOB));
			var loader=reader.open(id,Constants.OBJ_BLOB);
			GitBudget.blob(loader.getSize());
			loader.copyTo(out);
			return out.toBlob();
		}
	}

	record Commit(ObjectId id,ObjectId tree) {}

	/** Resolve bounded annotated tag chains without retaining a walk of all commits. */
	Commit commit(ObjectId id,GitBudget budget) throws IOException {
		try (var reader=repo.newObjectReader()) {
			for (int depth=0;depth<=GitBudget.TAGS;depth++) {
				long size=reader.getObjectSize(id,ObjectReader.OBJ_ANY);
				budget.data(size);
				if (size>GitBudget.HEADER_BYTES) throw new IOException("Git revision object too large");
				var loader=reader.open(id);
				int type=loader.getType();
				if (type!=Constants.OBJ_TAG && type!=Constants.OBJ_COMMIT) return null;
				byte[] bytes=loader.getCachedBytes(GitBudget.HEADER_BYTES);
				new ObjectChecker().check(id,type,bytes);
				// ObjectChecker validates the leading "tree " or "object " header.
				if (type==Constants.OBJ_COMMIT) return new Commit(id,ObjectId.fromString(bytes,5));
				id=ObjectId.fromString(bytes,7);
			}
			throw new IOException("Git tag depth limit exceeded");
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
		try (var reader=repo.newObjectReader()) {
			long size=reader.getObjectSize(id,Constants.OBJ_TREE);
			if (size<0 || size>GitBudget.TREE_BYTES) throw new IOException("Git tree size limit exceeded");
			var raw=reader.open(id,Constants.OBJ_TREE).getCachedBytes(GitBudget.TREE_BYTES);
			var checker=new ObjectChecker();
			checker.checkTree(id,raw);
			var parser=new CanonicalTreeParser();
			parser.reset(raw);
			while (!parser.eof()) {
				if (result.size()>=GitBudget.TREE_ENTRIES) throw new IOException("Git tree entry limit exceeded");
				int length=parser.getEntryPathLength();
				if (length>DLFS.MAX_NAME_LENGTH) throw new IOException("Git name too long");
				var name=Strings.wrap(java.util.Arrays.copyOf(parser.getEntryPathBuffer(),length));
				checkName(name,checker);
				if (result.containsKey(name)) throw new IOException("Duplicate Git tree entry");
				result=result.assoc(name,node(parser.getEntryFileMode(),parser.getEntryObjectId(),null));
				parser.next(1);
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
		return write(out,node,new GitBudget(),0);
	}

	private ObjectId write(ObjectInserter out,AVector<ACell> node,GitBudget budget,int depth) throws IOException {
		GitBudget.depth(depth);
		if (node.get(2)==null && node.get(1)!=null) return id(node.get(1));
		if (mode(node)!=FileMode.TREE) {
			var bytes=(ABlob)node.get(2);
			budget.data(bytes.count());
			try (var in=bytes.getInputStream()) {
				return out.insert(Constants.OBJ_BLOB,bytes.count(),in);
			}
		}
		var children=new GitEntry(this,node).children();
		budget.visit(children.size());
		if (children.size()>GitBudget.TREE_ENTRIES) throw new IOException("Git tree entry limit exceeded");
		var items=new ArrayList<Item>(children.size());
		var checker=new ObjectChecker();
		for (var e:children.entrySet()) {
			items.add(new Item(checkName(e.getKey(),checker),e.getValue()));
		}
		items.sort(null);
		var tree=new TreeFormatter();
		int treeBytes=0;
		for (var item:items) {
			var child=write(out,item.node,budget,depth+1);
			if (child==null) continue;
			treeBytes+=TreeFormatter.entrySize(mode(item.node),item.name.length);
			if (treeBytes>GitBudget.TREE_BYTES) throw new IOException("Git tree size limit exceeded");
			tree.append(item.name,mode(item.node),child);
		}
		// Like a Git working tree, transient empty directories have no index entry.
		if (treeBytes==0 && depth!=0) return null;
		return out.insert(tree);
	}
}
