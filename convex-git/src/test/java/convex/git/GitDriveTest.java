package convex.git;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.TagBuilder;
import org.eclipse.jgit.lib.TreeFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import convex.core.data.Blobs;
import convex.core.data.Keyword;
import convex.core.data.Strings;
import convex.core.store.MemoryStore;
import convex.lattice.MergeConflictException;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.fs.ConditionFailedException;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSCondition;

class GitDriveTest {
	private static final PersonIdent AUTHOR=new PersonIdent("Agent","test@example.org",Instant.ofEpochSecond(1700000000),ZoneOffset.UTC);
	@TempDir Path dir;
	private Git git;
	private GitRepository repo;
	private ObjectId base,docs,blob;

	@BeforeEach void setup() throws Exception {
		git=Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call();
		var db=git.getRepository();
		try (var out=db.newObjectInserter()) {
			blob=out.insert(Constants.OBJ_BLOB,"hello".getBytes(UTF_8));
			var sub=new TreeFormatter();
			sub.append("note",FileMode.REGULAR_FILE,blob);
			docs=out.insert(sub);
			var root=new TreeFormatter();
			root.append("branches",FileMode.REGULAR_FILE,blob);
			root.append("docs",FileMode.TREE,docs);
			root.append("link",FileMode.SYMLINK,out.insert(Constants.OBJ_BLOB,"../outside".getBytes(UTF_8)));
			root.append("run",FileMode.EXECUTABLE_FILE,blob);
			root.append("sub",FileMode.GITLINK,ObjectId.fromString("a".repeat(40)));
			var commit=new CommitBuilder();
			commit.setAuthor(AUTHOR);
			commit.setCommitter(AUTHOR);
			commit.setMessage("base");
			commit.setTreeId(out.insert(root));
			base=out.insert(commit);
			out.flush();
		}
		var update=db.updateRef("refs/heads/main");
		update.setNewObjectId(base);
		assertEquals(RefUpdate.Result.NEW,update.update());
		git.tag().setName("v1").setTagger(AUTHOR).setMessage("release").call();
		repo=GitRepository.open(dir);
	}

	@AfterEach void close() {
		if (repo!=null) repo.close();
		if (git!=null) git.close();
	}

	@Test void revisionPathsAndTreeModes() throws IOException {
		var entry=repo.entry("v1:docs/note");
		assertEquals(blob,entry.objectId());
		assertEquals(5,entry.size());
		assertEquals("100644",entry.metadata().get(Keyword.create("mode")).toString());
		assertEquals("040000",repo.entry("main:").metadata().get(Keyword.create("mode")).toString());
		assertEquals(FileMode.EXECUTABLE_FILE,repo.entry(base.name()+":run").mode());
		assertThrows(NoSuchFileException.class,() -> repo.entry("main:missing"));
		assertThrows(NoSuchFileException.class,() -> repo.snapshot("unknown"));
		try (var snap=repo.snapshot("HEAD")) {
			var fs=snap.fileSystem();
			assertEquals(base,snap.baseCommit());
			assertTrue(fs.isReadOnly());
			assertEquals("hello",Files.readString(fs.getPath("/branches")));
			assertEquals("hello",Files.readString(fs.getPath("/docs/note")));
			assertFalse(Files.isSameFile(fs.getPath("/run"),fs.getPath("/branches")));
			assertThrows(ReadOnlyFileSystemException.class,() -> Files.writeString(fs.getPath("/run"),"no"));
			assertFalse(Files.exists(fs.getPath("/.git")));
			try (var listing=Files.list(fs.getPath("/docs"))) {
				assertEquals(List.of("note"),listing.map(p -> p.getFileName().toString()).toList());
			}
		}
	}

	@Test void linksAreDataAndNeverHostPaths() throws IOException {
		var fs=repo.workingCopy("main").fileSystem();
		assertEquals("../outside",Files.readString(fs.getPath("/link")));
		assertEquals("a".repeat(40),Files.readString(fs.getPath("/sub")));
		assertThrows(FileSystemException.class,() -> Files.writeString(fs.getPath("/link"),"new"));
		assertThrows(FileSystemException.class,() -> Files.writeString(fs.getPath("/sub"),"new"));
		assertThrows(IOException.class,() -> Files.createDirectory(fs.getPath("/.git")));
		assertThrows(IOException.class,() -> Files.createFile(fs.getPath("/docs/.git")));
	}

