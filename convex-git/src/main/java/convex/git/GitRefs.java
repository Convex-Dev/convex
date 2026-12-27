package convex.git;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;

import convex.core.data.AString;
import convex.core.data.Strings;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLFSSnapshot;

/** A separate, finite ref namespace. Slashes in branch names create directories. */
final class GitRefs {
	private final Map<AString,GitRefs> folders=new HashMap<>();
	private final Map<AString,DLFSSnapshot> files=new HashMap<>();

	static DLFSSnapshot capture(Repository repo,GitObjects objects) throws IOException {
		var root=new GitRefs();
		try (var walk=new RevWalk(repo)) {
			walk.setRetainBody(false);
			for (String prefix:new String[]{Constants.R_HEADS,Constants.R_TAGS}) {
				var group=root.folder(prefix.equals(Constants.R_HEADS)?"branches":"tags");
				for (var ref:repo.getRefDatabase().getRefsByPrefix(prefix)) {
					if (ref.getObjectId()==null) continue;
					var object=walk.peel(walk.parseAny(ref.getObjectId()));
					if (!(object instanceof RevCommit commit)) continue;
					var entry=new GitEntry(objects,GitEntry.node(FileMode.TREE,commit.getTree(),null));
					var names=ref.getName().substring(prefix.length()).split("/");
					var dir=group;
					for (int i=0;i<names.length-1;i++) dir=dir.folder(names[i]);
					dir.files.put(Strings.create(names[names.length-1]),entry);
				}
			}
		}
		return root.freeze();
	}

	private GitRefs folder(String name) {
		return folders.computeIfAbsent(Strings.create(name),key -> new GitRefs());
	}

	private DLFSSnapshot freeze() {
		folders.forEach((name,dir) -> files.put(name,dir.freeze()));
		return DLFSEntry.directory(files);
	}
}
