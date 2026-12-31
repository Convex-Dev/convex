package convex.dlfs.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.etch.EtchStore;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.LatticeHost;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.Root;
import convex.lattice.fs.DLFSLattice;
import convex.lattice.fs.DLFSNode;
import convex.lattice.generic.MapLattice;
import convex.dlfs.DLFSDriveManager;
import convex.dlfs.DLFSDrives;
import convex.node.NodeConfig;
import convex.node.NodeServer;
import convex.node.RelayHost;

public class DLFSDriveManagerTest {

	private static final MapLattice<AString, AVector<ACell>> LATTICE=MapLattice.create(DLFSLattice.INSTANCE);

	private static AForkableCursor<AHashMap<AString, AVector<ACell>>> createCursor() {
		return Cursors.root(LATTICE.zero());
	}

	@Test
	public void testCursorBackedRegistrySurvivesManagerReconstruction() throws Exception {
		AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor=createCursor();
		DLFSDriveManager first=new DLFSDriveManager(cursor);

		assertTrue(first.createDrive(null, "home"));
		FileSystem home=first.getDrive(null, "home");
		assertNotNull(home);
		Files.writeString(home.getPath("/hello.txt"), "persistent view");
		((convex.lattice.fs.DLFileSystem)home).sync();

		DLFSDriveManager reconstructed=new DLFSDriveManager(cursor);
		assertEquals(List.of("home"), reconstructed.listDrives(null));
		FileSystem restored=reconstructed.getDrive(null, "home");
		assertNotNull(restored);
		assertEquals("persistent view", Files.readString(restored.getPath("/hello.txt")));
	}

	@Test
	public void testRoutesIdentitiesToIndependentComponents() {
		DLFSDrives alice=DLFSDrives.create();
		DLFSDrives bob=DLFSDrives.create();
		DLFSDriveManager manager=DLFSDriveManager.createRouter()
			.mount("did:example:alice",alice)
			.mount("did:example:bob",bob);

		assertTrue(manager.createDrive("did:example:alice","home"));
		assertTrue(manager.createDrive("did:example:bob","work"));

		assertEquals(List.of("home"),manager.listDrives("did:example:alice"));
		assertEquals(List.of("work"),manager.listDrives("did:example:bob"));
		assertNull(manager.getDrive("did:example:alice","work"));
		assertNull(manager.getDrive("did:example:bob","home"));
	}

	@Test
	public void testRemountReplacesEverythingTheManagerGivesOut() throws Exception {
		DLFSDrives before=DLFSDrives.create();
		DLFSDrives after=DLFSDrives.create();
		after.createDrive("home");
		DLFSDrives other=DLFSDrives.create();
		DLFSDriveManager manager=DLFSDriveManager.createRouter().mount(null,before).mount("did:example:bob",other);
		assertTrue(manager.createDrive(null,"home"));
		Files.writeString(manager.getDrive(null,"home").getPath("/note.txt"),"before");
		assertThrows(IllegalStateException.class,() -> manager.mount(null,after),"replacing is a separate act");

		manager.remount(null,after);
		Files.writeString(manager.getDrive(null,"home").getPath("/new.txt"),"after");
		assertFalse(Files.exists(manager.getDrive(null,"home").getPath("/note.txt")));
		assertFalse(Files.exists(before.drive("home").fileSystem().getPath("/new.txt")));
		assertTrue(manager.createDrive(null,"work"));
		assertEquals(List.of("home"),before.driveNames());
		assertTrue(manager.createDrive("did:example:bob","bobs"));
		assertEquals(List.of("bobs"),other.driveNames());

		// An identity with nothing mounted can be given a component this way too
		manager.remount("did:example:carol",before);
		assertEquals(List.of("home"),manager.listDrives("did:example:carol"));
		assertThrows(IllegalArgumentException.class,() -> manager.remount(null,null));
	}

	@Test
	public void testRouterFailsClosedForUnmountedIdentity() {
		DLFSDriveManager manager=DLFSDriveManager.createRouter()
			.mount("did:example:alice",DLFSDrives.create());

		assertFalse(manager.createDrive("did:example:bob","home"));
		assertEquals(List.of(),manager.listDrives("did:example:bob"));
		assertNull(manager.getDrive("did:example:bob","home"));
	}

