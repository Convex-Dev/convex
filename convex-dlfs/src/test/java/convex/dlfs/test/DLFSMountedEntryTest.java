package convex.dlfs.test;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.ProviderMismatchException;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardCopyOption;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.RefSoft;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.data.util.BlobOutputStream;
import convex.core.store.Persister;
import convex.dlfs.DLFSDrive;
import convex.dlfs.DLFSRegion;
import convex.etch.EtchStore;
import convex.lattice.NoSuchPathException;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.MissingValueException;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.fs.ConditionFailedException;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSCondition;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLFSEntryComponent;
import convex.lattice.fs.DLFSSnapshot;
import convex.lattice.fs.DLFSView;

class DLFSMountedEntryTest {
	@Test void movingFromAHistoricalDriveCannotReplaceALiveFile() throws Exception {
		try (var drive=DLFSDrive.create()) {
			var path=drive.resolve("note").path();
			Files.writeString(path,"old");
			try (var historical=drive.snapshot()) {
				Files.writeString(path,"new");
				var source=historical.resolve("note").path();
				assertThrows(ReadOnlyFileSystemException.class,() -> Files.move(source,path,StandardCopyOption.REPLACE_EXISTING));
				assertEquals("new",Files.readString(path));
				assertEquals("old",Files.readString(source));
			}
		}
	}

	@Test void detachedSnapshotSharesNativeStateAndSurvivesClosingItsParent() throws Exception {
		var name=Strings.create("note");
		DLFSEntry snapshot;
		try (var drive=DLFSDrive.create()) {
			DLFSEntry directory=drive.createDirectory("docs");
			assertFalse(directory.isReadOnly());
			directory.createFile("note").setData(Blob.fromHex("01"));
			snapshot=directory.snapshot();
			assertSame(directory.toNode(),snapshot.toNode());
			assertSame(snapshot,snapshot.snapshot());
			assertTrue(snapshot.isReadOnly());
			directory.child(name).setData(Blob.fromHex("02"));
			assertEquals(Blob.fromHex("02"),directory.child(name).data());
			directory.child(name).delete();
			directory.delete();
			assertFalse(directory.snapshot().exists());
			assertNull(directory.entry());
		}
		assertEquals(Blob.fromHex("01"),snapshot.child(name).data());
		DLFSEntryComponent<?> component=assertInstanceOf(DLFSEntryComponent.class,snapshot);
		assertSame(component.child(name).value(),component.resolve(name).value());
		assertFalse(component.resolve(Strings.create("missing")).exists());
		assertThrows(NoSuchPathException.class,() -> component.resolve(Strings.create("..")));
		try (var mounted=DLFS.mount(() -> snapshot)) {
			assertArrayEquals(new byte[]{1},Files.readAllBytes(mounted.getPath("/note")));
		}
		assertThrows(ReadOnlyFileSystemException.class,snapshot::delete);
		assertThrows(ReadOnlyFileSystemException.class,() -> snapshot.createFile("other"));
		assertThrows(ReadOnlyFileSystemException.class,() -> snapshot.child(name).setMetadata(CVMLong.ONE));
	}

	@Test void bindingFollowsTheNameAcrossNioEditsAndReplacement() throws Exception {
		var drive=DLFSDrive.create();
		var file=drive.resolve("docs/notes");
		var absent=file.snapshot();
		assertFalse(absent.exists());
		assertThrows(MissingValueException.class,absent::value);
		var work=absent.fork();
		work.setData(Blob.EMPTY);
		assertTrue(work.exists());
		assertFalse(absent.exists());
		assertThrows(ReadOnlyCursorException.class,work::sync);
		assertFalse(file.exists());
		assertThrows(MissingValueException.class,file::value);
		var docs=drive.createDirectory("docs");
		docs.createFile("notes");
		assertFalse(absent.exists());
		var first=file.snapshot();
		assertSame(first.toNode(),file.value());
		Files.writeString(file.path(),"changed");
		assertEquals(0,first.size());
		assertEquals(7,file.snapshot().size());
		docs.createDirectory("archive");
		docs.move("notes","archive/notes");
		assertFalse(file.exists());
		var moved=docs.resolve("archive/notes");
		assertEquals("changed",Files.readString(moved.path()));
		file.setData(Blob.fromHex("01"));
		assertArrayEquals(new byte[]{1},Files.readAllBytes(file.path()));
		moved.delete();
		assertFalse(moved.exists());
		assertSame(drive,docs.resolve(".."));
		assertThrows(ProviderMismatchException.class,() -> drive.resolve(drive.copy().path()));
	}

