package convex.dlfs.test;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.NotDirectoryException;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.data.ABlob;
import convex.core.data.AString;
import convex.core.data.Strings;
import convex.dlfs.DLFSDrive;
import convex.lattice.cursor.Cursors;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLFSSnapshot;
import convex.lattice.fs.DLFSEntryComponent;
import convex.lattice.fs.DLFSNode;

class DLFSViewTest {
	@Test void mountedSubdirectoryHasItsOwnRootAndLifetime() throws Exception {
		try (var drive=DLFSDrive.create()) {
			var source=drive.fileSystem();
			var dir=Files.createDirectory(source.getPath("/docs"));
			Files.writeString(source.getPath("/private"),"secret");
			Files.writeString(dir.resolve("readme"),"first");
			assertThrows(NotDirectoryException.class,() -> drive.subtree("/private"));
			try (var view=drive.subtree("/docs")) {
				var fs=view.fileSystem();
				assertSame(source.getNode(source.getPath("/docs")),view.value());
				assertSame(view.value(),view.entry().toNode());
				assertTrue(fs.isReadOnly());
				assertFalse(Files.exists(fs.getPath("/../private")));
				assertFalse(Files.exists(fs.getPath("../../private")));
				var path=fs.getPath("/readme");
				assertEquals("first",Files.readString(path));
				assertFalse(Files.isWritable(path));
				assertThrows(ReadOnlyFileSystemException.class,() -> Files.writeString(path,"no"));
				assertThrows(ReadOnlyFileSystemException.class,() -> Files.delete(path));
				assertThrows(ReadOnlyFileSystemException.class,() -> Files.createDirectory(fs.getPath("/new")));
				Files.writeString(dir.resolve("readme"),"second");
				assertEquals("second",Files.readString(path));
				try (var copy=fs.clone()) {
					Files.writeString(copy.getPath("/readme"),"mine");
					assertEquals("second",Files.readString(path));
				}
				Files.delete(dir.resolve("readme"));
				Files.delete(dir);
				assertFalse(Files.exists(fs.getRoot()));
				Files.createDirectory(dir);
				assertTrue(Files.exists(fs.getRoot()));
			}
			assertTrue(source.isOpen());
		}
	}

	@Test void listingAndStatDoNotMaterialiseAnUnrelatedFile() throws Exception {
		var reads=new AtomicInteger();
		var state=Cursors.root(Strings.create("generated"));
		var file=new DLFSEntryComponent<>(state,text -> new DLFSSnapshot() {
			@Override public boolean isDirectory() { return false; }
			@Override public ABlob data() { reads.incrementAndGet(); return text.toBlob(); }
		});
		var drive=DLFSDrive.create();
		Files.writeString(drive.fileSystem().getPath("/data"),"stored");
		AString generated=Strings.create("message");
		try (var fs=DLFS.mount(() -> DLFSEntry.directory(Map.of(Strings.create("mounted"),drive.entry(),generated,file.entry())))) {
			try (var listing=Files.list(fs.getRoot())) { assertEquals(2,listing.count()); }
			assertTrue(Files.isDirectory(fs.getPath("/mounted")));
			assertEquals("stored",Files.readString(fs.getPath("/mounted/data")));
			assertEquals(0,reads.get());
			var channel=Files.newByteChannel(fs.getPath("/message"));
			assertEquals(9,channel.size());
			assertEquals(1,reads.get());
			var snapshot=fs.entry(fs.getRoot()).toNode();
			assertEquals(2,reads.get());
			assertSame(drive.root(),DLFSNode.getDirectoryEntries(snapshot).get(Strings.create("mounted")));
			state.set(Strings.create("changed"));
			assertEquals("changed",Files.readString(fs.getPath("/message")));
			fs.close();
			assertFalse(channel.isOpen());
			assertTrue(drive.isOpen());
		}
	}

	@Test void malformedListingFailsBeforeResolvingTheName() throws Exception {
		var directory=new DLFSSnapshot() {
			@Override public Iterable<AString> names() { return List.of(Strings.create("../private")); }
		};
		try (var fs=DLFS.mount(() -> directory);var stream=Files.newDirectoryStream(fs.getRoot())) {
			assertThrows(DirectoryIteratorException.class,stream.iterator()::hasNext);
		}
	}

	@Test void virtualDirectoriesRejectNonSegments() {
		for (String name:new String[]{"",".","..","a/b"}) {
			assertThrows(IllegalArgumentException.class,() -> DLFSEntry.directory(Map.of(Strings.create(name),DLFSEntry.directory(Map.of()))));
		}
	}
}