	@Test void draftAndForkArePrivateUntilLocalCommit() throws IOException {
		var drive=repo.workingCopy("main");
		var saved=drive.snapshot();
		var work=drive.fork();
		work.execute(draft -> {
			draft.resolve("run").setData(Strings.create("script").toBlob());
			draft.resolve("docs/note").delete();
			assertTrue(work.resolve("docs/note").exists());
		});
		assertTrue(drive.resolve("docs/note").exists());
		work.sync();
		assertFalse(drive.resolve("docs/note").exists());
		assertTrue(saved.resolve("docs/note").exists());
		var temp=saved.fork();
		temp.resolve("run").delete();
		assertThrows(ReadOnlyCursorException.class,temp::sync);
		assertTrue(saved.resolve("run").exists());
		assertEquals(base,git.getRepository().resolve("HEAD"));
		assertFalse(Files.exists(dir.resolve("run")));
		assertFalse(Files.exists(dir.resolve(".git/index")));
	}

	@Test void failedTransactionAndConcurrentForkDoNotClobberChanges() throws IOException {
		var drive=repo.workingCopy("main");
		var before=drive.value();
		assertThrows(UncheckedIOException.class,() -> drive.execute(draft -> {
			draft.resolve("run").delete();
			draft.resolve("missing/new").setData(Strings.create("x").toBlob());
		}));
		assertSame(before,drive.value());
		var fork=drive.fork();
		fork.resolve("run").delete();
		drive.resolve("run").setData(Strings.create("changed").toBlob());
		assertThrows(MergeConflictException.class,fork::sync);
		assertFalse(fork.resolve("run").exists());
		assertEquals("changed",Files.readString(drive.fileSystem().getPath("run")));
	}

	@Test void conditionalWriteChecksCurrentStateAtCommit() throws IOException {
		var drive=repo.workingCopy("main");
		try (var writer=drive.resolve("docs").newWriter(DLFSCondition.ABSENT_OR_REGULAR_FILE)) {
			assertFalse(assertThrows(ConditionFailedException.class,writer::commit).wasAbsent());
		}
		var file=drive.resolve("docs/note");
		try (var writer=file.newWriter(DLFSCondition.REGULAR_FILE)) {
			writer.write(42);
			file.delete();
			assertTrue(assertThrows(ConditionFailedException.class,writer::commit).wasAbsent());
		}
		assertFalse(file.exists());
	}

	@Test void directoryMoveAndDeleteKeepUnchangedTreesById() throws IOException {
		var work=repo.workingCopy("main");
		var fs=work.fileSystem();
		var source=fs.getPath("/docs");
		assertThrows(DirectoryNotEmptyException.class,() -> Files.delete(source));
		assertThrows(FileSystemException.class,() -> Files.move(source,source.resolve("nested")));
		Files.createDirectory(fs.getPath("dest"));
		Files.move(source,fs.getPath("/dest/docs"),StandardCopyOption.ATOMIC_MOVE);
		assertFalse(Files.exists(source));
		assertEquals("hello",Files.readString(fs.getPath("/dest/docs/note")));
		repo.createBranch("agent/move",work,AUTHOR,"move");
		assertEquals(docs,repo.entry("agent/move:dest/docs").objectId());
		assertThrows(NoSuchFileException.class,() -> repo.entry("agent/move:docs"));
		assertEquals(docs,repo.entry("main:docs").objectId());
	}

	@Test void publishedVersionIsIndependentOfLaterEdits() throws IOException {
		var work=repo.workingCopy("main");
		var fs=work.fileSystem();
		Files.writeString(fs.getPath("run"),"!",StandardOpenOption.APPEND);
		Files.writeString(fs.getPath("docs.txt"),"sibling");
		Files.writeString(fs.getPath("docs/λ.txt"),"text");
		work.setExecutable("branches",true);
		var reviewed=work.snapshot();
		Files.delete(fs.getPath("run"));
		var commit=repo.createBranch("agent/task",reviewed,AUTHOR,"agent work");
		assertEquals(base,git.getRepository().parseCommit(commit).getParent(0).getId());
		assertEquals(base,git.getRepository().resolve("HEAD"));
		assertEquals("hello!",Files.readString(repo.snapshot(commit.name()).fileSystem().getPath("/run")));
		assertEquals(FileMode.EXECUTABLE_FILE,repo.entry("agent/task:run").mode());
		assertEquals(FileMode.EXECUTABLE_FILE,repo.entry("agent/task:branches").mode());
		assertEquals(blob,repo.entry("agent/task:branches").objectId());
		assertEquals(FileMode.SYMLINK,repo.entry("agent/task:link").mode());
		assertEquals(FileMode.GITLINK,repo.entry("agent/task:sub").mode());
		assertThrows(FileAlreadyExistsException.class,() -> repo.createBranch("agent/task",work,AUTHOR,"again"));
	}