	@Test void fileForkEditsTheNodeAndCommitsOnlyCompletedWrites() throws Exception {
		var drive=DLFSDrive.create(() -> CVMLong.ONE);
		var missing=drive.resolve("missing").snapshot().fork();
		try (var writer=missing.newWriter(DLFSCondition.REGULAR_FILE)) {
			assertTrue(assertThrows(ConditionFailedException.class,writer::commit).wasAbsent());
		}
		assertFalse(missing.exists());
		var file=drive.createFile("note");
		file.setData(Blob.fromHex("ab"));
		file.setMetadata(CVMLong.TWO);
		var frozen=file.snapshot();
		drive.close();
		var work=frozen.fork();
		assertFalse(work.isReadOnly());
		assertSame(frozen.value(),work.value());
		work.setData(Blob.fromHex("cd"));
		assertEquals(CVMLong.TWO,work.metadata());
		var modified=work.modified();
		work.setMetadata(CVMLong.ONE);
		assertEquals(modified,work.modified());
		var edited=work.value();
		assertThrows(ReadOnlyCursorException.class,work::sync);
		assertSame(edited,work.value());
		try (var writer=work.newWriter(DLFSCondition.ABSENT)) {
			writer.write(0);
			assertFalse(assertThrows(ConditionFailedException.class,writer::commit).wasAbsent());
		}
		assertSame(edited,work.value());
		try (var writer=work.newWriter(DLFSCondition.ANY)) {
			writer.write(1);
			assertSame(edited,work.value());
			assertSame(edited,writer.commit());
		}
		var saved=work.snapshot();
		assertThrows(ReadOnlyFileSystemException.class,() -> saved.newWriter(DLFSCondition.ANY));
		var nested=work.fork();
		nested.write(new ByteArrayInputStream(new byte[]{2}));
		nested.sync();
		assertEquals(Blob.fromHex("02"),work.data());
		assertEquals(Blob.fromHex("01"),saved.data());
		assertEquals(Blob.fromHex("ab"),frozen.data());
		assertEquals(CVMLong.TWO,frozen.metadata());
	}

	@Test void directoryForkResolvesLiveDescendantsWithinTheCapturedRoot() throws Exception {
		var drive=DLFSDrive.create();
		var dir=drive.createDirectory("dir");
		dir.createFile("note").setData(Blob.fromHex("ab"));
		var frozen=dir.snapshot();
		var work=frozen.fork();
		assertFalse(work.isReadOnly());
		assertSame(frozen.value(),work.value());
		var note=Strings.create("note");
		var file=work.resolve(note);
		assertEquals(Blob.fromHex("ab"),file.data());
		file.setData(Blob.fromHex("cd"));
		assertEquals(Blob.fromHex("cd"),work.child(note).data());
		work.setMetadata(CVMLong.TWO);
		work.createDirectory("sub");
		work.move("note","sub/moved");
		assertFalse(file.exists());
		var sub=Strings.create("sub");
		var moved=Strings.create("moved");
		var saved=work.snapshot();
		assertTrue(saved.isReadOnly());
		assertTrue(saved.resolve(sub,moved).isReadOnly());
		var nested=work.fork();
		nested.resolve(sub,moved).delete();
		nested.sync();
		assertFalse(work.resolve(sub,moved).exists());
		assertThrows(ReadOnlyCursorException.class,work::sync);
		assertEquals(CVMLong.TWO,work.metadata());
		assertEquals(Blob.fromHex("cd"),saved.resolve(sub,moved).data());
		assertEquals(Blob.fromHex("ab"),frozen.resolve(note).data());
		assertSame(frozen.value(),dir.value());
	}

