package convex.node;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.Result;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.ASet;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.BadFormatException;
import convex.core.message.AConnection;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.message.MessageType;
import convex.core.store.MemoryStore;
import convex.lattice.generic.MaxLattice;
import convex.lattice.generic.SetLattice;

/**
 * Deterministic tests for per-connection fair scheduling, bounded allowances,
 * internal acquisition lane priority, disconnect eviction, and metrics (#605).
 */
class FairInboundQueueTest {

	private static final class StubConnection extends AConnection {
		volatile boolean closed;
		final AtomicInteger sendAttempts = new AtomicInteger();
		final List<Message> sent = new ArrayList<>();
		final CompletableFuture<Message> firstResult = new CompletableFuture<>();

		@Override public void setMaxMessageLength(int limit) {}
		@Override public boolean sendMessage(Message message) {
			sendAttempts.incrementAndGet();
			if (closed) return false;
			synchronized (sent) { sent.add(message); }
			firstResult.complete(message);
			return true;
		}
		@Override public boolean trySendMessage(Message message) { return sendMessage(message); }
		@Override public InetSocketAddress getRemoteAddress() { return null; }
		@Override public boolean isClosed() { return closed; }
		@Override public void close() { closed = true; }
		@Override public long getReceivedCount() { return 0; }
	}

	private static Message ping(long id, AConnection conn) {
		return Message.createPing(id).withConnection(conn);
	}

	private static Message sized(int payloadBytes, AConnection conn) {
		Blob raw = Blob.wrap(new byte[payloadBytes]);
		return Message.create(MessageType.DATA, null, raw).withConnection(conn);
	}

	private static Message latticeValue(long id, long value, AConnection conn) {
		AVector<?> payload = Vectors.create(MessageTag.LATTICE_VALUE,
			CVMLong.create(id), Vectors.empty(), CVMLong.create(value));
		return Message.create(MessageType.LATTICE_VALUE, payload).withConnection(conn);
	}

	@Test void roundRobinPreservesPerConnectionOrder() {
		FairInboundQueue q = new FairInboundQueue(32, 1 << 20);
		StubConnection a = new StubConnection();
		StubConnection b = new StubConnection();

		for (int i = 1; i <= 4; i++) assertTrue(q.offer(ping(i, a)));
		for (int i = 101; i <= 104; i++) assertTrue(q.offer(ping(i, b)));

		List<Long> order = new ArrayList<>();
		Message m;
		while ((m = q.poll()) != null) {
			order.add(((CVMLong) m.getRequestID()).longValue());
		}
		assertEquals(List.of(1L, 101L, 2L, 102L, 3L, 103L, 4L, 104L), order);
		assertEquals(0, q.getQueuedMessages());
		assertEquals(0L, q.getQueuedBytes());
	}

	@Test void oversizedFramesRepayByteDeficitAgainstSmallPeers() {
		FairInboundQueue q = new FairInboundQueue(32, 4 << 20);
		StubConnection big = new StubConnection();
		StubConnection small = new StubConnection();

		// 3 x 256 KiB frames (each 4x BYTE_QUANTUM) vs 6 small pings
		for (int i = 0; i < 3; i++) assertTrue(q.offer(sized(256 * 1024, big)));
		for (int i = 1; i <= 6; i++) assertTrue(q.offer(ping(i, small)));

		List<AConnection> drained = new ArrayList<>();
		Message m;
		while ((m = q.poll()) != null) drained.add(m.getConnection());

		// After big's first 256 KiB frame, small must get multiple turns before big's second frame
		int firstBig = drained.indexOf(big);
		int secondBig = drained.indexOf(big) + 1 + drained.subList(firstBig + 1, drained.size()).indexOf(big);
		long smallsBetween = drained.subList(firstBig + 1, secondBig).stream().filter(c -> c == small).count();
		assertTrue(smallsBetween >= 3, "small peer should receive multiple turns while big repays byte deficit: " + drained);
		assertEquals(0, q.getQueuedMessages());
		assertEquals(0L, q.getQueuedBytes());
	}