	@Test void compareAndSetAndReadOnlyBranchViews() throws IOException {
		repo.createBranch("agent/test",repo.workingCopy("main"),AUTHOR,"start");
		var first=repo.workingCopy("agent/test");
		var second=repo.workingCopy("agent/test");
		var refs=repo.browse();
		try (var live=repo.follow("agent/test");var browser=DLFS.mount(() -> refs)) {
			assertEquals("hello",Files.readString(browser.getPath("/tags/v1/run")));
			assertEquals("hello",Files.readString(live.getPath("run")));
			Files.writeString(first.fileSystem().getPath("run"),"first");
			var commit=repo.advanceBranch("agent/test",first,AUTHOR,"first");
			assertEquals("first",Files.readString(live.getPath("run")));
			assertEquals("hello",Files.readString(browser.getPath("/branches/agent/test/run")));
			assertThrows(FileSystemException.class,() -> repo.advanceBranch("agent/test",second,AUTHOR,"stale"));
			assertEquals(commit,git.getRepository().resolve("agent/test"));
		}
	}

	@Test void publicationCannotChangeTheCheckoutOrEscapeHeads() throws IOException {
		var work=repo.workingCopy("main");
		for (var invalid:List.of("HEAD","refs/tags/v1","../other","bad..branch")) {
			assertThrows(IllegalArgumentException.class,() -> repo.createBranch(invalid,work,AUTHOR,"no"));
		}
		assertThrows(FileSystemException.class,() -> repo.advanceBranch("main",work,AUTHOR,"no"));
		assertEquals(base,git.getRepository().resolve("HEAD"));
	}

	@Test void reftableCheckoutIsProtected() throws IOException {
		repo.close();
		var db=(org.eclipse.jgit.internal.storage.file.FileRepository)git.getRepository();
		db.convertRefStorage("reftable",false,false);
		repo=GitRepository.open(dir);
		assertEquals(base,repo.snapshot("HEAD").baseCommit());
		var work=repo.workingCopy("main");
		work.resolve("run").delete();
		assertThrows(FileSystemException.class,() -> repo.advanceBranch("main",work,AUTHOR,"no"));
		assertEquals(base,repo.snapshot("HEAD").baseCommit());
		assertEquals(base,repo.snapshot("main").baseCommit());
		var id=repo.createBranch("review",work,AUTHOR,"review");
		assertEquals(id,repo.snapshot("review").baseCommit());
		assertEquals(base,repo.snapshot("HEAD").baseCommit());
	}

	@Test void revisionSelectionIsBounded() throws IOException {
		assertThrows(IllegalArgumentException.class,() -> repo.snapshot("HEAD~1"));
		ObjectId target=base;
		try (var out=git.getRepository().newObjectInserter()) {
			for (int i=0;i<=GitBudget.TAGS;i++) {
				var tag=new TagBuilder();
				tag.setObjectId(target,i==0?Constants.OBJ_COMMIT:Constants.OBJ_TAG);
				tag.setTag("v"+i);
				tag.setTagger(AUTHOR);
				tag.setMessage("annotated");
				target=out.insert(tag);
				out.flush();
				if (i==GitBudget.TAGS-1) assertEquals(base,repo.snapshot(target.name()).baseCommit());
			}
		}
		String revision=target.name();
		assertThrows(IOException.class,() -> repo.snapshot(revision));
	}

	@Test void reviewChargesTheSameTreeAtBothNames() throws IOException {
		var work=repo.workingCopy("main");
		var before=work.entry();
		work.move("docs","manual");
		var budget=new GitBudget();
		budget.visit(GitBudget.ENTRIES-3);
		assertThrows(IOException.class,() -> GitChange.between(before,work.entry(),budget));
		assertEquals(2,work.changes().size());
	}

	@Test void exportCountsAllFilesAcrossTheCapturedView() throws IOException {
		var view=repo.browse();
		var budget=new GitBudget();
		budget.data(GitBudget.BLOB_BYTES-5);
		assertThrows(UncheckedIOException.class,() -> new GitExport(view,budget,0).toNode());
		assertNotNull(view.toNode());
		assertNotNull(repo.snapshot("main").entry().toNode());
	}

	@Test void overLimitEditsLeaveTheWorkingCopyAlone() throws IOException {
		var work=repo.workingCopy("main");
		var fs=work.fileSystem();
		var before=work.value();
		GitBudget.depth(GitBudget.DEPTH);
		GitBudget.blob(GitBudget.BLOB_BYTES);
		assertThrows(IOException.class,() -> Files.createDirectory(fs.getPath("a/".repeat(GitBudget.DEPTH)+"b")));
		assertThrows(IOException.class,() -> fs.install(fs.getPath("run"),
			Blobs.createZero(GitBudget.BLOB_BYTES+1L),DLFSCondition.ANY));
		assertSame(before,work.value());
	}

	@Test void publicationLimitFailureLeavesTheBranchUncreated() throws IOException {
		var work=repo.workingCopy("main");
		assertThrows(IOException.class,() -> repo.createBranch("large",work,AUTHOR,"x".repeat(GitBudget.HEADER_BYTES)));
		assertNull(git.getRepository().exactRef("refs/heads/large"));
		assertEquals(base,repo.snapshot("main").baseCommit());
	}