	@Test void componentRoutesAreLiteralAndKeepRequestPositions() {
		var drive=DLFSDrive.create();
		var docs=drive.createDirectory("docs");
		AString[] request={Strings.create("prefix"),Strings.create("file"),Strings.create("..")};
		var file=docs.resolve(request,1,2);
		assertSame(docs,docs.resolve(request,1,1));
		request[1]=Strings.create("other");
		file.setData(Blob.EMPTY);
		assertTrue(docs.resolve(Strings.create("file")).exists());
		assertFalse(docs.resolve(request,1,2).exists());
		assertEquals(2,assertThrows(NoSuchPathException.class,() -> docs.resolve(request,1,3)).getPath().position());
		assertThrows(NoSuchPathException.class,() -> docs.resolve(Strings.create("a/b")));
	}

	@Test void editsUseTheDraftAndOnlyTheDrivePublishes() throws Exception {
		var ticks=new AtomicInteger();
		var drive=DLFSDrive.create(() -> CVMLong.create(ticks.incrementAndGet()));
		var file=drive.resolve("file");
		var fork=drive.fork();
		fork.execute(draft -> {
			var edit=draft.resolve("file");
			edit.setData(Blob.fromHex("aa"));
			var modified=edit.snapshot().modified();
			edit.setMetadata(CVMLong.ONE);
			assertEquals(modified,edit.snapshot().modified());
			assertFalse(fork.resolve("file").exists());
		});
		var draftFile=fork.resolve("file");
		assertEquals(CVMLong.ONE,draftFile.snapshot().metadata());
		assertEquals(draftFile.value(),draftFile.sync());
		assertFalse(file.exists());
		fork.sync();
		assertEquals(Blob.fromHex("aa"),file.snapshot().data());
		var before=drive.value();
		assertThrows(UncheckedIOException.class,() -> drive.execute(draft -> {
			draft.resolve("file").delete();
			draft.resolve("missing").setMetadata(CVMLong.ONE);
		}));
		assertSame(before,drive.value());
	}

	@Test void virtualLookupsStayLazyAndReadOnly() throws Exception {
		var captures=new AtomicInteger();
		var view=new DLFSView<>(Cursors.root(CVMLong.ONE),state -> {
			captures.incrementAndGet();
			return new DLFSSnapshot() {
				@Override public DLFSSnapshot child(AString name) {
					return new DLFSSnapshot() {
						@Override public Iterable<AString> names() { throw new AssertionError("materialised"); }
					};
				}
			};
		});
		var dir=view.resolve("dir");
		assertEquals(0,captures.get());
		var frozen=dir.snapshot();
		assertTrue(frozen.isDirectory());
		assertSame(frozen,frozen.snapshot());
		assertThrows(UnsupportedOperationException.class,frozen::fork);
		assertEquals(1,captures.get());
		assertTrue(dir.exists());
		assertThrows(ReadOnlyFileSystemException.class,() -> dir.setData(Blob.EMPTY));
		assertThrows(ReadOnlyFileSystemException.class,() -> dir.setMetadata(null));
		assertThrows(ReadOnlyFileSystemException.class,() -> dir.newWriter(DLFSCondition.ANY));
		try (var store=EtchStore.createTemp("dlfs-view")) {
			assertThrows(ReadOnlyCursorException.class,() -> dir.persist(store));
		}
	}