	@Test void perConnectionAllowanceLeavesRoomForOtherConnections() {
		// Global: 16 msgs / 16 KiB -> untrusted: 4 msgs / 4 KiB, trusted: 8 msgs / 8 KiB
		FairInboundQueue q = new FairInboundQueue(16, 16 * 1024);
		StubConnection noisy = new StubConnection();
		StubConnection quiet = new StubConnection();
		StubConnection trusted = new StubConnection();
		trusted.setTrustedKey(AKeyPair.createSeeded(6051).getAccountKey());

		// Untrusted noisy peer hits its 4-message allowance and is backpressured
		for (int i = 0; i < 4; i++) assertTrue(q.offer(ping(i, noisy)));
		assertFalse(q.offer(ping(99, noisy)), "noisy peer capped at untrusted allowance");
		assertEquals(1L, q.getConnectionStats(noisy).backpressured());
		assertEquals(4, q.getConnectionStats(noisy).maxObservedMessages());

		// Well-behaved peer still admits cleanly
		assertTrue(q.offer(ping(1, quiet)));
		assertEquals(0L, q.getConnectionStats(quiet).backpressured());

		// Trusted peer gets larger share (8 messages), still bounded
		for (int i = 0; i < 8; i++) assertTrue(q.offer(ping(i, trusted)));
		assertFalse(q.offer(ping(99, trusted)), "trusted peer is still bounded");
		assertEquals(13, q.getQueuedMessages());
		assertEquals(13, q.getQueueStats().maxObservedMessages());
		assertEquals(2L, q.getQueueStats().backpressured());
	}

	@Test void singleLegalLargeFrameFitsEmptySubqueueThenBackpressures() {
		FairInboundQueue q = new FairInboundQueue(8, 10_000);
		StubConnection conn = new StubConnection();
		// Single 6 KB frame exceeds 25% share (2500 B) but fits empty subqueue & global 10 KB cap
		Message large = sized(6_000, conn);
		assertTrue(q.offer(large));
		assertFalse(q.offer(ping(1, conn)), "second frame refused while subqueue exceeds byte allowance");
		assertSame(large, q.poll());
		assertEquals(0L, q.getQueuedBytes());
		assertTrue(q.offer(ping(2, conn)));
	}

	@Test void internalLaneNeverBlockedByFullBulkQueueAndDrainsFirst() {
		FairInboundQueue q = new FairInboundQueue(4, 16 * 1024);
		StubConnection a = new StubConnection();
		StubConnection b = new StubConnection();
		StubConnection c = new StubConnection();
		StubConnection d = new StubConnection();
		// Fill global bulk capacity completely (4 of 4 messages)
		assertTrue(q.offer(ping(1, a)));
		assertTrue(q.offer(ping(2, b)));
		assertTrue(q.offer(ping(3, c)));
		assertTrue(q.offer(ping(4, d)));
		assertFalse(q.offer(ping(5, a)));

		Message acquired = ping(999, a);
		assertTrue(q.offerInternal(acquired), "internal acquisition completion bypasses full bulk queue");
		assertSame(acquired, q.poll(), "internal lane drains ahead of bulk messages");
	}