	@Test void reviewComparesAgainstTheCommitWithoutPublishing() throws IOException {
		var work=repo.workingCopy("main");
		var fs=work.fileSystem();
		Files.writeString(fs.getPath("branches"),"hello");
		Files.createDirectory(fs.getPath("empty"));
		assertTrue(work.changes().isEmpty());
		Files.move(fs.getPath("docs/note"),fs.getPath("new"));
		work.setExecutable("run",false);
		assertEquals(List.of("D docs/note","A new","M run"),
			work.changes().stream().map(c -> c.status()+" "+c.path()).toList());
		assertEquals(base,git.getRepository().resolve("HEAD"));
		repo.createBranch("agent/review",work,AUTHOR,"changes");
		assertThrows(NoSuchFileException.class,() -> repo.entry("agent/review:empty"));
		assertThrows(NoSuchFileException.class,() -> repo.entry("agent/review:docs"));
		assertEquals(blob,repo.entry("agent/review:new").objectId());
	}

	@Test void binaryContentRoundTripsThroughThePersister() throws IOException {
		byte[] bytes=new byte[140000];
		new java.util.Random(19).nextBytes(bytes);
		try (var store=new MemoryStore(); var backed=GitRepository.open(dir,store)) {
			var work=backed.workingCopy("main");
			work.resolve("binary").write(new java.io.ByteArrayInputStream(bytes));
			backed.createBranch("agent/binary",work,AUTHOR,"binary");
			assertArrayEquals(bytes,backed.entry("agent/binary:binary").data().getBytes());
			assertThrows(IllegalArgumentException.class,() -> repo.createBranch("foreign",work,AUTHOR,"no"));
		}
	}

	@Test void bareRepositoryHasNoCheckedOutBranch() throws Exception {
		var path=dir.resolve("bare.git");
		try (var bare=Git.cloneRepository().setURI(dir.toUri().toString()).setBare(true).setDirectory(path.toFile()).call();
				var local=GitRepository.open(path)) {
			var work=local.workingCopy("main");
			work.resolve("run").delete();
			var id=local.advanceBranch("main",work,AUTHOR,"remove");
			assertEquals(id,bare.getRepository().resolve("main"));
			assertEquals(base,repo.snapshot("main").baseCommit());
		}
	}

	@Test void linkedCheckoutPreventsPublication() throws Exception {
		requireNativeGit();
		var linked=dir.resolve("worktree");
		nativeGit("worktree","add","--no-checkout","-b","linked",linked.toString(),"main");
		try (var host=GitRepository.open(linked)) {
			assertEquals(base,host.snapshot("HEAD").baseCommit());
			assertThrows(FileSystemException.class,() -> host.advanceBranch("main",host.workingCopy("main"),AUTHOR,"no"));
		}
		assertThrows(FileSystemException.class,() -> repo.advanceBranch("linked",repo.workingCopy("linked"),AUTHOR,"no"));
	}

	private static void requireNativeGit() throws Exception {
		try { new ProcessBuilder("git","--version").start().waitFor(); }
		catch (IOException e) { Assumptions.abort("Native Git unavailable"); }
	}

	@Test void nativeGitCanReadThePublishedCommit() throws Exception {
		requireNativeGit();
		var work=repo.workingCopy("main");
		Files.writeString(work.fileSystem().getPath("docs.txt"),"sibling");
		Files.writeString(work.fileSystem().getPath("docs/note"),"edited");
		var review=work.changes().stream().map(c -> c.status()+"\t"+c.path()).toList();
		var id=repo.createBranch("agent/native",work,AUTHOR,"native test");
		assertEquals(review,nativeGit("diff","--no-renames","--name-status",base.name(),id.name()).lines().toList());
		assertEquals("edited",nativeGit("show","agent/native:docs/note"));
		assertEquals("100755 blob "+blob.name()+"\trun",nativeGit("ls-tree",id.name(),"run").strip());
		nativeGit("fsck","--strict","--no-dangling");
	}

	private String nativeGit(String... args) throws Exception {
		var command=new java.util.ArrayList<>(List.of("git","-C",dir.toString()));
		command.addAll(List.of(args));
		var builder=new ProcessBuilder(command).redirectErrorStream(true);
		builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
		builder.environment().put("GIT_CONFIG_GLOBAL",dir.resolve("no-global-config").toString());
		builder.environment().put("GIT_CONFIG_NOSYSTEM","1");
		var p=builder.start();
		var output=new String(p.getInputStream().readAllBytes(),UTF_8);
		assertEquals(0,p.waitFor(),output);
		return output;
	}
}
