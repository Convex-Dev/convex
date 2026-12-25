package convex.lattice.fs;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.UncheckedIOException;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.ProviderMismatchException;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Index;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.Cursors;
import convex.lattice.fs.impl.DLFSDirectory;
import convex.lattice.fs.impl.DLFSLocal;

class DLFSEntryTest {
	private static final AString A=Strings.create("a"), B=Strings.create("b");
	private static final CVMLong TIME=CVMLong.create(123);

	@Test void editingOneBranchSharesTheUntouchedSubtreeWithTheSnapshot() throws Exception {
		var ticks=new AtomicInteger();
		try (ADLFSDrive<?> drive=new DLFSDirectory(Cursors.root(DLFSNode.createDirectory(CVMLong.ZERO)),
				null,() -> CVMLong.create(ticks.incrementAndGet()))) {
			drive.createDirectory("a").createFile("note");
			drive.createDirectory("b").createFile("keep");
			var before=drive.snapshot();
			assertSame(drive.value(),before.value());
			assertEquals(4,ticks.get());

			drive.resolve("a/note").setData(A.toBlob());
			assertEquals(5,ticks.get());
			assertNotSame(before.value(),drive.value());
			assertNotSame(before.resolve(A).value(),drive.resolve(A).value());
			assertSame(before.resolve(B).value(),drive.resolve(B).value());
			assertEquals(0,before.resolve("a/note").size());
			assertEquals(A.toBlob(),drive.resolve("a/note").data());
			assertEquals(before.modified(),drive.modified());
			assertEquals(drive.resolve("a/note").updated(),drive.updated());
			assertNull(before.mountedFileSystem());
			assertNull(drive.mountedFileSystem());
		}
	}

	@Test void directoryEditsNeedNoMountAndNioSeesTheSameBinding() throws Exception {
		var root=Cursors.root(DLFSNode.createDirectory(CVMLong.ZERO));
		try (ADLFSDrive<?> drive=new DLFSDirectory(root,null,() -> TIME);
				ADLFSDrive<?> other=new DLFSDirectory(root)) {
			var docs=drive.createDirectory("docs");
			var note=docs.createFile("note");
			note.write(new ByteArrayInputStream(new byte[]{1}));
			note.setMetadata(B);
			var captured=drive.snapshot();
			docs.move("./note","../moved");
			assertFalse(note.exists());
			var moved=drive.resolve("moved");
			assertEquals(B,moved.metadata());
			assertEquals(TIME,moved.updated());
			assertSame(drive.path(),moved.path().getRoot());
			assertTrue(note.path().startsWith("/docs"));
			assertEquals(note.path().subpath(0,0),note.path().relativize(note.path()));
			assertEquals(1,captured.resolve("docs/note").size());
			assertThrows(ProviderMismatchException.class,() -> drive.resolve(other.path()));
			try (var out=moved.newWriter(DLFSCondition.ABSENT)) {
				out.write(2);
				assertThrows(ConditionFailedException.class,out::commit);
			}
			moved.delete();
			assertFalse(moved.exists());
			note.setData(A.toBlob());
			assertNull(captured.mountedFileSystem());
			assertNull(other.mountedFileSystem());
			assertNull(drive.mountedFileSystem());

			var fs=(DLFSLocal)note.path().getFileSystem();
			assertSame(fs,drive.fileSystem());
			var path=fs.getPath("/docs/note");
			assertEquals(path,note.path());
			assertEquals(note.path(),path);
			assertEquals("a",Files.readString(note.path()));
			fs.setClock(() -> CVMLong.create(456));
			drive.resolve(path).setData(B.toBlob());
			assertEquals(456,note.updated().longValue());
			assertEquals("b",Files.readString(path));
			Files.delete(path);
			assertFalse(note.exists());
		}
	}

	@Test void closeBeforeCommitDoesNotMountOrInstall() throws Exception {
		var root=Cursors.root(DLFSNode.createDirectory(TIME));
		ADLFSDrive<?> drive=new DLFSDirectory(root);
		var before=root.get();
		var file=drive.resolve("pending");
		try (var out=file.newWriter(DLFSCondition.ANY)) {
			out.write(1);
			drive.close();
			assertThrows(ClosedFileSystemException.class,out::commit);
		}
		assertThrows(ClosedFileSystemException.class,file::exists);
		assertSame(before,root.get());
		assertNull(drive.mountedFileSystem());
	}

