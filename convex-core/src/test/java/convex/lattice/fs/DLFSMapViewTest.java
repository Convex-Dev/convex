package convex.lattice.fs;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.ReadOnlyFileSystemException;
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
		MapDrive(AForkableCursor<AHashMap<AString,ABlob>> files) {
			super(files,Directory::new);
		}

		@Override public MapDrive rebind(AForkableCursor<AHashMap<AString,ABlob>> files) {
			return new MapDrive(files);
		}

		@Override public boolean isReadOnly() { return storage.isReadOnly(); }

		@Override protected AVector<ACell> install(DLPath path,ABlob data,DLFSCondition condition) throws IOException {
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

	@Test void theDefaultNioAdapterReadsLiveChangesButRemainsReadOnly() throws IOException {
		try (var fs=drive.fileSystem()) {
			assertTrue(fs.isReadOnly());
			var path=fs.getPath("/a");
			drive.resolve(A).setData(ONE);
			assertThrows(ReadOnlyFileSystemException.class,() -> Files.delete(path));
			assertEquals("one",Files.readString(path));
			files.updateAndGet(map -> map.assoc(A,TWO));
			assertEquals("two",Files.readString(path));
		}
	}
}
