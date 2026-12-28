package convex.dlfs.test;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Address;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.dlfs.DLFSDrive;
import convex.dlfs.DLFSDriveRecord;
import convex.dlfs.DLFSRegion;
import convex.etch.EtchStore;
import convex.lattice.MergeConflictException;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.fs.DLFSNode;

class DLFSDriveTest {
	private static final AKeyPair ALICE=AKeyPair.createSeeded(182);
	private static final AKeyPair BOB=AKeyPair.createSeeded(183);
	private static final AString OWNER=DID.forKey(ALICE.getAccountKey());

	@Test void anonymousDriveCanAcquireAnIdentityWhileAChannelIsOpen() throws Exception {
		var now=new AtomicReference<>(CVMLong.ONE);
		var drive=DLFSDrive.create(now::get);
		assertNull(drive.owner());
		assertNull(drive.name());
		assertEquals(2,drive.value().count());
		var fs=drive.fileSystem();
		var path=fs.getPath("/note");
		try (var out=Files.newByteChannel(path,StandardOpenOption.CREATE,StandardOpenOption.WRITE)) {
			out.write(ByteBuffer.wrap(new byte[]{1}));
			var anonymous=drive.value();
			var root=drive.root();
			now.set(CVMLong.TWO);
			drive.setName("notes");
			assertNull(drive.owner());
			drive.setOwner(OWNER);
			assertSame(root,drive.root());
			assertSame(fs,drive.fileSystem());
			assertEquals(CVMLong.ONE,DLFSNode.getUTime(root));
			assertEquals(CVMLong.TWO,drive.timestamp());
			assertEquals(OWNER,drive.owner());
			assertEquals("notes",drive.name());
			assertFalse(anonymous.containsKey(DLFSDriveRecord.NAME));
			assertSame(root,DLFSDriveRecord.root(anonymous));
			now.set(CVMLong.create(3));
			out.write(ByteBuffer.wrap(new byte[]{2}));
		}
		assertArrayEquals(new byte[]{1,2},Files.readAllBytes(path));
		assertEquals(now.get(),drive.timestamp());
		assertEquals(OWNER,drive.owner());
		drive.setName(null);
		assertEquals(OWNER,drive.owner());
		assertFalse(drive.value().containsKey(DLFSDriveRecord.NAME));
		drive.setOwner(null);
		assertEquals(2,drive.value().count());
	}

	@Test void noOpAndInvalidIdentityChangesLeaveClockAndRecordAlone() throws Exception {
		var ticks=new AtomicInteger();
		var drive=DLFSDrive.create(() -> CVMLong.create(ticks.incrementAndGet()));
		drive.setIdentity(OWNER,"work");
		var record=drive.value();
		drive.setIdentity(OWNER,"work");
		drive.setName("work");
		drive.setOwner(OWNER);
		assertThrows(IllegalArgumentException.class,() -> drive.setName("a/b"));
		assertThrows(IllegalArgumentException.class,() -> drive.setOwner(Strings.create("did:convex:123/work")));
		assertThrows(IllegalArgumentException.class,() -> drive.setOwner(Strings.create("did:convex:%31")));
		assertSame(record,drive.value());
		assertEquals(2,ticks.get());
		Files.createDirectory(drive.fileSystem().getPath("/dir"));
		assertEquals(3,ticks.get(),"the drive shares the filesystem operation timestamp");
		assertEquals(DLFSNode.getUTime(drive.root()),drive.timestamp());
	}

	@Test void aContributorsSignatureDoesNotChangeTheOwnerOrTheOriginal() throws Exception {
		var drive=DLFSDrive.create();
		drive.setIdentity(OWNER,"project");
		var original=ALICE.signData(drive.value());
		var bob=DLFSDrive.fromRecord(original.getValue());
		assertSame(drive.root(),bob.root());
		Files.writeString(bob.fileSystem().getPath("/proposal"),"edit");
		var contribution=BOB.signData(bob.sync());
		assertEquals(OWNER,bob.owner());
		assertEquals(BOB.getAccountKey(),contribution.getAccountKey());
		assertNotEquals(DID.keyFromDID(bob.owner()),contribution.getAccountKey());
		assertTrue(contribution.checkSignature());
		assertTrue(original.checkSignature());
		assertSame(original.getValue(),drive.value());
		assertFalse(Files.exists(drive.fileSystem().getPath("/proposal")));
	}