	@Test void persistReplacesJustTheSelectedNodeWithoutRetimingOrPublishing() throws Exception {
		var ticks=new AtomicInteger();
		var parent=DLFSDrive.create(() -> CVMLong.create(ticks.incrementAndGet()));
		var drive=parent.fork();
		var dir=drive.createDirectory("dir");
		var file=dir.resolve("big");
		var sibling=dir.resolve("sibling");
		file.setData(Blobs.createRandom(new Random(1),65536));
		sibling.setData(Blobs.createRandom(new Random(2),65536));
		var untouched=sibling.value();
		drive.setName("renamed");
		var before=drive.value();
		var time=ticks.get();
		try (var store=EtchStore.createTemp("dlfs-entry")) {
			var saved=file.persist(store);
			assertEquals(before,drive.value());
			assertEquals(time,ticks.get());
			assertSame(untouched,sibling.value());
			assertSame(saved,file.value());
			assertSoft(file.snapshot().data(),store);
			assertFalse(parent.resolve("dir").exists());
			assertNull(dir.resolve("missing").persist(store));
		}
	}

	private static void assertSoft(ABlob data,EtchStore store) {
		var ref=assertInstanceOf(RefSoft.class,data.getRef(0));
		assertSame(store,ref.getStore());
	}

	@Test void writerCheckpointsBeforeCommitAndKeepsStoreBackedBranches() throws Exception {
		try (var store=EtchStore.createTemp("dlfs-entry-stream")) {
			var checkpoints=new AtomicInteger();
			Persister persister=new Persister() {
				@Override public <T extends ACell> T persist(T value) throws IOException {
					var result=store.persist(value);
					assertSoft((ABlob)result,store);
					checkpoints.incrementAndGet();
					return result;
				}
			};
			var owner=AKeyPair.createSeeded(194);
			var signatures=new AtomicInteger();
			var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),persister,null,() -> CVMLong.ONE);
			var draft=region.draftDrives(owner.getAccountKey(),value -> {
				signatures.incrementAndGet();
				return owner.signData(value);
			});
			var file=draft.component().createDrive("home").resolve("stream");
			byte[] block=new byte[8192];
			new Random(1).nextBytes(block);
			long interval=BlobOutputStream.DEFAULT_PERSIST_INTERVAL;
			try (var out=file.newWriter(DLFSCondition.ABSENT)) {
				for (int i=1;i<=2;i++) {
					for (long j=0;j<interval;j+=block.length) out.write(block);
					assertEquals(i,checkpoints.get());
					assertFalse(file.exists());
				}
				out.write(42);
				out.commit();
			}
			var data=file.snapshot().data();
			assertSoft(data,store);
			assertEquals(2*interval+1,data.count());
			assertEquals(block[17],data.byteAt(interval+17));
			assertEquals(42,data.byteAt(2*interval));
			var captured=file.snapshot();
			assertSame(data,captured.data());
			file.persist(store);
			assertNull(region.get(owner.getAccountKey()));
			assertEquals(0,signatures.get());
			draft.sync();
			assertEquals(1,signatures.get());
			var published=region.drives(owner.getAccountKey()).drive("home").resolve("stream");
			assertEquals(data,published.snapshot().data());
			published.persist(store);
			assertSoft(published.snapshot().data(),store);
			assertEquals(1,signatures.get(),"switching stored cells must preserve the signature");
		}
	}

	@Test void failedCheckpointLeavesTheOldFileInPlace() throws Exception {
		var source=DLFSDrive.create();
		source.resolve("file").setData(Blob.fromHex("ff"));
		Persister failure=new Persister() {
			@Override public <T extends ACell> T persist(T value) throws IOException { throw new IOException("full"); }
		};
		var drive=DLFSDrive.connect(Cursors.root(source.value()),failure,() -> CVMLong.ONE);
		var file=drive.resolve("file");
		var input=new ByteArrayInputStream(new byte[(int)BlobOutputStream.DEFAULT_PERSIST_INTERVAL+1]);
		assertThrows(IOException.class,() -> file.write(input));
		assertEquals(Blob.fromHex("ff"),file.snapshot().data());
	}
}
