package convex.lattice.fs;

import static java.nio.file.StandardWatchEventKinds.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.ClosedWatchServiceException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.ProviderMismatchException;
import java.nio.file.WatchEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.Cursors;
import convex.lattice.fs.impl.DLFSDirectory;

class DLFSWatchTest {
	private final DLFSDirectory drive=new DLFSDirectory(Cursors.root(DLFSNode.createDirectory(CVMLong.ZERO)));

	@Test void observePublishedChildrenWithoutMountingOrWatchingPrivateEdits() {
		var dir=drive.createDirectory("work");
		var changes=new ArrayList<DLFSChange>();
		try (var watch=dir.watchChanges(changes::add)) {
			drive.createFile("elsewhere");
			var draft=drive.fork();
			draft.resolve("work").createFile("note");
			assertTrue(changes.isEmpty());
			draft.sync();
			dir.resolve("note").setData(Blob.fromHex("ab"));
			dir.resolve("note").delete();
			assertEquals(List.of(
				new DLFSChange(DLFSChange.Kind.CREATE,Strings.create("note")),
				new DLFSChange(DLFSChange.Kind.MODIFY,Strings.create("note")),
				new DLFSChange(DLFSChange.Kind.DELETE,Strings.create("note"))),changes);
			dir.delete();
			drive.createDirectory("work");
			assertSame(DLFSChange.INVALIDATED,changes.get(3));
			assertSame(DLFSChange.OVERFLOW,changes.get(4));
		}
		dir.createFile("later");
		assertEquals(5,changes.size());
		assertThrows(UnsupportedOperationException.class,()->drive.snapshot().watchChanges(changes::add));
	}

	@Test void rawReplacementReportsOnlyVisibleNames() {
		var root=Cursors.root(DLFSNode.createDirectory(CVMLong.ZERO));
		var changes=new ArrayList<DLFSChange>();
		try (var watch=new DLFSDirectory(root).watchChanges(changes::add)) {
			root.set(root.get().append(Index.of(Strings.create("gone"),CVMLong.ZERO)));
			assertTrue(changes.isEmpty());
			var other=drive.createDirectory("folder");
			root.set(drive.value());
			other.createFile("nested");
			root.set(drive.value());
			assertEquals(List.of(
				new DLFSChange(DLFSChange.Kind.CREATE,Strings.create("folder")),
				new DLFSChange(DLFSChange.Kind.MODIFY,Strings.create("folder"))),changes);
		}
	}

	@Test void registerFilterDrainAndReset() throws Exception {
		var fs=drive.fileSystem();
		var dir=drive.createDirectory("dir");
		try (var service=fs.newWatchService()) {
			var path=fs.getPath("dir");
			var key=path.register(service,ENTRY_CREATE);
			assertSame(path,key.watchable());
			assertNull(service.poll(0,TimeUnit.NANOSECONDS));
			var file=dir.createFile("first");
			file.setData(Blob.fromHex("01"));
			assertSame(key,fs.getPath("/dir/.").register(service,ENTRY_DELETE));
			assertSame(key,service.poll());
			var batch=key.pollEvents();
			assertEquals(1,batch.size());
			assertEquals(ENTRY_CREATE,batch.getFirst().kind());
			assertEquals(fs.getPath("first"),batch.getFirst().context());
			file.delete();
			assertNull(service.poll());
			assertTrue(key.reset());
			assertSame(key,service.take());
			assertEquals(ENTRY_DELETE,key.pollEvents().getFirst().kind());
			assertTrue(key.reset());
			Files.delete(path);
			assertSame(key,service.poll());
			assertFalse(key.isValid());
			assertFalse(key.reset());
			drive.createDirectory("dir");
			assertNotSame(key,path.register(service,ENTRY_MODIFY));
		}
	}

	@Test void overflowResetsAndCancellationKeepsQueuedEvents() throws Exception {
		var fs=drive.fileSystem();
		try (var service=fs.newWatchService()) {
			var key=fs.getRoot().register(service,ENTRY_CREATE);
			for (int i=0;i<DLWatchService.MAX_EVENTS+2;i++) drive.createFile("item"+i);
			assertSame(key,service.poll());
			var batch=key.pollEvents();
			assertEquals(1,batch.size());
			assertSame(OVERFLOW,batch.getFirst().kind());
			assertNull(batch.getFirst().context());
			assertTrue(key.reset());
			drive.createFile("next");
			key.cancel();
			drive.createFile("ignored");
			assertSame(key,service.poll());
			assertEquals(1,key.pollEvents().size());
			assertFalse(key.reset());
		}
	}

	@Test void malformedStoredNamesCannotBecomeNavigableEventPaths() throws Exception {
		var fs=drive.fileSystem();
		try (var service=fs.newWatchService()) {
			var key=fs.getRoot().register(service,ENTRY_CREATE);
			var children=Index.of(Strings.create("../other"),DLFSNode.createEmptyFile(CVMLong.ONE));
			fs.merge(DLFSNode.createDirectory(CVMLong.ONE).assoc(DLFSNode.POS_DIR,children));
			assertSame(key,service.poll());
			assertSame(OVERFLOW,key.pollEvents().getFirst().kind());
		}
	}

	@Test void registrationChecksAndCloseWakeWaiters() throws Exception {
		var fs=drive.fileSystem();
		drive.createFile("file");
		try (var service=fs.newWatchService();var pool=Executors.newVirtualThreadPerTaskExecutor()) {
			assertThrows(NoSuchFileException.class,()->fs.getPath("missing").register(service,ENTRY_CREATE));
			assertThrows(NotDirectoryException.class,()->fs.getPath("file").register(service,ENTRY_CREATE));
			assertThrows(IllegalArgumentException.class,()->fs.getRoot().register(service,OVERFLOW));
			assertThrows(UnsupportedOperationException.class,()->fs.getRoot().register(service,
					new WatchEvent.Kind<?>[]{ENTRY_CREATE},()->"recursive"));
			assertThrows(ProviderMismatchException.class,()->DLFS.create().getRoot().register(service,ENTRY_CREATE));
			var key=fs.getRoot().register(service,ENTRY_CREATE);
			var started=new CountDownLatch(1);
			var waiter=pool.submit(()->{
				started.countDown();
				assertThrows(ClosedWatchServiceException.class,service::take);
			});
			assertTrue(started.await(5,TimeUnit.SECONDS));
			fs.close();
			waiter.get(5,TimeUnit.SECONDS);
			assertFalse(key.isValid());
			assertThrows(ClosedWatchServiceException.class,service::poll);
		}
	}
}