	@Test void captureAndCloseNeedNoMountOrRendering() throws Exception {
		var state=Cursors.root(A);
		var renders=new AtomicInteger();
		try (var source=new DLFSView<>(state,text -> {
			renders.incrementAndGet();
			return DLFSEntry.directory(Map.of(A,DLFSEntry.file(text.toBlob(),TIME)));
		})) {
			var frozen=source.snapshot();
			state.set(B);
			assertSame(A,frozen.value());
			assertTrue(frozen.isReadOnly());
			assertTrue(frozen.isOpen());
			assertEquals(0,renders.get());
			assertNull(source.mountedFileSystem());
			assertEquals(A.toBlob(),frozen.entry().child(A).data());
			assertEquals(A.toBlob(),frozen.resolve(A).data());
			assertEquals(B.toBlob(),source.resolve("a").data());
			assertThrows(ReadOnlyFileSystemException.class,() -> source.resolve(A).delete());
			assertNull(source.mountedFileSystem());
			assertNull(frozen.mountedFileSystem());
			frozen.close();
			assertNull(frozen.mountedFileSystem());
			assertFalse(frozen.isOpen());
			assertThrows(java.nio.file.ClosedFileSystemException.class,frozen::fileSystem);
			assertTrue(source.isOpen());
		}
	}

	@Test void compositionCapturesLiveChildrenOnceWithoutRenderingThem() {
		var state=Cursors.root(A);
		var captures=new AtomicInteger();
		var renders=new AtomicInteger();
		DLFSEntry file=new DLFSEntryComponent<>(state,text -> {
			captures.incrementAndGet();
			return new DLFSSnapshot() {
				@Override public boolean isDirectory() { return false; }
				@Override public ABlob data() { renders.incrementAndGet(); return text.toBlob(); }
			};
		});
		var absent=new DLFSEntryComponent<>(state,text -> null);
		var missing=Strings.create("missing");
		var directory=DLFSEntry.directory(Map.of(A,file,B,file,missing,absent));
		assertEquals(1,captures.get());
		assertSame(directory,directory.snapshot());
		assertSame(directory.child(A),directory.child(B));
		assertNull(directory.child(missing));
		assertEquals(0,renders.get());
		state.set(B);
		assertEquals(A.toBlob(),directory.child(A).data());
		assertEquals(1,captures.get());
		assertEquals(B.toBlob(),file.data());
		assertThrows(ReadOnlyFileSystemException.class,() -> directory.child(A).setData(B.toBlob()));
	}

	@Test void nativeEntriesRetainLegacyNodesTombstonesAndExtensions() {
		var legacy=DLFSNode.createEmptyFile(CVMLong.ONE);
		var file=DLFSEntry.of(legacy);
		assertSame(legacy,file.toNode());
		assertEquals(CVMLong.ONE,file.modified());
		assertEquals(file.updated(),file.modified());
		assertNull(file.metadata());
		assertNull(file.identity());
		assertFalse(file.isDirectory());
		assertEquals(0,file.size());
		assertNull(file.child(A));
		assertFalse(file.names().iterator().hasNext());

		var node=Vectors.<ACell>of(Index.of(A,legacy),null,B,TIME,Index.of(B,TIME),CVMLong.ONE,A);
		var dir=DLFSEntry.of(node);
		assertTrue(dir.isDirectory());
		assertEquals(TIME,dir.updated());
		assertEquals(CVMLong.ONE,dir.modified());
		assertSame(B,dir.metadata());
		assertIterableEquals(List.of(A),dir.names());
		assertNull(dir.child(B));
		assertSame(legacy,dir.child(A).toNode());
		assertSame(node,dir.toNode());
		var mounted=DLFSEntry.directory(Map.of(A,dir)).toNode();
		assertSame(node,DLFSNode.getDirectoryEntries(mounted).get(A));
	}

