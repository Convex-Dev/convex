package convex.lattice.fs;

import static org.junit.jupiter.api.Assertions.*;

import java.io.UncheckedIOException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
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

class DLFSEntryTest {
	private static final AString A=Strings.create("a"), B=Strings.create("b");
	private static final CVMLong TIME=CVMLong.create(123);

	@Test void nativeEntriesRetainLegacyNodesTombstonesAndExtensions() {
		var legacy=DLFSNode.createEmptyFile(CVMLong.ONE);
		var file=DLFSEntry.of(legacy);
		assertSame(legacy,file.snapshot());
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
		assertSame(legacy,dir.child(A).snapshot());
		assertSame(node,dir.snapshot());
		var mounted=DLFSEntry.directory(Map.of(A,dir)).snapshot();
		assertSame(node,DLFSNode.getDirectoryEntries(mounted).get(A));
	}

	@Test void virtualEntriesPreserveSeparateClocksAndMetadata() {
		var file=new DLFSEntry() {
			@Override public ABlob data() { return A.toBlob(); }
			@Override public ACell metadata() { return B; }
			@Override public CVMLong updated() { return TIME; }
			@Override public CVMLong modified() { return CVMLong.ONE; }
		};
		var dir=new DLFSEntry() {
			@Override public Iterable<AString> names() { return List.of(A); }
			@Override public DLFSEntry child(AString name) { return A.equals(name)?file:null; }
			@Override public ACell metadata() { return A; }
		};
		var snapshot=dir.snapshot();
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
		class Alias implements DLFSEntry {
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
		var entries=DLFSNode.getDirectoryEntries(root.snapshot());
		assertEquals(2,entries.count());
		assertEquals(entries.get(A),entries.get(B));
	}

	@Test void cyclesCanBeNavigatedButCannotBeExported() throws Exception {
		class Loop implements DLFSEntry {
			@Override public Object identity() { return A; }
			@Override public Iterable<AString> names() { return List.of(B); }
			@Override public DLFSEntry child(AString name) { return B.equals(name)?new Loop():null; }
		}
		try (var fs=DLFS.mount(Loop::new)) {
			assertTrue(Files.isSameFile(fs.getRoot(),fs.getPath("/b/b")));
			assertThrows(FileSystemLoopException.class,() -> fs.getNode(fs.getRoot()));
			assertThrows(UncheckedIOException.class,fs::clone);
		}
		var self=new DLFSEntry() {
			@Override public Iterable<AString> names() { return List.of(A); }
			@Override public DLFSEntry child(AString name) { return this; }
		};
		assertInstanceOf(FileSystemLoopException.class,assertThrows(UncheckedIOException.class,self::snapshot).getCause());
	}

	@Test void deepVirtualTreesDoNotUseTheJavaCallStack() {
		DLFSEntry tree=DLFSEntry.file(A.toBlob(),TIME);
		for (int i=0;i<5000;i++) tree=DLFSEntry.directory(Map.of(A,tree));
		var node=tree.snapshot();
		for (int i=0;i<5000;i++) node=DLFSNode.getDirectoryEntries(node).get(A);
		assertEquals(A.toBlob(),DLFSNode.getData(node));
	}
}
