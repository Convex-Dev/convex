package convex.lattice.fs;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.lattice.MergeConflictException;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.ReadOnlyCursorException;

/** A flat application map with a writable DLFS view. Only the map stores state. */
class DLFSMapViewTest {
	private static final AString A=Strings.create("a"), B=Strings.create("b");
	private static final ABlob ONE=Strings.create("one").toBlob(), TWO=Strings.create("two").toBlob();

	private record Directory(AHashMap<AString,ABlob> files) implements DLFSSnapshot {
		@Override public Iterable<AString> names() { return files.keySet(); }

		@Override public DLFSSnapshot child(AString name) {
			var bytes=files.get(name);
			return bytes==null?null:DLFSEntry.file(bytes,CVMLong.ZERO);
		}

		@Override public AVector<ACell> toNode() {
			throw new AssertionError("A map operation tried to export the directory");
		}
	}

	private static final class MapDrive extends ADLFSDrive<AHashMap<AString,ABlob>>
			implements TransactionalComponent<AHashMap<AString,ABlob>,MapDrive> {
		private Runnable beforeInstall;

		MapDrive(AForkableCursor<AHashMap<AString,ABlob>> files) {
			super(files,Directory::new);
		}

		@Override public MapDrive rebind(AForkableCursor<AHashMap<AString,ABlob>> files) {
			return new MapDrive(files);
		}

		@Override public boolean isReadOnly() { return storage.isReadOnly(); }

		@Override protected AVector<ACell> install(DLPath path,ABlob data,DLFSCondition condition) throws IOException {
			if (beforeInstall!=null) {
				var action=beforeInstall;
				beforeInstall=null;
				action.run();
			}
			if (path.getNameCount()!=1) throw new FileSystemException(path.toString(),null,"Expected one file name");
			var name=path.getCVMFileName();
			// The condition and writer result both use a native node. Adapt just
			// the previous file, on the same attempt that replaces its bytes.
			var replaced=new AtomicReference<AVector<ACell>>();
			try {
				cursor().updateAndGet(files -> {
					var old=projection.apply(files).child(name);
					var node=old==null?null:old.toNode();
					if (!condition.test(node)) {
						throw new UncheckedIOException(new ConditionFailedException(path.toString(),node==null));
					}
					replaced.set(node);
					return files.assoc(name,data);
				});
			} catch (UncheckedIOException e) { throw e.getCause(); }
			return replaced.get();
		}
	}

	private final AForkableCursor<AHashMap<AString,ABlob>> files=Cursors.root(Maps.empty());
	private final MapDrive drive=new MapDrive(files);

	@Test void anEntryTracksTheSameKeyAcrossEditsFromEitherSide() {
		var file=drive.resolve("a");
		assertFalse(file.exists());
		file.setData(ONE);
		assertEquals(Maps.create(A,ONE),files.get());
		assertIterableEquals(List.of(A),drive.names());
		var saved=file.snapshot();
		files.updateAndGet(map -> map.assoc(A,TWO));
		assertEquals(TWO,file.data());
		files.updateAndGet(map -> map.dissoc(A));
		assertFalse(file.exists());
		assertEquals(ONE,saved.data());
		assertNull(drive.mountedFileSystem());
	}

	@Test void aTransactionPublishesBothFilesTogether() {
		var before=files.get();
		drive.execute(draft -> {
			draft.resolve(A).setData(ONE);
			draft.resolve(B).setData(TWO);
			assertEquals(ONE,draft.resolve(A).data());
			assertSame(before,files.get());
		});
		assertEquals(before.assoc(A,ONE).assoc(B,TWO),files.get());
	}

	@Test void anInvalidSecondWriteRollsBackTheFirst() {
		var before=files.get();
		assertThrows(UncheckedIOException.class,() -> drive.execute(draft -> {
			draft.resolve(A).setData(ONE);
			draft.resolve("b/nested").setData(TWO);
		}));
		assertSame(before,files.get());
	}

	@Test void watchesCompareProjectedChildrenWithoutExportingTheDirectory() throws IOException {
		drive.resolve(A).setData(ONE);
		var fs=drive.fileSystem();
		try (var service=fs.newWatchService()) {
			var key=fs.getRoot().register(service,java.nio.file.StandardWatchEventKinds.ENTRY_CREATE,
					java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY);
			files.updateAndGet(map->map.assoc(B,TWO));
			assertSame(key,service.poll());
			var events=key.pollEvents();
			assertEquals(1,events.size());
			assertEquals(fs.getPath("b"),events.getFirst().context());
		}
	}

