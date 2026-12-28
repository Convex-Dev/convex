package convex.lattice.fs;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.Cursors;
import convex.lattice.fs.impl.DLFSDirectory;
import convex.lattice.fs.impl.ViewFileSystem;

class DLFSResolutionTest {
	private static final AString MOUNT=Strings.create("mount");

	@Test void aPathAndItsRelativeNamesAreDistinctUntilResolved() throws IOException {
		try (var fs=DLFS.create()) {
			var absolute=fs.getPath("/docs/note");
			var relative=fs.getPath("docs/note");
			assertNotEquals(absolute,relative);
			assertNotEquals(0,absolute.compareTo(relative));
			assertFalse(absolute.equals((DLPath)null));
			assertEquals(absolute,relative.toAbsolutePath());
			assertEquals(absolute,fs.localPath(relative));
			assertNotEquals(fs.getRoot(),fs.getEmptyPath());
		}
	}

	@Test void suffixesMatchTrailingNamesAndAnAbsoluteSuffixRequiresTheWholePath() throws IOException {
		try (var fs=DLFS.create();var other=DLFS.create()) {
			var path=fs.getPath("/docs/drafts/note");
			assertTrue(path.endsWith("note"));
			assertTrue(path.endsWith(fs.getPath("drafts/note")));
			assertTrue(path.endsWith("/docs/drafts/note"));
			assertFalse(path.endsWith("/docs"));
			assertFalse(path.endsWith("/drafts/note"));
			assertFalse(path.endsWith("ote"));
			assertFalse(path.endsWith(other.getPath("note")));
			assertFalse(fs.getPath("docs/note").endsWith("docs"));
			assertFalse(path.endsWith(fs.getEmptyPath()));
			assertTrue(fs.getRoot().endsWith("/"));
			assertFalse(path.endsWith("/"));
		}
	}

	@Test void dispatchesOriginalPathAtTheMountBoundary() throws Exception {
		var calls=new AtomicInteger();
		var seen=new AtomicReference<DLPath>();
		var leaf=DLFSEntry.file(MOUNT.toBlob(),CVMLong.ONE);
		var branch=new DLFSSnapshot.PathResolver() {
			@Override public DLFSSnapshot resolveRemaining(DLPath path,int start) {
				calls.incrementAndGet();
				seen.set(path);
				assertEquals(2,start);
				assertEquals("table",path.getCVMName(start).toString());
				assertEquals("key",path.getCVMName(start+1).toString());
				return leaf;
			}
			@Override public DLFSSnapshot child(AString name) { throw new AssertionError("Walked a bulk path"); }
		};
		var root=DLFSEntry.directory(Map.of(MOUNT,DLFSEntry.directory(Map.of(MOUNT,branch))));
		try (var fs=DLFS.mount(() -> root)) {
			var path=fs.getPath("/mount/mount/table/key");
			assertSame(leaf,fs.entry(path));
			assertSame(path,seen.get());
			assertSame(branch,fs.entry(fs.getPath("/mount/mount")));
			assertSame(leaf,leaf.resolve(path,4));
			assertThrows(IndexOutOfBoundsException.class,() -> root.resolve(path,-1));
			assertThrows(IndexOutOfBoundsException.class,() -> root.resolve(path,5));
			assertEquals(1,calls.get());
		}
	}

	@Test void virtualWalkIsIterativeEvenForCyclicEntries() throws Exception {
		var loop=new DLFSSnapshot() {
			@Override public DLFSSnapshot child(AString name) { return MOUNT.equals(name)?this:null; }
		};
		try (var fs=DLFS.mount(() -> loop)) {
			assertSame(loop,fs.entry(fs.getPath("/mount".repeat(10000))));
		}
	}

	@Test void nativeSuffixSharesTheNodeAndChecksFileAncestors() throws Exception {
		try (var local=DLFS.create();
				var view=DLFS.mount(() -> DLFSEntry.directory(Map.of(MOUNT,DLFSEntry.of(local.getCursor().get()))))) {
			Files.createDirectories(local.getPath("/a/b/c"));
			var file=local.getPath("/a/b/c/note");
			Files.writeString(file,"first");
			var path=view.getPath("/mount/a/b/c/note");
			assertSame(local.getNode(file),view.entry(path).toNode());
			assertNull(view.entry(view.getPath("/mount/a/missing")));
			assertThrows(NotDirectoryException.class,() -> view.entry(view.getPath("/mount/a/b/c/note/more")));
			try (var live=Files.newInputStream(file);var snapshot=Files.newInputStream(path)) {
				Files.writeString(file,"second");
				assertArrayEquals("second".getBytes(StandardCharsets.UTF_8),live.readAllBytes());
				assertArrayEquals("first".getBytes(StandardCharsets.UTF_8),snapshot.readAllBytes());
			}
			assertEquals("second",Files.readString(path));
		}
	}