	@Test void retainedVersionsSurviveCollectionAndReopenAndCanBranch() throws Exception {
		File base;
		String first="a".repeat(16384);
		String second="b".repeat(16384);
		// A timestamp alone cannot distinguish these versions.
		try (var store=EtchStore.createTemp("dlfs-history"); var drive=DLFSDrive.create(() -> CVMLong.ONE)) {
			base=store.getFile();
			var file=drive.resolve("note");
			Files.writeString(file.path(),first);
			var a=drive.snapshot();
			drive.setIdentity(OWNER,"project");
			Files.writeString(file.path(),second);
			var b=drive.snapshot();
			file.delete();
			var deleted=drive.snapshot();
			Files.writeString(file.path(),"new");
			assertEquals(a.timestamp(),b.timestamp());
			assertNotEquals(a.value().getHash(),b.value().getHash());
			// The history owns real references to the records, including deleted files.
			store.setRootData(Vectors.of(a.value(),b.value(),deleted.value(),drive.value()));
			store.startGC();
			store.transferGC();
			try (var collected=store.completeGC()) {
				collected.flush();
			}
		}
		// Resolve the old bytes through a new store, without any original handles.
		try (var store=EtchStore.create(base)) {
			AVector<AHashMap<Keyword,ACell>> history=store.getRootData();
			try (var a=DLFSDrive.wrap(Cursors.immutable(history.get(0)));
					var b=a.rebind(Cursors.immutable(history.get(1)));
					var deleted=a.rebind(Cursors.immutable(history.get(2)));
					var latest=a.rebind(Cursors.immutable(history.get(3)));
					var branch=a.copy()) {
				assertNull(a.owner());
				assertEquals(OWNER,b.owner());
				assertEquals("project",b.name());
				assertEquals(second,Files.readString(b.resolve("note").path()));
				assertFalse(deleted.resolve("note").exists());
				Files.writeString(branch.resolve("note").path(),"branch");
				branch.sync();
				assertEquals("branch",Files.readString(branch.resolve("note").path()));
				assertEquals(first,Files.readString(a.resolve("note").path()));
				assertEquals("new",Files.readString(latest.resolve("note").path()));
			}
		}
	}

	@Test void componentSnapshotCapturesTheRecordAndRebuildsItsMount() throws Exception {
		var drive=DLFSDrive.create();
		drive.setIdentity(OWNER,"original");
		Files.writeString(drive.resolve("note").path(),"first");
		try (var frozen=drive.snapshot()) {
			assertSame(drive.value(),frozen.value());
			assertSame(drive.root(),frozen.snapshot().toNode());
			assertTrue(frozen.isReadOnly());
			drive.setName("later");
			Files.writeString(drive.resolve("note").path(),"second");
			drive.close();
			assertEquals("original",frozen.name());
			assertEquals(OWNER,frozen.owner());
			assertEquals("first",Files.readString(frozen.resolve("note").path()));
			assertThrows(ReadOnlyCursorException.class,() -> frozen.setName("third"));
			assertThrows(ReadOnlyCursorException.class,() -> frozen.resolve("note").delete());
		}
	}