	@Test void aSnapshotKeepsItsMapAndSupportsAPrivateWorkingCopy() {
		drive.resolve(A).setData(ONE);
		var frozen=drive.snapshot();
		var copy=frozen.fork();
		drive.resolve(A).setData(TWO);
		assertEquals(ONE,frozen.resolve(A).data());
		assertThrows(ReadOnlyCursorException.class,() -> frozen.resolve(A).setData(TWO));
		copy.resolve(B).setData(TWO);
		assertThrows(ReadOnlyCursorException.class,copy::sync);
		assertEquals(TWO,copy.resolve(B).data());
		assertFalse(frozen.resolve(B).exists());
		assertEquals(Maps.create(A,TWO),files.get());
	}

	@Test void aLiveForkPublishesOnSyncAndRejectsConflictingChanges() {
		var work=drive.fork();
		work.resolve(A).setData(ONE);
		assertFalse(drive.resolve(A).exists());
		work.sync();
		assertEquals(ONE,drive.resolve(A).data());
		work.resolve(A).setData(TWO);
		files.updateAndGet(map -> map.dissoc(A));
		assertThrows(MergeConflictException.class,work::sync);
		assertFalse(drive.resolve(A).exists());
		assertEquals(TWO,work.resolve(A).data());
	}

	@Test void aWriterChecksTheMapAtCommitAndReturnsOnlyTheReplacedFile() throws IOException {
		var file=drive.resolve(A);
		try (var writer=file.newWriter(DLFSCondition.ABSENT)) {
			writer.write(TWO.getBytes());
			assertFalse(file.exists());
			files.updateAndGet(map -> map.assoc(A,ONE));
			assertThrows(ConditionFailedException.class,writer::commit);
		}
		assertEquals(ONE,file.data());
		try (var writer=file.newWriter(DLFSCondition.REGULAR_FILE)) {
			writer.write(TWO.getBytes());
			assertEquals(ONE,DLFSNode.getData(writer.commit()));
		}
		assertEquals(TWO,files.get().get(A));
	}

	@Test void nioEditsTheMapAndAReadChannelPinsOneVersion() throws IOException {
		try (var fs=drive.fileSystem()) {
			assertFalse(fs.isReadOnly());
			var path=fs.getPath("/a");
			Files.writeString(path,"one");
			assertTrue(Files.isWritable(path));
			assertEquals(ONE,files.get().get(A));
			try (var in=Files.newByteChannel(path)) {
				drive.resolve(A).setData(TWO);
				var bytes=ByteBuffer.allocate(3);
				assertEquals(3,in.read(bytes));
				assertArrayEquals(ONE.getBytes(),bytes.array());
			}
			assertEquals("two",Files.readString(path));
			// The flat map supplies no delete operation.
			assertThrows(ReadOnlyFileSystemException.class,() -> Files.delete(path));
		}
	}

	@Test void writableDriveDoesNotGrantWritesToSupplierOrSnapshotMounts() throws IOException {
		drive.resolve(A).setData(ONE);
		try (var supplier=DLFS.mount(() -> drive); var snapshot=drive.snapshot().fileSystem()) {
			for (var fs:List.of(supplier,snapshot)) {
				assertTrue(fs.isReadOnly());
				var path=fs.getPath("/a");
				assertFalse(Files.isWritable(path));
				assertThrows(ReadOnlyFileSystemException.class,() -> Files.writeString(path,"two"));
				assertThrows(ReadOnlyFileSystemException.class,() -> Files.delete(path));
			}
			Files.writeString(drive.fileSystem().getPath("/a"),"two");
			assertEquals("two",Files.readString(supplier.getPath("/a")));
			assertEquals("one",Files.readString(snapshot.getPath("/a")));
		}
	}

	@Test void nioCreatesExclusivelyAndReplacesExistingContent() throws IOException {
		var path=drive.fileSystem().getPath("/a");
		assertThrows(NoSuchFileException.class,() -> Files.newByteChannel(path,StandardOpenOption.WRITE));
		Files.writeString(path,"longer",StandardOpenOption.CREATE_NEW);
		assertThrows(FileAlreadyExistsException.class,() -> Files.createFile(path));
		assertEquals("longer",Files.readString(path));
		Files.writeString(path,"one");
		assertEquals(ONE,files.get().get(A));
	}