	@Test void virtualEntriesPreserveSeparateClocksAndMetadata() {
		var file=new DLFSSnapshot() {
			@Override public ABlob data() { return A.toBlob(); }
			@Override public ACell metadata() { return B; }
			@Override public CVMLong updated() { return TIME; }
			@Override public CVMLong modified() { return CVMLong.ONE; }
		};
		var dir=new DLFSSnapshot() {
			@Override public Iterable<AString> names() { return List.of(A); }
			@Override public DLFSSnapshot child(AString name) { return A.equals(name)?file:null; }
			@Override public ACell metadata() { return A; }
		};
		var snapshot=dir.toNode();
		assertTrue(DLFSNode.isValidTree(snapshot));
		assertEquals(A,DLFSNode.getMetadata(snapshot));
		assertEquals(TIME,DLFSNode.getUTime(snapshot));
		assertEquals(CVMLong.ZERO,DLFSNode.getMTime(snapshot));
		var child=DLFSNode.getDirectoryEntries(snapshot).get(A);
		assertEquals(B,DLFSNode.getMetadata(child));
		assertEquals(TIME,DLFSNode.getUTime(child));
		assertEquals(CVMLong.ONE,DLFSNode.getMTime(child));
		assertEquals(A.toBlob(),DLFSNode.getData(child));
	}

	@Test void sizeAndAliasChecksNeedNoFileContents() throws Exception {
		class Alias implements DLFSSnapshot {
			@Override public Object identity() { return A; }
			@Override public long size() { return 42; }
			@Override public boolean isDirectory() { return false; }
			@Override public ABlob data() { throw new AssertionError("Unexpected content read"); }
		}
		var captures=new AtomicInteger();
		var root=DLFSEntry.directory(Map.of(A,new Alias(),B,new Alias()));
		try (var fs=DLFS.mount(() -> { captures.incrementAndGet(); return root; });
				var other=DLFS.mount(() -> root)) {
			var a=fs.getPath("/a");
			assertTrue(Files.isSameFile(a,fs.getPath("/b")));
			assertEquals(1,captures.get());
			assertFalse(Files.isSameFile(a,other.getPath("/b")));
			assertThrows(NoSuchFileException.class,() -> Files.isSameFile(a,fs.getPath("/missing")));
			assertEquals(A,Files.readAttributes(a,BasicFileAttributes.class).fileKey());
			assertEquals(42,Files.size(a));
		}
	}

	@Test void sharedSnapshotDoesNotImplyIdentity() throws Exception {
		var shared=DLFSEntry.of(DLFSNode.createEmptyFile(TIME));
		var root=DLFSEntry.directory(Map.of(A,shared,B,shared));
		try (var fs=DLFS.mount(() -> root);var nativeFs=fs.clone()) {
			assertFalse(Files.isSameFile(fs.getPath("/a"),fs.getPath("/b")));
			assertFalse(Files.isSameFile(nativeFs.getPath("/a"),nativeFs.getPath("/b")));
		}
	}

	@Test void aSharedDirectoryIsNotACycle() {
		var leaf=DLFSEntry.file(A.toBlob(),TIME);
		var branch=DLFSEntry.directory(Map.of(A,leaf));
		var root=DLFSEntry.directory(Map.of(A,branch,B,branch));
		var entries=DLFSNode.getDirectoryEntries(root.toNode());
		assertEquals(2,entries.count());
		assertEquals(entries.get(A),entries.get(B));
	}

	@Test void cyclesCanBeNavigatedButCannotBeExported() throws Exception {
		class Loop implements DLFSSnapshot {
			@Override public Object identity() { return A; }
			@Override public Iterable<AString> names() { return List.of(B); }
			@Override public DLFSSnapshot child(AString name) { return B.equals(name)?new Loop():null; }
		}
		try (var fs=DLFS.mount(Loop::new)) {
			assertTrue(Files.isSameFile(fs.getRoot(),fs.getPath("/b/b")));
			assertThrows(FileSystemLoopException.class,() -> fs.getNode(fs.getRoot()));
			assertThrows(UncheckedIOException.class,fs::clone);
		}
		var self=new DLFSSnapshot() {
			@Override public Iterable<AString> names() { return List.of(A); }
			@Override public DLFSSnapshot child(AString name) { return this; }
		};
		assertSame(self,self.snapshot());
		assertInstanceOf(FileSystemLoopException.class,assertThrows(UncheckedIOException.class,self::toNode).getCause());
	}

	@Test void deepVirtualTreesDoNotUseTheJavaCallStack() {
		DLFSSnapshot tree=DLFSEntry.file(A.toBlob(),TIME);
		for (int i=0;i<5000;i++) tree=DLFSEntry.directory(Map.of(A,tree));
		var node=tree.toNode();
		for (int i=0;i<5000;i++) node=DLFSNode.getDirectoryEntries(node).get(A);
		assertEquals(A.toBlob(),DLFSNode.getData(node));
	}
}