	@Test void snapshotForkKeepsWorkingAfterRefusedPublication() throws Exception {
		try (var live=DLFSDrive.create()) {
			Files.writeString(live.resolve("note").path(),"original");
			try (var frozen=live.snapshot()) {
				Files.writeString(live.resolve("note").path(),"later");
				try (var work=frozen.fork()) {
					assertSame(frozen.value(),work.value());
					assertFalse(work.isReadOnly());
					Files.writeString(work.resolve("note").path(),"draft");
					var edited=work.value();
					assertThrows(ReadOnlyCursorException.class,work::sync);
					assertSame(edited,work.value());
					work.execute(draft -> draft.setName("experiment"));
					try (var saved=work.snapshot(); var nested=work.fork()) {
						nested.resolve("note").delete();
						nested.sync();
						assertFalse(work.resolve("note").exists());
						assertEquals("experiment",saved.name());
						assertEquals("draft",Files.readString(saved.resolve("note").path()));
					}
				}
				assertNull(frozen.name());
				assertEquals("original",Files.readString(frozen.resolve("note").path()));
				assertEquals("later",Files.readString(live.resolve("note").path()));
			}
		}
	}

	@Test void readOnlyMountAndWritableCopyAreIndependent() throws Exception {
		var record=DLFSDrive.create().value();
		var mounted=DLFSDrive.wrap(Cursors.root(record).readOnly());
		assertTrue(mounted.isReadOnly());
		assertTrue(mounted.resolve("file").isReadOnly());
		assertThrows(ReadOnlyCursorException.class,() -> mounted.setName("private"));
		assertThrows(ReadOnlyCursorException.class,() -> Files.createDirectory(mounted.fileSystem().getPath("/dir")));
		var copy=mounted.copy();
		copy.setIdentity(OWNER,"mine");
		Files.createDirectory(copy.fileSystem().getPath("/dir"));
		copy.sync();
		assertSame(record,mounted.value());
		assertNotEquals(copy.root(),mounted.root());
		assertFalse(mounted.fileSystem().isSameDrive(copy.fileSystem()));
	}

	@Test void concurrentFilesAndIdentityReconcileAsOneVersion() throws Exception {
		var now=new AtomicReference<>(CVMLong.ONE);
		var drive=DLFSDrive.create(now::get);
		var draft=drive.fork();
		drive.setIdentity(OWNER,"project");
		Files.createDirectory(draft.fileSystem().getPath("/new"));
		now.set(CVMLong.TWO);
		assertSame(draft.sync(),drive.value());
		assertEquals("project",drive.name());
		assertEquals(OWNER,drive.owner());
		assertTrue(Files.isDirectory(drive.fileSystem().getPath("/new")));
		assertEquals(CVMLong.ONE,DLFSNode.getUTime(drive.root()));
		assertEquals(CVMLong.TWO,drive.timestamp());
	}

	@Test void cannotSynthesizeIdentityOutOfCompetingChanges() {
		var drive=DLFSDrive.create();
		var fork=drive.fork();
		drive.setName("project");
		fork.setOwner(OWNER);
		var held=drive.value();
		var proposed=fork.value();
		assertThrows(MergeConflictException.class,fork::sync);
		assertSame(held,drive.value());
		assertSame(proposed,fork.value());
	}