	@Test void aConcurrentCreateIsOpenedOnlyWhenCreationIsNotExclusive() throws IOException {
		var path=drive.fileSystem().getPath("/a");
		drive.beforeInstall=() -> files.updateAndGet(map -> map.assoc(A,ONE));
		assertThrows(FileAlreadyExistsException.class,() -> Files.createFile(path));
		assertEquals(ONE,files.get().get(A));
		files.updateAndGet(map -> map.dissoc(A));
		drive.beforeInstall=() -> files.updateAndGet(map -> map.assoc(A,TWO));
		Files.writeString(path,"!",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
		assertEquals("two!",Files.readString(path));
	}

	@Test void invalidOpenOptionsFailBeforeCreatingAFile() {
		var path=drive.fileSystem().getPath("/a");
		assertThrows(IllegalArgumentException.class,() -> Files.newByteChannel(path,
			StandardOpenOption.APPEND,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING));
		assertThrows(UnsupportedOperationException.class,() -> Files.newByteChannel(path,
			StandardOpenOption.WRITE,StandardOpenOption.CREATE,StandardOpenOption.DELETE_ON_CLOSE));
		assertFalse(drive.resolve(A).exists());
	}

	@Test void aChannelEditsTheLatestBytesAndDoesNotResurrectADeletedFile() throws IOException {
		var path=drive.fileSystem().getPath("/a");
		Files.writeString(path,"one");
		try (var channel=Files.newByteChannel(path,StandardOpenOption.WRITE)) {
			drive.resolve(A).setData(TWO);
			channel.position(1).write(ByteBuffer.wrap(new byte[]{'!'}));
			assertEquals("t!o",Files.readString(path));
			channel.truncate(1).position(2).write(ByteBuffer.wrap(new byte[]{'x'}));
			assertArrayEquals(new byte[]{'t',0,'x'},Files.readAllBytes(path));
			files.updateAndGet(map -> map.dissoc(A));
			assertThrows(NoSuchFileException.class,() -> channel.write(ByteBuffer.wrap(new byte[]{1})));
			assertFalse(Files.exists(path));
		}
	}

	@Test void anAppendRetriesAtTheNewEndIfAnotherWriterWinsTheInstall() throws IOException {
		var path=drive.fileSystem().getPath("/a");
		Files.writeString(path,"one");
		try (var channel=Files.newByteChannel(path,StandardOpenOption.APPEND)) {
			drive.beforeInstall=() -> files.updateAndGet(map -> map.assoc(A,TWO.append(ONE)));
			assertEquals(1,channel.write(ByteBuffer.wrap(new byte[]{'!'})));
			assertEquals(7,channel.position());
			assertEquals("twoone!",Files.readString(path));
		}
	}

	@Test void failedTransactionDiscardsNioWrites() {
		var before=files.get();
		var error=assertThrows(UncheckedIOException.class,() -> drive.execute(draft -> {
			try {
				var path=draft.fileSystem().getPath("/a");
				Files.writeString(path,"one");
				assertEquals(ONE,draft.resolve(A).data());
				assertSame(before,files.get());
				Files.createFile(path);
			} catch (IOException e) { throw new UncheckedIOException(e); }
		}));
		assertInstanceOf(FileAlreadyExistsException.class,error.getCause());
		assertSame(before,files.get());
	}

	@Test void aNioForkPublishesThroughItsComponent() throws IOException {
		try (var fs=drive.fileSystem().fork()) {
			var path=fs.getPath("/a");
			Files.writeString(path,"one");
			assertFalse(drive.resolve(A).exists());
			assertEquals("one",Files.readString(path));
			fs.sync();
			assertEquals(ONE,files.get().get(A));
		}
	}

	@Test void copiesUseTheTargetsConditionalInstall() throws IOException {
		try (var fs=drive.fileSystem(); var local=DLFS.createLocal()) {
			var a=fs.getPath("/a");
			var b=fs.getPath("/b");
			var source=local.getPath("/source");
			Files.writeString(source,"one");
			Files.copy(source,a);
			Files.copy(a,b);
			Files.writeString(a,"two");
			assertThrows(FileAlreadyExistsException.class,() -> Files.copy(a,b));
			assertEquals(ONE,files.get().get(B));
			Files.copy(a,b,StandardCopyOption.REPLACE_EXISTING);
			assertEquals(TWO,files.get().get(B));
		}
	}
}