	@Test void faultEvictsQueuedMessagesAndWakesBlockedProducers() throws Exception {
		FairInboundQueue q = new FairInboundQueue(4, 16 * 1024);
		StubConnection a = new StubConnection();
		StubConnection b = new StubConnection();
		StubConnection c = new StubConnection();
		StubConnection d = new StubConnection();
		StubConnection waiter = new StubConnection();

		// Fill global queue across 4 connections
		assertTrue(q.offer(ping(1, a)));
		assertTrue(q.offer(ping(2, b)));
		assertTrue(q.offer(ping(3, c)));
		assertTrue(q.offer(ping(4, d)));

		// Waiter blocks on global capacity
		CompletableFuture<Boolean> offered = CompletableFuture.supplyAsync(() -> {
			try {
				return q.offer(ping(5, waiter), 5, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				return false;
			}
		});

		// A fault releases its reservation immediately and unblocks the waiter
		a.close();
		assertEquals(1, q.removeConnection(a));
		assertTrue(offered.get(5, TimeUnit.SECONDS));
		assertFalse(q.offer(ping(6, a)), "closed connection cannot re-enter queue");

		// Drain remaining: a's message is gone, bytes return to exact zero
		List<AConnection> drained = new ArrayList<>();
		Message m;
		while ((m = q.poll()) != null) drained.add(m.getConnection());
		assertFalse(drained.contains(a));
		assertTrue(drained.contains(waiter));
		assertEquals(0, q.getQueuedMessages());
		assertEquals(0L, q.getQueuedBytes());
	}

	@Test void concurrentOffersAndDisconnectsPreserveZeroByteLeakInvariant() throws Exception {
		FairInboundQueue q = new FairInboundQueue(64, 256 * 1024);
		int workers = 4;
		CountDownLatch done = new CountDownLatch(workers);
		AtomicBoolean failed = new AtomicBoolean();

		Thread consumer = Thread.ofVirtual().start(() -> {
			try {
				while (done.getCount() > 0 || !q.isEmpty()) {
					q.poll(5, TimeUnit.MILLISECONDS);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});

		for (int w = 0; w < workers; w++) {
			final int id = w;
			Thread.ofVirtual().start(() -> {
				try {
					StubConnection conn = new StubConnection();
					for (int i = 0; i < 40; i++) {
						q.offer(ping(id * 100L + i, conn));
						if (i == 20 && id % 2 == 0) {
							conn.close();
							q.removeConnection(conn);
							break;
						}
					}
					conn.close();
					q.removeConnection(conn);
				} catch (Throwable t) {
					failed.set(true);
				} finally {
					done.countDown();
				}
			});
		}

		assertTrue(done.await(10, TimeUnit.SECONDS));
		consumer.join(5_000);
		assertFalse(failed.get());
		assertEquals(0, q.getQueuedMessages());
		assertEquals(0L, q.getQueuedBytes());
	}

	/** Hold the dispatcher in decode while the test admits more frames. */
	private static Message gate(CountDownLatch gateEntered,CountDownLatch gateRelease) {
		AVector<?> gatePayload = Vectors.create(MessageTag.PING, CVMLong.ONE);
		return new Message(MessageType.PING, gatePayload, gatePayload.getEncoding(), new StubConnection()) {
			@Override
			public <T extends convex.core.data.ACell> T getPayload(convex.core.store.AStore store)
					throws BadFormatException {
				gateEntered.countDown();
				try {
					gateRelease.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				return super.getPayload(store);
			}
		};
	}

	@Test void disconnectDrainsAnAdmittedDeltaInOrderWithinTheOriginalBudget() throws Exception {
		var entered=new CountDownLatch(1);
		var release=new CountDownLatch(1);
		var merged=new CompletableFuture<ACell>();
		try (var store=new MemoryStore();
				var host=RelayHost.open(SetLattice.<ACell>create(),store);
				var server=new NodeServer<ASet<ACell>>(host,NodeConfig.port(-1))) {
			var group=new LatticePropagator(store,LatticePropagatorConfig.create());
			server.addPropagator(group);
			server.launch();
			var source=new StubConnection();
			source.setTrustedKey(AKeyPair.createSeeded(6052).getAccountKey());
			var handler=group.accept(source);
			var item=Blobs.createRandom(new Random(605),512);
			var value=Sets.of(item);
			var data=Message.createDataMessage(List.of(item),4096).getMessageData();
			var root=Vectors.create(MessageTag.LATTICE_VALUE,Vectors.empty(),value).getEncoding();
			group.setInboundLatticeListener((conn,g,path,v,changed) -> merged.complete(v));
			try {
				assertNull(group.deliverIncomingMessage(gate(entered,release)));
				assertTrue(entered.await(5,TimeUnit.SECONDS));
				assertNull(handler.handle(Message.create(source,data)));
				assertNull(handler.handle(Message.create(source,Message.createPing(7L).getMessageData())));
				assertNull(handler.handle(Message.create(source,root)));
				long bytes=group.getInboundQueueStats().queuedBytes();
				source.close();
				handler.close();
				assertEquals(bytes,group.getInboundQueueStats().queuedBytes());
				assertFalse(group.ownsInboundConnection(source));
			} finally {
				release.countDown();
			}
			assertEquals(value,merged.get(5,TimeUnit.SECONDS));
			assertEquals(value,host.cursor().get());
			assertEquals(0,source.sendAttempts.get(),"No ping reply or acquisition after disconnect");
			assertEquals(0,group.getInboundQueueStats().queuedBytes());
			assertEquals(0,group.getInboundQueueStats().queuedMessages());
			assertEquals(0,group.getInboundConnectionStats(source).messagesReceived());
		}
	}

	@Test void endpointServesQuietPeerAheadOfNoisyPeerBacklog() throws Exception {
		MaxLattice lattice = MaxLattice.create();
		CountDownLatch gateEntered = new CountDownLatch(1);
		CountDownLatch gateRelease = new CountDownLatch(1);
		Message gate=gate(gateEntered,gateRelease);

		try (MemoryStore store = new MemoryStore();
				var host = RelayHost.open(lattice, store);
				var server = new NodeServer<AInteger>(host, NodeConfig.port(-1))) {
			LatticePropagatorConfig cfg = LatticePropagatorConfig.create(Maps.of(
				LatticePropagatorConfig.INBOUND_QUEUE_SIZE, CVMLong.create(32)));
			LatticePropagator group = new LatticePropagator(store, cfg);
			server.addPropagator(group);
			server.launch();

			StubConnection noisy = new StubConnection();
			StubConnection quiet = new StubConnection();
			group.attachInboundConnection(noisy);
			group.attachInboundConnection(quiet);

			// Track how many noisy merges ran before quiet's update landed
			AtomicInteger noisyMergesBeforeQuiet = new AtomicInteger(-1);
			AtomicInteger noisyAccepted = new AtomicInteger();
			CompletableFuture<Void> quietMerged = new CompletableFuture<>();
			group.setInboundLatticeListener((conn, g, path, value, changed) -> {
				if (conn == noisy) {
					noisyAccepted.incrementAndGet();
				} else if (conn == quiet) {
					noisyMergesBeforeQuiet.compareAndSet(-1, noisyAccepted.get());
					quietMerged.complete(null);
				}
			});

			try {
				// Hold the single inbound dispatcher thread
				assertNull(group.deliverIncomingMessage(gate));
				assertTrue(gateEntered.await(5, TimeUnit.SECONDS));

				// Noisy fills its entire 8-message allowance (32 / 4 = 8); 9th triggers backpressure
				for (int i = 1; i <= 8; i++) {
					assertNull(group.deliverIncomingMessage(latticeValue(i, i, noisy)));
				}
				assertNotNull(group.deliverIncomingMessage(latticeValue(9, 9, noisy)),
					"noisy connection hits per-connection allowance");

				// Quiet submits a PING and an admissible lattice value — both admitted with zero backpressure
				assertNull(group.deliverIncomingMessage(ping(100, quiet)));
				assertNull(group.deliverIncomingMessage(latticeValue(101, 500, quiet)));
			} finally {
				gateRelease.countDown();
			}

			// Quiet's PING and lattice update finish promptly
			Message pingReply = quiet.firstResult.get(5, TimeUnit.SECONDS);
			assertFalse(pingReply.toResult().isError());
			quietMerged.get(5, TimeUnit.SECONDS);

			// Deterministic fairness bound: quiet's 2nd message ran after at most 2 noisy merges, not all 8!
			assertTrue(noisyMergesBeforeQuiet.get() >= 0 && noisyMergesBeforeQuiet.get() <= 2,
				"quiet update should complete within bounded dispatches, noisy ran: " + noisyMergesBeforeQuiet.get());

			// Verify per-connection and queue observability
			var queueStats = group.getInboundQueueStats();
			assertTrue(queueStats.maxObservedMessages() >= 10);
			assertEquals(1L, queueStats.backpressured());

			var noisyStats = group.getInboundConnectionStats(noisy);
			assertEquals(1L, noisyStats.backpressured());
			assertEquals(8, noisyStats.maxObservedMessages());

			var quietStats = group.getInboundConnectionStats(quiet);
			assertEquals(0L, quietStats.backpressured());
			assertEquals(2, quietStats.maxObservedMessages());
			assertEquals(1L, quietStats.mergesAccepted());
		}
	}
}