	@Test void copiesOutOfAReadOnlyViewButNeverIntoOne() throws Exception {
		var virtual=new DLFSSnapshot() {
			@Override public Iterable<AString> names() { throw new AssertionError("Shallow copy listed the directory"); }
			@Override public AString metadata() { return MOUNT; }
			@Override public CVMLong modified() { return CVMLong.create(123); }
		};
		try (var local=DLFS.create();var target=DLFS.create();
				var view=DLFS.mount(() -> DLFSEntry.directory(Map.of(
					MOUNT,DLFSEntry.of(local.getCursor().get()),Strings.create("virtual"),virtual)))) {
			Files.createDirectory(local.getPath("/d"));
			var source=Files.writeString(local.getPath("/d/note"),"first");
			Files.setLastModifiedTime(source,FileTime.fromMillis(123));
			var note=view.getPath("/mount/d/note");
			var copy=target.getPath("/copy");

			Files.copy(note,copy);
			assertEquals("first",Files.readString(copy));
			assertThrows(FileAlreadyExistsException.class,() -> Files.copy(note,copy));
			Files.writeString(source,"second");
			Files.setLastModifiedTime(source,FileTime.fromMillis(123));
			assertEquals("first",Files.readString(copy));
			Files.copy(note,copy,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.COPY_ATTRIBUTES);
			assertEquals("second",Files.readString(copy));
			assertEquals(123,Files.getLastModifiedTime(copy).toMillis());

			Files.copy(view.getPath("/mount/d"),target.getPath("/shallow"));
			assertFalse(Files.exists(target.getPath("/shallow/note")));
			Files.copy(view.getPath("/mount/d"),target.getPath("/deep"),DLFSOption.RECURSIVE);
			assertEquals("second",Files.readString(target.getPath("/deep/note")));
			Files.copy(view.getPath("/virtual"),target.getPath("/virtual"),StandardCopyOption.COPY_ATTRIBUTES);
			assertTrue(Files.isDirectory(target.getPath("/virtual")));
			assertEquals(MOUNT,target.entry(target.getPath("/virtual")).metadata());
			assertEquals(123,Files.getLastModifiedTime(target.getPath("/virtual")).toMillis());

			assertThrows(NoSuchFileException.class,() -> Files.copy(view.getPath("/missing"),target.getPath("/x")));
			assertThrows(NoSuchFileException.class,() -> Files.copy(note,target.getPath("/none/x")));
			assertThrows(ReadOnlyFileSystemException.class,() -> Files.copy(note,view.getPath("/mount/x")));
			assertThrows(ReadOnlyFileSystemException.class,() -> Files.copy(copy,view.getPath("/mount/x")));
			assertThrows(ReadOnlyFileSystemException.class,() -> Files.move(note,target.getPath("/moved")));
			assertFalse(Files.exists(local.getPath("/x")));
			assertEquals("second",Files.readString(source));
		}
	}

