package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.Blobs;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Ref;
import convex.core.data.prim.CVMLong;
import convex.core.store.MemoryStore;
import convex.etch.Etch;
import convex.etch.EtchStore;

/** Host close: the final checkpoint, refusal afterwards, and its automatic-flush, fork and failure cases. */
class LatticeHostCloseTest {
	private static final Keyword KEY=Keyword.intern("close-test");

	@Test void closeSavesTheRootForReopening() throws Exception {
		Index<Keyword,ACell> value=Index.of(KEY,Blobs.createRandom(new Random(),30));
		File file;
		// Resources close in reverse: the host's final checkpoint precedes the store's close
		try (var store=EtchStore.createTemp("host-close"); var host=LatticeHost.create(store)) {
			file=store.getFile();
			host.cursor().set(value);
		}
		try (var store=EtchStore.create(file)) {
			assertEquals(value,LatticeHost.open(store).cursor().get());
		}
	}

	@Test void closingTwiceDoesNothing() throws Exception {
		var flushes=new AtomicInteger();
		var store=new MemoryStore() {
			@Override public void flush() { flushes.incrementAndGet(); }
		};
		var host=LatticeHost.create(CVMLong.ONE,store);
		host.close();
		host.close();
		assertEquals(1,flushes.get());
	}

	@Test void closedHostRefusesRetentionButStillReads() throws Exception {
		var store=new MemoryStore();
		var host=LatticeHost.create(CVMLong.ONE,store);
		Function<CVMLong,CVMLong> publisher=value -> value;
		host.close();
		assertThrows(IllegalStateException.class,host::sync);
		assertThrows(IllegalStateException.class,() -> host.sync(publisher));
		assertThrows(IllegalStateException.class,host::checkpoint);
		assertThrows(IllegalStateException.class,host::flush);
		assertThrows(IllegalStateException.class,() -> host.autoSync(Duration.ofDays(1)));
		assertThrows(IllegalStateException.class,() -> host.autoFlush(Duration.ofDays(1)));
		assertThrows(IllegalStateException.class,() -> host.attachPublisher(publisher));
		host.detachPublisher(publisher);
		assertEquals(CVMLong.ONE,host.cursor().get());
		// The in-memory value can still change, but is no longer retained.
		host.cursor().set(CVMLong.TWO);
		assertEquals(CVMLong.TWO,host.merge(CVMLong.ONE));
		assertEquals(CVMLong.ONE,store.getRootData());
	}

	@Test void closeDrainsAndStopsAutomaticFlushing() throws Exception {
		var flushing=new CountDownLatch(1);
		var release=new CountDownLatch(1);
		var flushes=new AtomicInteger();
		var retained=new AtomicBoolean();
		var flushedAfterRetaining=new AtomicBoolean();
		var store=new MemoryStore() {
			@Override public <T extends ACell> Ref<T> setRootData(T data) {
				if (CVMLong.TWO.equals(data)) retained.set(true);
				return super.setRootData(data);
			}
			@Override public void flush() {
				if (retained.get()) flushedAfterRetaining.set(true);
				if (flushes.getAndIncrement()>0) return;
				flushing.countDown();
				try { assertTrue(release.await(10,TimeUnit.SECONDS)); }
				catch (InterruptedException e) { throw new AssertionError(e); }
			}
		};
		var host=LatticeHost.create(CVMLong.ONE,store);
		var durability=host.autoFlush(Duration.ofMillis(1));
		CompletableFuture<Void> closing=null;
		try {
			host.cursor().set(CVMLong.TWO);
			try {
				// The worker holds the host's sync lock inside this flush.
				assertTrue(flushing.await(10,TimeUnit.SECONDS));
				closing=closeAsync(host);
				assertFalse(closing.isDone(),"Close drains the active flush");
			} finally { release.countDown(); }
			closing.get(10,TimeUnit.SECONDS);
			assertEquals(CVMLong.TWO,store.getRootData());
			assertTrue(flushedAfterRetaining.get(),"The final save flushes what it retained");
			int flushed=flushes.get();
			// Already closed: closing it again would otherwise flush the closed host and throw.
			durability.close();
			assertEquals(flushed,flushes.get());
		} finally {
			// A close already started owns stopping the worker: the host is never closed from two threads
			if (closing==null) host.close();
		}
	}

	@Test void storelessCloseStopsAutomaticFlushing() throws Exception {
		var host=LatticeHost.create();
		var durability=host.autoFlush(Duration.ofDays(1));
		host.close();
		assertNull(host.store());
		assertThrows(IllegalStateException.class,host::sync);
		durability.close(); // Already closed by the host, so no flush of the closed host.
	}

