package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.Ref;
import convex.core.data.prim.CVMLong;
import convex.core.store.AStore;
import convex.core.store.MemoryStore;
import convex.core.store.NullStore;
import convex.etch.Etch;
import convex.etch.EtchStore;

class LatticeHostDurabilityTest {
	@Test void durableWatchBatchesSyncsAndExcludesWorkingEdits() throws Exception {
		try (var store=EtchStore.createTemp("host-durable")) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			var durable=host.durable();
			var events=new ArrayList<String>();
			try (var watch=durable.watch((before,after) ->
					events.add((before.exists()?before.value():"absent")+"->"+after.value()))) {
				host.flush();
				host.sync();
				host.cursor().set(CVMLong.TWO);
				host.sync();
				host.cursor().set(CVMLong.ONE);
				assertFalse(durable.exists());
				assertTrue(events.isEmpty());
				host.flush();
				assertEquals(CVMLong.TWO,durable.value());
				host.flush();
				host.checkpoint();
				host.checkpoint();
				assertEquals(List.of("absent->2","2->1"),events);
			}
			host.cursor().set(CVMLong.TWO);
			host.close();
			assertEquals(CVMLong.TWO,durable.value());
			assertEquals(2,events.size());
		}
	}

	@Test void failedFlushKeepsLastConfirmationUntilRetry() throws Exception {
		try (var store=new EtchStore(Etch.createTempEtch("host-retry")) {
			boolean fail;
			@Override public void flush() throws IOException {
				if (fail) throw new IOException("disk unavailable");
				super.flush();
			}
		}) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			host.checkpoint();
			host.cursor().set(CVMLong.TWO);
			host.sync();
			assertEquals(CVMLong.ONE,host.durable().value(),"First access after a later sync");
			var events=new ArrayList<CVMLong>();
			try (var watch=host.durable().watch((before,after) -> events.add(after.value()))) {
				store.fail=true;
				assertThrows(IOException.class,host::checkpoint);
				assertEquals(CVMLong.TWO,host.retained().value());
				assertEquals(CVMLong.ONE,host.durable().value());
				assertTrue(events.isEmpty());
				store.fail=false;
				host.flush();
				assertEquals(List.of(CVMLong.TWO),events);
			}
		}
	}

	@Test void automaticFlushConfirmsExistingNilOnlyAfterTheBarrier() throws Exception {
		try (var store=EtchStore.createTemp("host-existing")) {
			store.setRootData(null);
			var host=LatticeHost.open(CVMLong.ONE,store);
			assertFalse(host.durable().exists());
			var confirmed=new CompletableFuture<CVMLong>();
			try (var watch=host.durable().watch((before,after) -> confirmed.complete(after.value()));
					var flusher=host.autoFlush(Duration.ofMillis(1))) {
				assertNull(confirmed.get(10,TimeUnit.SECONDS));
				assertTrue(host.durable().exists());
			}
		}
	}

	@Test void noDurableRootWithoutPersistentStorage() throws Exception {
		try (var memory=new MemoryStore()) {
			for (AStore store:new AStore[]{null,NullStore.INSTANCE,memory}) {
				var host=LatticeHost.create(CVMLong.ONE,store);
				var events=new ArrayList<CVMLong>();
				try (var watch=host.durable().watch((before,after) -> events.add(after.value()))) {
					host.checkpoint();
					assertFalse(host.durable().exists());
					assertTrue(events.isEmpty());
				}
			}
		}
	}

	@Test void retentionPrecedesPublicationAndSurvivesLaterFailures() throws Exception {
		var events=new ArrayList<String>();
		try (var store=new MemoryStore() {
			boolean reject=true;
			@Override public <T extends ACell> Ref<T> setRootData(T data) {
				if (reject) throw new IllegalStateException("Retain failed");
				return super.setRootData(data);
			}
			@Override public void flush() {
				events.add("flush");
				throw new IllegalStateException("Flush failed");
			}
		}) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			var retained=host.retained();
			try (var watch=retained.watch((before,after) ->
					events.add((before.exists()?before.value():"absent")+"->"+after.value()))) {
				assertThrows(IllegalStateException.class,host::sync);
				assertFalse(retained.exists());
				assertTrue(events.isEmpty());
				store.reject=false;
				assertThrows(IllegalStateException.class,() -> host.sync(value -> {
					events.add("publish "+value);
					throw new IllegalStateException("Publish failed");
				}));
				assertEquals(CVMLong.ONE,retained.value());
				host.cursor().set(CVMLong.TWO);
				assertThrows(IllegalStateException.class,host::checkpoint);
				assertEquals(CVMLong.TWO,retained.value());
				host.sync();
				assertEquals(List.of("absent->1","publish 1","1->2","flush"),events);
			}
		}
	}

	@Test void retainedWatchCannotPublishAheadOfTheOuterSync() throws Exception {
		try (var store=new MemoryStore()) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			var published=new ArrayList<CVMLong>();
			host.attachPublisher(value -> { published.add(value); return value; });
			var rejected=new AtomicInteger();
			try (var watch=host.retained().watch((before,after) -> {
				if (!CVMLong.ONE.equals(after.value())) return;
				host.cursor().set(CVMLong.TWO);
				try { host.sync(); }
				catch (IllegalStateException e) { rejected.incrementAndGet(); }
			})) {
				host.sync();
				assertEquals(List.of(CVMLong.ONE),published);
				assertEquals(1,rejected.get());
				assertEquals(CVMLong.ONE,host.retained().value());
				host.sync();
				assertEquals(List.of(CVMLong.ONE,CVMLong.TWO),published);
			}
		}
	}

	@Test void durableWatchCanReadButCannotRepublishOrStopWorkers() throws Exception {
		try (var store=EtchStore.createTemp("host-callback");
				var host=LatticeHost.create(CVMLong.ONE,store);
				var syncer=host.autoSync(Duration.ofDays(1));
				var flusher=host.autoFlush(Duration.ofDays(1))) {
			var checked=new CompletableFuture<Void>();
			try (var watch=host.durable().watch((before,after) -> {
				try {
					assertEquals(after.value(),host.retained().value());
					assertEquals(after.value(),host.durable().value());
					assertThrows(IllegalStateException.class,() -> host.sync(value -> value));
					assertThrows(IllegalStateException.class,host::flush);
					assertThrows(IllegalStateException.class,host::checkpoint);
					assertThrows(IllegalStateException.class,host::close);
					assertThrows(IllegalStateException.class,syncer::close);
					assertThrows(IllegalStateException.class,flusher::close);
					checked.complete(null);
				} catch (Throwable e) {
					// Watch delivery isolates callback failures from the checkpoint.
					checked.completeExceptionally(e);
				}
			})) {
				host.checkpoint();
				assertTrue(checked.isDone());
				checked.join();
				assertFalse(syncer.schedule().isDone());
				assertThrows(IllegalStateException.class,() -> host.autoFlush(Duration.ofDays(1)));
			}
		}
	}

	@Test void publisherCannotReenterItsOwnHostButCanSyncAnother() throws Exception {
		var host=LatticeHost.create(CVMLong.ONE,null);
		var other=LatticeHost.create(CVMLong.TWO,null);
		assertThrows(IllegalStateException.class,() -> host.sync(value -> host.sync()));
		assertEquals(CVMLong.ONE,host.sync(value -> {
			assertEquals(CVMLong.TWO,other.sync());
			return value;
		}));
	}

	@Test void checkpointReturnsSavedSnapshotAndSerialisesPublicationWithFlush() throws Exception {
		var entered=new CountDownLatch(1);
		var release=new CountDownLatch(1);
		try (var store=new MemoryStore() {
			@Override public void flush() {
				entered.countDown();
				try { assertTrue(release.await(10,TimeUnit.SECONDS)); }
				catch (InterruptedException e) { throw new AssertionError(e); }
			}
		}; var executor=Executors.newVirtualThreadPerTaskExecutor()) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			var saved=executor.submit(host::checkpoint);
			try {
				assertTrue(entered.await(10,TimeUnit.SECONDS));
				host.cursor().set(CVMLong.TWO);
				assertEquals(CVMLong.ONE,store.getRootData());
			} finally { release.countDown(); }
			assertEquals(CVMLong.ONE,saved.get(10,TimeUnit.SECONDS));
			assertEquals(CVMLong.TWO,host.cursor().get());
			assertEquals(CVMLong.TWO,host.checkpoint());
		}
	}

	@Test void checkpointFailureDoesNotUndoTheEditAndCanBeRetried() throws Exception {
		var attempts=new AtomicInteger();
		try (var store=new MemoryStore() {
			@Override public void flush() {
				if (attempts.getAndIncrement()==0) throw new IllegalStateException("disk unavailable");
			}
		}) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			assertThrows(IllegalStateException.class,host::checkpoint);
			assertEquals(CVMLong.ONE,host.cursor().get());
			assertEquals(CVMLong.ONE,store.getRootData());
			assertEquals(CVMLong.ONE,host.checkpoint());
			assertEquals(2,attempts.get());
		}
	}

	@Test void automaticFlushReportsFailureRetriesAndNeverPublishesWorkingState() throws Exception {
		var attempts=new AtomicInteger();
		var retried=new CountDownLatch(1);
		try (var store=new MemoryStore() {
			@Override public void flush() {
				if (attempts.getAndIncrement()==0) throw new IllegalStateException("disk unavailable");
				retried.countDown();
			}
		}) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			host.sync();
			host.cursor().set(CVMLong.TWO);
			try (var durability=host.autoFlush(Duration.ofMillis(1))) {
				assertEquals("disk unavailable",durability.failure().toCompletableFuture().get(10,TimeUnit.SECONDS).getMessage());
				assertTrue(retried.await(10,TimeUnit.SECONDS));
				assertThrows(IllegalStateException.class,() -> host.autoFlush(Duration.ofSeconds(1)));
			}
			assertEquals(CVMLong.ONE,store.getRootData());
			assertEquals(CVMLong.TWO,host.cursor().get());
			int before=attempts.get();
			try (var another=host.autoFlush(Duration.ofDays(1))) { }
			assertEquals(before+1,attempts.get(),"Closing performs a final barrier");
			assertEquals(CVMLong.TWO,host.checkpoint(),"Store remains usable");
		}
	}

	@Test void automaticFlushReportsAnErrorAndKeepsFlushing() throws Exception {
		var attempts=new AtomicInteger();
		var retried=new CountDownLatch(1);
		try (var store=new MemoryStore() {
			@Override public void flush() {
				// e.g. EtchCorruptionError: a periodic task that throws is never rescheduled
				if (attempts.getAndIncrement()==0) throw new AssertionError("corrupt store");
				retried.countDown();
			}
		}) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			try (var durability=host.autoFlush(Duration.ofMillis(1))) {
				assertEquals("corrupt store",durability.failure().toCompletableFuture().get(10,TimeUnit.SECONDS).getMessage());
				assertTrue(retried.await(10,TimeUnit.SECONDS));
			}
		}
	}

	@Test void invalidIntervalDoesNotClaimTheHost() throws Exception {
		var host=LatticeHost.create();
		assertThrows(IllegalArgumentException.class,() -> host.autoFlush(Duration.ZERO));
		try (var resource=host.autoFlush(Duration.ofDays(1))) { }
	}

	@Test void interruptedOwnerStillDrainsTheWorkerBeforeReturningFromClose() throws Exception {
		var flushing=new CountDownLatch(1);
		var release=new CountDownLatch(1);
		var closing=new CountDownLatch(1);
		var attempts=new AtomicInteger();
		try (var store=new MemoryStore() {
			@Override public void flush() {
				attempts.incrementAndGet();
				flushing.countDown();
				try { assertTrue(release.await(10,TimeUnit.SECONDS)); }
				catch (InterruptedException e) { throw new AssertionError(e); }
			}
		}; var resource=LatticeHost.create(store).autoFlush(Duration.ofMillis(1))) {
			assertTrue(flushing.await(10,TimeUnit.SECONDS));
			var completed=new CompletableFuture<Boolean>();
			Thread.ofVirtual().start(() -> {
				Thread.currentThread().interrupt();
				closing.countDown();
				try {
					resource.close();
					completed.complete(Thread.currentThread().isInterrupted());
				} catch (Throwable e) { completed.completeExceptionally(e); }
			});
			try {
				assertTrue(closing.await(10,TimeUnit.SECONDS));
			} finally { release.countDown(); }
			assertTrue(completed.get(10,TimeUnit.SECONDS),"Preserve the owner's interrupt status");
			assertTrue(attempts.get()>=2,"Drain the active flush and perform the final barrier");
		}
	}
}
