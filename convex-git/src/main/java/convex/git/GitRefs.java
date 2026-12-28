package convex.git;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.Repository;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.lattice.fs.DLFSSnapshot;

/** A separate, finite ref namespace. Slashes in branch names create directories. */
final class GitRefs implements DLFSSnapshot {
	private final Map<AString,DLFSSnapshot> entries=new HashMap<>();

	static DLFSSnapshot capture(Repository repo,GitObjects objects) throws IOException {
		var root=new GitRefs();
		var budget=new GitBudget();
		int remaining=GitBudget.REFS;
		for (String prefix:new String[]{Constants.R_HEADS,Constants.R_TAGS}) {
			var group=root.folder(prefix.equals(Constants.R_HEADS)?"branches":"tags");
			var refs=repo.getRefDatabase().getRefsByPrefix(prefix);
			if ((remaining-=refs.size())<0) throw new IOException("Git reference limit exceeded");
			for (var ref:refs) {
				if (ref.getObjectId()==null) continue;
				String name=ref.getName().substring(prefix.length());
				if (name.length()>4096) throw new IOException("Git reference name too long");
				budget.path(name.length());
				var names=name.split("/");
				GitBudget.depth(names.length+1);
				budget.visit(names.length);
				var commit=objects.commit(ref.getObjectId(),budget);
				if (commit==null) continue;
				var entry=new GitEntry(objects,GitEntry.node(FileMode.TREE,commit.tree(),null));
				var dir=group;
				for (int i=0;i<names.length-1;i++) dir=dir.folder(names[i]);
				var leaf=Strings.create(names[names.length-1]);
				GitObjects.checkName(leaf);
				if (dir.entries.putIfAbsent(leaf,entry)!=null) throw new IOException("Conflicting Git refs");
			}
		}
		return root;
	}

	private GitRefs folder(String name) throws IOException {
		var key=Strings.create(name);
		GitObjects.checkName(key);
		if (entries.computeIfAbsent(key,k -> new GitRefs()) instanceof GitRefs dir) return dir;
		throw new IOException("Conflicting Git refs");
	}

	@Override public Iterable<AString> names() { return Collections.unmodifiableSet(entries.keySet()); }
	@Override public DLFSSnapshot child(AString name) { return entries.get(name); }
	@Override public AVector<ACell> toNode() { return GitExport.render(this); }
}