	@Test void closeFromAWatchCannotWaitForAWorkerThatNeedsThePublicationLock() throws Exception {
		var host=LatticeHost.create(CVMLong.ONE,new MemoryStore());
		var started=new CompletableFuture<Void>();
		var release=new CompletableFuture<Void>();
		var rejected=new AtomicReference<Exception>();
		host.autoSync(Duration.ofMillis(1),() -> {
			started.complete(null);
			release.join();
		});
		try (var watch=host.retained().watch((before,after) -> {
			// The worker's next step is host.sync(), which needs this callback to return.
			release.complete(null);
			try { host.close(); }
			catch (Exception e) { rejected.set(e); }
		})) {
			started.get(5,TimeUnit.SECONDS);
			CompletableFuture.runAsync(host::sync,Thread::startVirtualThread).get(5,TimeUnit.SECONDS);
			assertInstanceOf(IllegalStateException.class,rejected.get());
		} finally {
			release.complete(null);
		}
		try (var flusher=host.autoFlush(Duration.ofDays(1))) {
			assertEquals(CVMLong.ONE,host.checkpoint(),"Rejected close leaves the host open");
		}
		host.close();
	}

	@Test void closingAForkSavesOnlyItsOwnStore() throws Exception {
		var originStore=new MemoryStore();
		var origin=LatticeHost.create(CVMLong.ONE,originStore);
		origin.checkpoint();
		var forkStore=new MemoryStore();
		var fork=origin.fork(forkStore);
		fork.cursor().set(CVMLong.TWO);
		fork.close();
		assertEquals(CVMLong.TWO,forkStore.getRootData());
		assertEquals(CVMLong.ONE,originStore.getRootData());
		assertEquals(CVMLong.ONE,origin.cursor().get());
		assertThrows(IllegalStateException.class,fork::sync);
		assertEquals(CVMLong.ONE,origin.checkpoint(),"The origin stays open");
	}

	@Test void failedFinalFlushLeavesTheHostOpenForRetry() throws Exception {
		var flushes=new AtomicInteger();
		try (var store=new EtchStore(Etch.createTempEtch("host-close-failure")) {
			@Override public void flush() throws IOException {
				if (flushes.getAndIncrement()==0) throw new IOException("disk unavailable");
				super.flush();
			}
		}) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			host.cursor().set(CVMLong.TWO);
			assertEquals("disk unavailable",assertThrows(IOException.class,host::close).getMessage());
			// The root was retained; only the barrier failed.
			assertEquals(CVMLong.TWO,store.getRootData());
			assertEquals(CVMLong.TWO,host.sync(),"Still open");
			host.close();
			assertEquals(2,flushes.get());
			assertThrows(IllegalStateException.class,host::sync);
		}
	}

	@Test void aFatalLastApplicationSyncStillStopsFlushingAndSaves() throws Exception {
		var store=new MemoryStore();
		var host=LatticeHost.create(CVMLong.ONE,store);
		var closing=new AtomicBoolean();
		var failure=new OutOfMemoryError("simulated");
		var syncer=host.autoSync(Duration.ofDays(1),() -> { if (closing.get()) throw failure; });
		var flusher=host.autoFlush(Duration.ofDays(1));
		host.cursor().set(CVMLong.TWO);
		closing.set(true);

		assertSame(failure,assertThrows(OutOfMemoryError.class,host::close));
		assertSame(failure,syncer.failure().toCompletableFuture().getNow(null));
		assertEquals(CVMLong.TWO,store.getRootData(),"The save still runs");
		assertThrows(IllegalStateException.class,host::sync,"The host is closed");
		flusher.close(); // Already closed by the host, so no flush of the closed host.
	}

	@Test void noAutomaticWorkerStartsOnceCloseHasBegun() throws Exception {
		var flushes=new AtomicInteger();
		try (var store=new EtchStore(Etch.createTempEtch("host-closing")) {
			@Override public void flush() throws IOException {
				if (flushes.getAndIncrement()==0) throw new IOException("disk unavailable");
				super.flush();
			}
		}) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			assertThrows(IOException.class,host::close);
			assertEquals(CVMLong.ONE,host.sync(),"Still open");
			assertThrows(IllegalStateException.class,() -> host.autoFlush(Duration.ofDays(1)));
			assertThrows(IllegalStateException.class,() -> host.autoSync(Duration.ofDays(1)));
			host.close();
		}
	}

	@Test void closeWithAPublisherAttachedStillCheckpoints() throws Exception {
		var store=new MemoryStore();
		var host=LatticeHost.create(CVMLong.ONE,store);
		var published=new AtomicReference<CVMLong>();
		var publications=new AtomicInteger();
		Function<CVMLong,CVMLong> publisher=value -> {
			publications.incrementAndGet();
			published.set(value);
			return value;
		};
		host.attachPublisher(publisher);
		host.cursor().set(CVMLong.TWO);
		host.close();
		assertEquals(1,publications.get());
		assertEquals(CVMLong.TWO,published.get());
		assertEquals(CVMLong.TWO,store.getRootData());
		host.detachPublisher(publisher); // A node closed after the host still detaches.
	}

	private static CompletableFuture<Void> closeAsync(LatticeHost<?> host) {
		var closed=new CompletableFuture<Void>();
		Thread.ofVirtual().start(() -> {
			try {
				host.close();
				closed.complete(null);
			} catch (Throwable e) { closed.completeExceptionally(e); }
		});
		return closed;
	}
}