	@Test
	public void testCursorBackedRenameAndDeleteChangeCanonicalRegistry() throws Exception {
		AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor=createCursor();
		var component=convex.dlfs.DLFSDrives.wrap(cursor);
		DLFSDriveManager manager=new DLFSDriveManager(component);
		assertTrue(manager.createDrive(null, "before"));
		Files.writeString(manager.getDrive(null, "before").getPath("/data"), "kept");

		assertTrue(manager.renameDrive(null, "before", "after"));
		AVector<ACell> renameTombstone=cursor.get().get(Strings.create("before"));
		assertTrue(DLFSNode.isRegularFile(renameTombstone));
		assertNotNull(cursor.get().get(Strings.create("after")));
		assertEquals("kept", Files.readString(manager.getDrive(null, "after").getPath("/data")));

		assertTrue(manager.deleteDrive(null, "after"));
		AVector<ACell> deleteTombstone=cursor.get().get(Strings.create("after"));
		assertTrue(DLFSNode.isRegularFile(deleteTombstone));
		assertTrue(new DLFSDriveManager(cursor).listDrives(null).isEmpty());
	}

	@Test
	public void testDriveDeleteAndRenameDoNotResurrectFromStaleReplica() throws Exception {
		MapLattice<AString, AVector<ACell>> lattice=MapLattice.create(DLFSLattice.INSTANCE);
		Root<AHashMap<AString, AVector<ACell>>> deleted=Cursors.root(lattice.zero());
		DLFSDriveManager deleteManager=new DLFSDriveManager(deleted);
		assertTrue(deleteManager.createDrive(null,"home"));
		AHashMap<AString,AVector<ACell>> staleHome=deleted.get();
		assertTrue(deleteManager.deleteDrive(null,"home"));
		deleted.updateAndGet(own -> lattice.merge(own,staleHome));
		assertNull(deleteManager.getDrive(null,"home"));
		assertTrue(deleteManager.listDrives(null).isEmpty());

		Root<AHashMap<AString, AVector<ACell>>> renamed=Cursors.root(lattice.zero());
		DLFSDriveManager renameManager=new DLFSDriveManager(renamed);
		assertTrue(renameManager.createDrive(null,"before"));
		Files.writeString(renameManager.getDrive(null,"before").getPath("/data"),"kept");
		AHashMap<AString,AVector<ACell>> staleBefore=renamed.get();
		assertTrue(renameManager.renameDrive(null,"before","after"));
		renamed.updateAndGet(own -> lattice.merge(own,staleBefore));
		assertNull(renameManager.getDrive(null,"before"));
		assertEquals("kept",Files.readString(renameManager.getDrive(null,"after").getPath("/data")));
	}

	@Test
	public void testDeletedDriveCanBeRecreatedWithNewerTimestamp() {
		AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor=createCursor();
		var time=new java.util.concurrent.atomic.AtomicReference<>(CVMLong.create(100));
		var component=DLFSDrives.wrap(cursor,time::get);
		DLFSDriveManager manager=new DLFSDriveManager(component);
		assertTrue(manager.createDrive(null,"home"));
		time.set(CVMLong.create(200));
		assertTrue(manager.deleteDrive(null,"home"));
		CVMLong deletionTime=DLFSNode.getUTime(cursor.get().get(Strings.create("home")));
		time.set(CVMLong.create(300));
		assertTrue(manager.createDrive(null,"home"));
		AVector<ACell> recreated=cursor.get().get(Strings.create("home"));
		assertTrue(DLFSNode.isDirectory(recreated));
		assertEquals(CVMLong.create(200),deletionTime);
		assertEquals(CVMLong.create(300),DLFSNode.getUTime(recreated));
	}

	@Test
	public void testEqualTimestampLocalRegistryMutationRemainsOwn() {
		AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor=createCursor();
		var component=DLFSDrives.wrap(cursor,() -> CVMLong.create(100));
		DLFSDriveManager manager=new DLFSDriveManager(component);
		assertTrue(manager.createDrive(null,"home"));
		assertTrue(manager.deleteDrive(null,"home"));
		AHashMap<AString,AVector<ACell>> deleted=cursor.get();

		assertTrue(manager.createDrive(null,"home"));
		assertEquals(CVMLong.create(100),
			DLFSNode.getUTime(cursor.get().get(Strings.create("home"))));

		cursor.updateAndGet(own -> LATTICE.merge(own,deleted));
		assertNotNull(manager.getDrive(null,"home"),
			"the local recreated drive is own and must win an equal-timestamp stale tombstone");
	}