	@Test void registryIdentityComesFromTheSlotIndependentlyOfTheSigner() {
		var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,
			(owner,key) -> BOB.getAccountKey().equals(key),(owner,value) -> BOB.signData(value),
			() -> CVMLong.ONE,0);
		var did=Strings.create("did:convex:123");
		assertEquals(did,region.drives(did).createDrive("photos").owner());
		assertEquals(did,region.drives(Address.create(123)).createDrive("photos").owner());
		assertNull(region.drives(Strings.create("local-only")).createDrive("photos").owner());
	}

	@Test void aMergedVersionHasItsOwnTimeWithoutRestampingFiles() throws Exception {
		var now=new AtomicReference<>(CVMLong.ONE);
		var drive=DLFSDrive.create(now::get);
		var fork=drive.fork();
		Files.createDirectory(drive.fileSystem().getPath("/a"));
		Files.createDirectory(fork.fileSystem().getPath("/b"));
		now.set(CVMLong.TWO);
		fork.sync();
		assertTrue(Files.exists(drive.fileSystem().getPath("/a")));
		assertTrue(Files.exists(drive.fileSystem().getPath("/b")));
		assertEquals(CVMLong.ONE,DLFSNode.getUTime(drive.root()));
		assertEquals(CVMLong.TWO,drive.timestamp());
	}

	@Test void registryBindsIdentityWithoutChangingWhatItSigns() throws Exception {
		var signs=new AtomicInteger();
		var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,r -> {
			signs.incrementAndGet();
			return ALICE.signData(r);
		},() -> CVMLong.ONE);
		var owner=ALICE.getAccountKey();
		var drive=region.drives(owner).createDrive("photos");
		var held=region.get(owner);
		var before=drive.snapshot();
		var oldRegion=region.snapshot();
		var oldDrives=region.drives(owner).snapshot();
		assertEquals(OWNER,drive.owner());
		assertEquals("photos",drive.name());
		assertSame(held.getValue().get(Strings.create("photos")),drive.root());
		assertThrows(IllegalStateException.class,() -> drive.setName("other"));
		var fork=drive.fork();
		fork.setOwner(DID.forKey(BOB.getAccountKey()));
		assertThrows(MergeConflictException.class,fork::sync);
		var detached=drive.copy();
		detached.setIdentity(null,"other");
		detached.sync();
		assertSame(held,region.get(owner));
		assertEquals(1,signs.get());
		drive.execute(d -> d.setName("photos"));
		assertEquals(1,signs.get());
		var draft=region.draftDrives(owner);
		var staged=draft.component().drive("photos");
		assertEquals(OWNER,staged.owner());
		Files.createDirectory(staged.fileSystem().getPath("/draft"));
		assertEquals(1,signs.get());
		draft.sync();
		assertEquals(2,signs.get());
		assertSame(drive.root(),region.get(owner).getValue().get(Strings.create("photos")));
		assertFalse(before.resolve("draft").exists());
		var after=drive.snapshot();
		assertEquals(2,signs.get());
		assertTrue(region.drives(owner).deleteDrive("photos"));
		var deleted=drive.snapshot();
		assertFalse(deleted.exists());
		assertNull(deleted.root());
		region.drives(owner).createDrive("photos");
		assertFalse(deleted.exists());
		assertEquals(OWNER,after.owner());
		assertEquals("photos",after.name());
		assertTrue(after.resolve("draft").exists());
		int published=signs.get();
		assertSame(held,oldRegion.get(owner));
		for (var registry:java.util.List.of(oldRegion.drives(owner),oldDrives)) {
			var old=registry.drive("photos");
			assertTrue(old.isReadOnly());
			assertTrue(old.fileSystem().isReadOnly());
			assertFalse(old.resolve("draft").exists());
			assertThrows(ReadOnlyCursorException.class,() -> old.createDirectory("edit"));
			assertThrows(ReadOnlyCursorException.class,() -> registry.deleteDrive("photos"));
		}
		assertEquals(published,signs.get());
	}

	@Test void mountValidatesTheRecordAndRejectsDriveTombstones() {
		var record=DLFSDrive.create().value();
		var tombstone=DLFSNode.createEmptyFile(CVMLong.TWO);
		assertTrue(DLFSDriveRecord.isValid(record));
		assertFalse(DLFSDriveRecord.isValid(Maps.empty()));
		assertFalse(DLFSDriveRecord.isValid(record.dissoc(DLFSDriveRecord.TIMESTAMP)));
		assertFalse(DLFSDriveRecord.isValid(record.assoc(DLFSDriveRecord.TIMESTAMP,Strings.create("bad"))));
		assertFalse(DLFSDriveRecord.isValid(record.assoc(DLFSDriveRecord.OWNER,CVMLong.ONE)));
		assertFalse(DLFSDriveRecord.isValid(record.assoc(DLFSDriveRecord.NAME,null)));
		assertFalse(DLFSDriveRecord.isValid(record.assoc(DLFSDriveRecord.NAME,Strings.create(".."))));
		assertThrows(IllegalArgumentException.class,() -> DLFSDrive.fromRecord(record.assoc(DLFSDriveRecord.ROOT,tombstone)));
		assertThrows(IllegalArgumentException.class,() -> DLFSDriveRecord.create(tombstone));
	}
}
