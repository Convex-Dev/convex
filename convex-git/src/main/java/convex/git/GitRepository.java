package convex.git;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Objects;

import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.core.store.Persister;
import convex.lattice.cursor.Cursors;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSSnapshot;
import convex.lattice.fs.DLFileSystem;

/**
 * Host handle for a local Git repository. Keep this open while using its drives.
 * Only explicit publication writes Git objects or refs. No checkout, staging,
 * remote access or implicit use of the process working directory.
 */
public final class GitRepository implements AutoCloseable {
	private final Repository repo;
	private final GitObjects objects;

	private GitRepository(Repository repo,Persister persister) {
		this.repo=repo;
		this.objects=new GitObjects(repo,persister);
	}

	/** Open a working tree root, Git directory or bare repository. */
	public static GitRepository open(Path path) throws IOException { return open(path,null); }

	/** The optional caller-owned persister checkpoints large reads and edits. */
	public static GitRepository open(Path path,Persister persister) throws IOException {
		var root=path.toRealPath();
		var builder=new FileRepositoryBuilder().setMustExist(true);
		if (Files.exists(root.resolve(".git"))) builder.setWorkTree(root.toFile());
		else builder.setGitDir(root.toFile());
		return new GitRepository(builder.build(),persister);
	}

	private AVector<ACell> state(String revision) throws IOException {
		objects.checkOpen();
		if (revision.isBlank() || revision.indexOf(':')>=0) throw new IllegalArgumentException("Expected a commit revision");
		var id=repo.resolve(revision+"^{commit}");
		if (id==null) throw new NoSuchFileException(revision);
		var commit=repo.parseCommit(id);
		return Vectors.create(GitEntry.bytes(commit),GitEntry.node(FileMode.TREE,commit.getTree(),null));
	}

	/** Resolve a revision once. All descendants keep this version. */
	public GitDrive snapshot(String revision) throws IOException {
		return new GitDrive(objects,Cursors.immutable(state(revision)));
	}

	/** Independent editable root. Local fork sync and transactions end here. */
	public GitDrive workingCopy(String revision) throws IOException {
		return new GitDrive(objects,Cursors.root(state(revision)));
	}

	/** Resolve a Git revision:path expression relative to the commit root. */
	public GitEntry entry(String expression) throws IOException {
		int split=expression.indexOf(':');
		if (split<=0) throw new IllegalArgumentException("Expected revision:path");
		var drive=snapshot(expression.substring(0,split));
		String path=expression.substring(split+1);
		if (path.isEmpty()) return drive.entry();
		if (path.startsWith("/") || path.equals("..") || path.startsWith("../") || path.contains("/../") || path.endsWith("/..")) {
			throw new IllegalArgumentException("Expected a repository-relative path");
		}
		var entry=drive.entry().resolveRemaining(drive.resolve(path).path(),0);
		if (entry==null) throw new NoSuchFileException(expression);
		return entry;
	}

	/** Follow a local branch on each lookup. Open read channels keep their version. */
	public DLFileSystem follow(String branch) {
		String ref=branchRef(branch);
		return DLFS.mount(() -> {
			try { return snapshot(ref).entry(); }
			catch (IOException e) { throw new UncheckedIOException(e); }
		});
	}

	/** Capture local branch and tag trees for comparison without a checkout. */
	public DLFSSnapshot browse() throws IOException {
		objects.checkOpen();
		return GitRefs.capture(repo,objects);
	}

	/** Create a new local branch from a reviewed working version. Never overwrites a ref. */
	public ObjectId createBranch(String branch,GitDrive drive,PersonIdent author,String message) throws IOException {
		return publish(branch,drive,author,message,true);
	}

	/** Advance an existing local branch only from this working version's base commit. */
	public ObjectId advanceBranch(String branch,GitDrive drive,PersonIdent author,String message) throws IOException {
		return publish(branch,drive,author,message,false);
	}

	private ObjectId publish(String branch,GitDrive drive,PersonIdent author,String message,boolean create) throws IOException {
		objects.checkOpen();
		if (drive.objects!=objects) throw new IllegalArgumentException("Different Git repository binding");
		if (!drive.isOpen()) throw new java.nio.file.ClosedFileSystemException();
		Objects.requireNonNull(author);
		Objects.requireNonNull(message);
		var state=drive.value();
		var base=GitEntry.id(state.get(0));
		String name=branchRef(branch);
		var expected=create?ObjectId.zeroId():base;
		var current=repo.exactRef(name);
		if (create && current!=null) throw new FileAlreadyExistsException(name);
		if (!create && (current==null || current.isSymbolic() || !base.equals(current.getObjectId()))) {
			throw new FileSystemException(name,null,"Branch no longer points to the base commit");
		}
		checkWorktrees(name);
		ObjectId commit;
		try (var out=repo.newObjectInserter()) {
			var builder=new CommitBuilder();
			builder.setTreeId(objects.write(out,GitDrive.root(state)));
			builder.setParentId(base);
			builder.setAuthor(author);
			builder.setCommitter(author);
			builder.setMessage(message);
			commit=out.insert(builder);
			out.flush();
		}

		// The preflight above is advisory. The expected ID is checked again
		// under Git's ref lock. Never follow a symbolic ref or force an update.
		checkWorktrees(name);
		var update=repo.updateRef(name,true);
		if (update.getRef().isSymbolic()) throw new FileSystemException(name,null,"Symbolic branch");
		update.setExpectedOldObjectId(expected);
		update.setNewObjectId(commit);
		update.setRefLogIdent(author);
		update.setRefLogMessage("commit: "+message.lines().findFirst().orElse(""),false);
		var result=update.update();
		if (result!=(create?RefUpdate.Result.NEW:RefUpdate.Result.FAST_FORWARD)) {
			throw new FileSystemException(name,null,"Git ref update failed: "+result);
		}
		return commit;
	}

	private static String branchRef(String branch) {
		String name=Constants.R_HEADS+branch;
		if (branch.startsWith("-") || branch.startsWith("refs/") || branch.equals("HEAD") || !Repository.isValidRefName(name)) {
			throw new IllegalArgumentException("Expected a local branch name");
		}
		return name;
	}

	// A ref update cannot coordinate with simultaneous checkouts. Hosts must
	// serialise checkout changes with publication to the same branch.
	private void checkWorktrees(String name) throws IOException {
		var common=repo.getCommonDirectory().toPath();
		if (!repo.isBare()) checkHead(common,name);
		var worktrees=common.resolve("worktrees");
		if (Files.isDirectory(worktrees)) {
			try (var linked=Files.newDirectoryStream(worktrees)) {
				for (Path dir:linked) checkHead(dir,name);
			}
		}
	}

	private static void checkHead(Path dir,String name) throws IOException {
		String head=Files.readString(dir.resolve(Constants.HEAD)).strip();
		if (head.startsWith("ref:") && head.substring(4).strip().equalsIgnoreCase(name)) {
			throw new FileSystemException(name,null,"Branch is checked out in a working tree");
		}
	}

	@Override public void close() {
		objects.close();
		repo.close();
	}
}