	@Test
	public void testTombstonesDoNotConsumeLiveDriveLimit() {
		DLFSDrives drives=DLFSDrives.create();
		assertNotNull(drives.createDrive("first",1));
		assertTrue(drives.deleteDrive("first"));
		assertNotNull(drives.createDrive("second",1));
		assertEquals(List.of("second"),drives.driveNames());
	}

	@Test
	public void testDriveMutationUsesExactSuppliedTimestamp() {
		AString home=Strings.create("home");
		AHashMap<AString,AVector<ACell>> initial=convex.core.data.Maps.of(
			home,DLFSNode.createDirectory(CVMLong.create(1_031)));
		Root<AHashMap<AString, AVector<ACell>>> cursor=
			Cursors.root(initial);
		var component=DLFSDrives.wrap(cursor,() -> CVMLong.create(1_000));
		DLFSDriveManager manager=new DLFSDriveManager(component);

		assertTrue(manager.deleteDrive(null,"home"));
		AVector<ACell> tombstone=cursor.get().get(home);
		assertEquals(CVMLong.create(1_000),DLFSNode.getUTime(tombstone),
			"local mutation must not ratchet against the stored timestamp");
	}

	@Test
	public void testDriveMergeRejectsDistantFutureTombstones() {
		MapLattice<AString, AVector<ACell>> lattice=MapLattice.create(
			DLFSLattice.withClock(() -> CVMLong.create(1_000),30));
		AString home=Strings.create("home");
		AString untracked=Strings.create("untracked");
		AHashMap<AString,AVector<ACell>> initial=convex.core.data.Maps.of(
			home,DLFSNode.createDirectory(CVMLong.create(900)));
		Root<AHashMap<AString, AVector<ACell>>> cursor=
			Cursors.root(initial);

		AHashMap<AString,AVector<ACell>> foreign=convex.core.data.Maps.of(
			home,DLFSNode.createEmptyFile(CVMLong.create(1_031)),
			untracked,DLFSNode.createEmptyFile(CVMLong.create(1_031)));
		cursor.updateAndGet(own -> lattice.merge(own,foreign));

		assertTrue(DLFSNode.isDirectory(cursor.get().get(home)));
		assertNull(cursor.get().get(untracked));
	}

	@Test
	public void testCursorBackedRegistryDiscoversMergedUntrackedDrive() {
		AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor=createCursor();
		var component=convex.dlfs.DLFSDrives.wrap(cursor);
		DLFSDriveManager manager=new DLFSDriveManager(component);
		AString remote=Strings.create("remote");

		cursor.updateAndGet(own -> LATTICE.merge(own,convex.core.data.Maps.of(
			remote,DLFSNode.createDirectory(convex.core.data.prim.CVMLong.ZERO))));

		assertEquals(List.of("remote"), manager.listDrives(null));
		assertNotNull(manager.getDrive(null, "remote"));
	}

	@Test
	public void testClosingCachedFileSystemDoesNotChangeRegistryState() throws Exception {
		DLFSDrives drives=DLFSDrives.create();
		DLFSDriveManager manager=new DLFSDriveManager(drives);
		assertTrue(manager.createDrive(null,"home"));
		FileSystem first=manager.getDrive(null,"home");
		AHashMap<AString,AVector<ACell>> registry=drives.value();

		first.close();
		FileSystem reopened=manager.getDrive(null,"home");

		assertNotSame(first,reopened);
		assertTrue(reopened.isOpen());
		assertEquals(registry,drives.value());
		assertEquals(List.of("home"),manager.listDrives(null));
	}