	@Test void genericAdapterUsesTheDirectoryComponentsEditsAndClock() throws IOException {
		var root=Cursors.root(DLFSLattice.INSTANCE.zero());
		try (var drive=new DLFSDirectory(root,null,() -> CVMLong.create(456));
				var fs=new ViewFileSystem(drive)) {
			var dir=fs.getPath("/docs");
			Files.createDirectory(dir);
			var file=fs.getPath("docs/./note");
			Files.writeString(file,"one");
			fs.setMetadata(file,MOUNT);
			Files.setLastModifiedTime(file,FileTime.fromMillis(123));
			var note=drive.resolve("docs/note");
			assertEquals(MOUNT,note.metadata());
			assertEquals(123,note.modified().longValue());
			assertEquals(456,DLFSNode.getUTime(root.get()).longValue());
			var target=fs.getPath("/target");
			Files.createFile(target);
			assertThrows(FileAlreadyExistsException.class,() -> Files.move(file,target));
			Files.move(file,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
			assertFalse(note.exists());
			assertEquals("one",Files.readString(target));
			Files.delete(dir);
			assertFalse(drive.resolve("docs").exists());
		}
	}

	@Test void shallowNativeCopyKeepsExtensionsButOmitsChildrenAndTombstones() throws IOException {
		try (var local=DLFS.create();var target=DLFS.create()) {
			Files.createFile(local.getPath("/live"));
			Files.delete(Files.createFile(local.getPath("/gone")));
			var node=DLFSNode.withMTime(local.getCursor().get(),CVMLong.create(123)).conj(MOUNT);
			assertFalse(DLFSNode.getTombstones(node).isEmpty());
			var root=DLFSEntry.directory(Map.of(MOUNT,DLFSEntry.of(node)));
			try (var view=DLFS.mount(() -> root)) {
				var copy=target.getPath("/copy");
				Files.copy(view.getPath("/mount"),copy,StandardCopyOption.COPY_ATTRIBUTES);
				var copied=target.getNode(copy);
				assertTrue(DLFSNode.getDirectoryEntries(copied).isEmpty());
				assertTrue(DLFSNode.getTombstones(copied).isEmpty());
				assertEquals(MOUNT,copied.get(6));
				assertEquals(DLFSNode.getMTime(node),DLFSNode.getMTime(copied));
			}
		}
	}

	@Test void onlyRecursiveCopiesFollowVirtualCycles() throws IOException {
		var loop=new DLFSSnapshot() {
			@Override public Iterable<AString> names() { return List.of(MOUNT); }
			@Override public DLFSSnapshot child(AString name) { return MOUNT.equals(name)?this:null; }
		};
		try (var view=DLFS.mount(() -> loop);var target=DLFS.create()) {
			var source=view.getPath("/mount");
			var copy=target.getPath("/copy");
			Files.copy(source,copy);
			assertTrue(Files.isDirectory(copy));
			assertFalse(Files.exists(copy.resolve("mount")));
			var existing=Files.writeString(target.getPath("/existing"),"keep");
			assertThrows(FileSystemLoopException.class,() ->
				Files.copy(source,existing,StandardCopyOption.REPLACE_EXISTING,DLFSOption.RECURSIVE));
			assertEquals("keep",Files.readString(existing));
		}
	}

	@Test void copiesRenderGeneratedFilesOnceAndOnlyWhenIncluded() throws IOException {
		var renders=new AtomicInteger();
		var file=new DLFSSnapshot() {
			@Override public Blob data() {
				renders.incrementAndGet();
				return Blob.wrap(new byte[]{42});
			}
		};
		var directory=DLFSEntry.directory(Map.of(MOUNT,file));
		try (var view=DLFS.mount(() -> DLFSEntry.directory(Map.of(MOUNT,directory)));var target=DLFS.create()) {
			var source=view.getPath("/mount");
			Files.copy(source,target.getPath("/shallow"));
			assertEquals(0,renders.get());
			Files.copy(source.resolve("mount"),target.getPath("/file"));
			assertEquals(1,renders.get());
			Files.copy(source,target.getPath("/deep"),DLFSOption.RECURSIVE);
			assertEquals(2,renders.get());
			assertArrayEquals(new byte[]{42},Files.readAllBytes(target.getPath("/deep/mount")));
		}
	}

	@Test void normalisationIsSharedButResolvedEntriesAreNeverCached() throws IOException {
		try (var local=DLFS.create();var view=DLFS.mount(() -> DLFSEntry.of(local.getCursor().get()))) {
			Files.createDirectory(local.getPath("/d"));
			var file=local.getPath("d/.././file");
			Files.writeString(file,"data");
			for (var fs:new DLFileSystem[]{local,view}) {
				var p=fs.getPath("d/.././file");
				assertTrue(Files.exists(p));
				assertTrue(Files.isReadable(p));
				assertEquals(4,Files.size(p));
				assertEquals("data",Files.readString(p));
				assertTrue(Files.isSameFile(fs.getPath("/file"),p));
				try (var stream=Files.list(fs.getPath("/d/.."))) {
					assertEquals(2,stream.count());
				}
				assertThrows(NoSuchFileException.class,() -> Files.newDirectoryStream(fs.getPath("/missing")));
			}
			Files.setLastModifiedTime(file,FileTime.fromMillis(123));
			assertEquals(123,Files.getLastModifiedTime(view.getPath("/file")).toMillis());
			Files.delete(file);
			assertFalse(Files.exists(file));
			assertFalse(Files.exists(view.getPath("/file")));
		}
	}

	@Test void editsUseEveryOriginalNameAndPreserveSiblingsAndTombstones() throws Exception {
		try (var fs=DLFS.create()) {
			var dir=fs.getPath("/a/b/c/d");
			Files.createDirectories(dir);
			var sibling=fs.getPath("/a/other");
			Files.writeString(sibling,"keep");
			var retained=fs.getNode(sibling);
			var path=fs.getPath("/a/b/c/d/file");
			fs.install(path,MOUNT.toBlob(),DLFSCondition.ABSENT);
			assertSame(fs.getNode(dir),DLFSNode.resolveValidPath(fs.getCursor().get(),path,4));
			Files.delete(path);
			assertTrue(DLFSNode.getTombstones(fs.getNode(dir)).containsKey(path.getCVMFileName()));
			fs.install(path,MOUNT.toBlob(),DLFSCondition.ABSENT);
			assertTrue(DLFSNode.getTombstones(fs.getNode(dir)).isEmpty());
			assertSame(retained,fs.getNode(sibling));
		}
	}
}
