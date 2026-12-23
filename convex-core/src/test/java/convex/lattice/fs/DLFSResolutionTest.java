package convex.lattice.fs;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import convex.core.data.AString;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;

class DLFSResolutionTest {
	private static final AString MOUNT=Strings.create("mount");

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
