package convex.git;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;

import convex.core.data.AString;

/**
 * One file difference against the base commit, with Git name-status letters.
 * Paths are repository-relative. Either side may be absent. Renames appear
 * as deletion and addition, so a reviewer can inspect both paths directly.
 */
public record GitChange(String path, GitEntry before, GitEntry after) {
	public char status() {
		if (before==null) return 'A';
		if (after==null) return 'D';
		return (before.mode().getBits() & FileMode.TYPE_MASK)==(after.mode().getBits() & FileMode.TYPE_MASK)?'M':'T';
	}

	static List<GitChange> between(GitEntry base,GitEntry work,GitBudget budget) throws IOException {
		var result=new ArrayList<GitChange>();
		compare("",base,work,result,budget,0);
		// Compare complete paths: "docs.txt" comes before "docs/note".
		result.sort(Comparator.comparing(GitChange::path));
		return List.copyOf(result);
	}

	private static void compare(String path,GitEntry a,GitEntry b,List<GitChange> result,
			GitBudget budget,int depth) throws IOException {
		GitBudget.depth(depth);
		budget.path(path.length());
		if (a!=null && b!=null && a.node.equals(b.node)) return;
		boolean left=a!=null && a.isDirectory(), right=b!=null && b.isDirectory();
		if (!left && !right) {
			if (a!=null && b!=null && a.mode()==b.mode() && a.objectId().equals(contentId(b,budget))) return;
			if (a!=null || b!=null) result.add(new GitChange(path,a,b));
			return;
		}
		if (a!=null && !left) result.add(new GitChange(path,a,null));
		if (b!=null && !right) result.add(new GitChange(path,null,b));
		var names=new HashSet<AString>();
		if (left && right && a.objectId().equals(GitEntry.id(b.node.get(1)))) {
			// The underlying directory is unchanged. Only overlay names can differ.
			var changes=GitEntry.edits(b.node);
			budget.visit(changes.size());
			names.addAll(changes.keySet());
		} else {
			if (left) addChildren(a,names,budget);
			if (right) addChildren(b,names,budget);
		}
		for (var name:names) {
			String child=path.isEmpty()?name.toString():path+"/"+name;
			compare(child,left?a.child(name):null,right?b.child(name):null,result,budget,depth+1);
		}
	}

	private static void addChildren(GitEntry entry,HashSet<AString> names,GitBudget budget) throws IOException {
		var children=entry.children();
		budget.visit(children.size());
		names.addAll(children.keySet());
	}

	// Editing and then restoring the original bytes should give a clean review.
	// Formatter computes the ID locally without inserting even a temporary object.
	private static ObjectId contentId(GitEntry entry,GitBudget budget) throws IOException {
		if (entry.objectId()!=null) return entry.objectId();
		var data=entry.data();
		budget.data(data.count());
		try (var formatter=new ObjectInserter.Formatter(); var in=data.getInputStream()) {
			return formatter.idFor(Constants.OBJ_BLOB,data.count(),in);
		}
	}
}