	@Test
	public void testConcurrentCreateHasSingleWinner() throws Exception {
		AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor=createCursor();
		DLFSDriveManager first=new DLFSDriveManager(cursor);
		DLFSDriveManager second=new DLFSDriveManager(cursor);
		CountDownLatch ready=new CountDownLatch(2);
		CountDownLatch start=new CountDownLatch(1);

		// Daemon workers and bounded shutdown keep a deadlock regression from hanging the JVM.
		ExecutorService executor=Executors.newFixedThreadPool(2,Thread.ofPlatform().daemon().factory());
		try {
			Future<Boolean> a=executor.submit(()->{
				ready.countDown();
				assertTrue(start.await(5,TimeUnit.SECONDS),"first creator was not released");
				return first.createDrive(null,"same");
			});
			Future<Boolean> b=executor.submit(()->{
				ready.countDown();
				assertTrue(start.await(5,TimeUnit.SECONDS),"second creator was not released");
				return second.createDrive(null,"same");
			});
			assertTrue(ready.await(5,TimeUnit.SECONDS),"both creators must be ready");
			start.countDown();
			assertTrue(a.get(10,TimeUnit.SECONDS) ^ b.get(10,TimeUnit.SECONDS),
				"exactly one concurrent creator must report success");
		} finally {
			start.countDown();
			executor.shutdownNow();
			assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS),"drive creators did not stop");
		}
		assertEquals(List.of("same"), first.listDrives(null));
	}

	@Test
	public void aDriveCreatedMeanwhileThroughTheManagerCountsAgainstTheLimit() {
		var manager=new AtomicReference<DLFSDriveManager>();
		var interleaved=new AtomicBoolean();
		// Another creation lands after this one has counted the drives, before it commits
		var cursor=new Root<AHashMap<AString,AVector<ACell>>>(LATTICE.zero()) {
			@Override protected boolean install(AHashMap<AString,AVector<ACell>> held,AHashMap<AString,AVector<ACell>> next) {
				if (manager.get()!=null && interleaved.compareAndSet(false,true)) manager.get().createDrive(null,"other");
				return super.install(held,next);
			}
		};
		DLFSDriveManager drives=new DLFSDriveManager(cursor);
		for (int i=0; i<DLFSDriveManager.MAX_DRIVES_PER_IDENTITY-1; i++) assertTrue(drives.createDrive(null,"drive"+i));
		manager.set(drives);

		assertFalse(drives.createDrive(null,"last"));
		assertTrue(interleaved.get());
		List<String> names=drives.listDrives(null);
		assertEquals(DLFSDriveManager.MAX_DRIVES_PER_IDENTITY,names.size());
		assertTrue(names.contains("other"));
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testRegistrySyncIsExplicit() throws IOException {
		MapLattice<AString, AVector<ACell>> lattice=MapLattice.create(DLFSLattice.INSTANCE);
		try (LatticeHost<AHashMap<AString, AVector<ACell>>> host=LatticeHost.create(lattice.zero(),null)) {
			AtomicReference<ACell> synced=new AtomicReference<>();
			host.attachPublisher(value->{ synced.set(value); return value; });
			var component=convex.dlfs.DLFSDrives.wrap(host.cursor());
			DLFSDriveManager manager=new DLFSDriveManager(component,host::sync);

			assertTrue(manager.createDrive(null, "home"));
			assertNull(synced.get(), "in-memory registry mutation must not perform I/O implicitly");
			manager.sync();

			AHashMap<AString, AVector<ACell>> value=(AHashMap<AString, AVector<ACell>>)synced.get();
			assertNotNull(value);
			assertNotNull(value.get(Strings.create("home")));
		}
	}

	@Test
	public void testEtchRestartRestoresRegistryAndContents() throws Exception {
		MapLattice<AString, AVector<ACell>> lattice=MapLattice.create(DLFSLattice.INSTANCE);
		try (EtchStore store=EtchStore.createTemp("dlfs-registry")) {
			// Each node closes before the host it borrows; the first host's close saves what it has just checkpointed
			try (LatticeHost<AHashMap<AString, AVector<ACell>>> firstHost=RelayHost.open(lattice,store);
					NodeServer<AHashMap<AString, AVector<ACell>>> first=new NodeServer<>(firstHost,NodeConfig.port(-1))) {
				first.launch();
				var drives=DLFSDrives.connect(first.getHost().cursor(),store);
				DLFSDriveManager manager=new DLFSDriveManager(drives);
				assertTrue(manager.createDrive(null, "home"));
				Files.writeString(manager.getDrive(null, "home").getPath("/hello.txt"), "after restart");
				manager.sync();
				first.getHost().checkpoint();
			}

			try (LatticeHost<AHashMap<AString, AVector<ACell>>> restoredHost=RelayHost.open(lattice,store);
					NodeServer<AHashMap<AString, AVector<ACell>>> restored=new NodeServer<>(restoredHost,NodeConfig.port(-1))) {
				restored.launch();
				var drives=DLFSDrives.connect(restored.getHost().cursor(),store);
				DLFSDriveManager manager=new DLFSDriveManager(drives);
				assertEquals(List.of("home"), manager.listDrives(null));
				assertEquals("after restart",
					Files.readString(manager.getDrive(null, "home").getPath("/hello.txt")));
			}
		}
	}
}
