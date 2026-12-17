package convex.net.impl.netty;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.Format;
import convex.core.message.Message;
import convex.core.message.MessageType;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;

/**
 * Replies to inbound connections pass through one shared queue bounded by the
 * bytes it holds. No send waits. A channel that stops draining pins only its own
 * small backlog allowance; peer links, verified by a consensus peer or trusted by a
 * lattice node, are served first and never wait behind client results.
 */
public class ServerOutboundQueueTest {

	/** Holds every write unfinished until {@link #complete()} is called, like a socket nobody reads. */
	static final class StuckHandler extends ChannelOutboundHandlerAdapter {
		final ArrayList<ChannelPromise> held = new ArrayList<>();
		@Override
		public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
			held.add(promise);
		}
		void complete() {
			for (ChannelPromise p : held) p.trySuccess();
			held.clear();
		}
	}

	private static Message message(int payloadBytes) {
		Blob b = Blobs.createRandom(payloadBytes);
		return Message.create(MessageType.DATA, b, b.getEncoding());
	}

	/** Bytes the queue accounts for a message: its encoded data, excluding the frame length prefix. */
	private static int size(Message m) {
		return (int) m.getMessageData().count();
	}

	private static NettyServerConnection connection(EmbeddedChannel ch, ServerOutboundQueue queue) {
		return new NettyServerConnection(ch, new NettyInboundHandler(m -> null, null), queue);
	}

	@Test
	public void testSharedBoundReleasedOnHandover() {
		Message m = message(600);
		int size = size(m);
		ServerOutboundQueue queue = new ServerOutboundQueue(size + size / 2, size * 10, false);
		EmbeddedChannel ch = new EmbeddedChannel(new NettyOutboundHandler());
		try {
			NettyServerConnection conn = connection(ch, queue);
			assertTrue(conn.trySendMessage(m));
			assertFalse(conn.trySendMessage(m), "second message exceeds the shared bound while the first is queued");
			assertEquals(size, queue.getQueuedBytes());

			assertEquals(1, queue.drainBatch());
			assertEquals(0, queue.getQueuedBytes(), "bytes leave the shared bound once handed to Netty");
			assertTrue(conn.trySendMessage(m));
			assertEquals(1, queue.drainBatch());

			// Both messages reached the channel in order, framed as [VLQ length][data]
			for (int i = 0; i < 2; i++) {
				ByteBuf head = ch.readOutbound();
				ByteBuf body = ch.readOutbound();
				assertEquals(Format.getVLQCountLength(size), head.readableBytes());
				byte[] bytes = new byte[body.readableBytes()];
				body.readBytes(bytes);
				assertEquals(m.getMessageData(), Blob.wrap(bytes));
				head.release();
				body.release();
			}
			assertEquals(0, conn.getPendingBytes(), "written bytes are no longer pending");
		} finally {
			queue.close();
			ch.finishAndReleaseAll();
		}
	}

	@Test
	public void testSendRefusedWhileSharedBoundFull() throws Exception {
		Message m = message(600);
		int size = size(m);
		ServerOutboundQueue queue = new ServerOutboundQueue(size + size / 2, size * 10, false);
		EmbeddedChannel ch = new EmbeddedChannel(new NettyOutboundHandler());
		try {
			NettyServerConnection conn = connection(ch, queue);
			assertTrue(conn.trySendMessage(m));

			// With the shared bound full, every form of send is refused at once
			assertFalse(conn.sendMessage(m));
			assertFalse(conn.returnMessage(m));
			assertEquals(size, conn.getBacklog(), "a refused reply adds nothing to the backlog");

			assertEquals(1, queue.drainBatch());
			assertTrue(conn.sendMessage(m), "accepted once the writer frees the shared bound");
			assertEquals(1, queue.drainBatch());

			// A message that can never fit is refused
			assertFalse(conn.sendMessage(message(size * 2)));
		} finally {
			queue.close();
			ch.finishAndReleaseAll();
		}
	}

	@Test
	public void testBacklogCountsQueuedReplies() {
		Message m = message(600);
		int size = size(m);
		// A client may have 4 replies handed to Netty and unwritten: reads pause from a backlog of 2
		ServerOutboundQueue queue = new ServerOutboundQueue(size * 10, 4 * size, false);
		EmbeddedChannel ch = new EmbeddedChannel(new NettyOutboundHandler());
		try {
			NettyServerConnection conn = connection(ch, queue);
			assertTrue(conn.trySendMessage(m));
			assertEquals(size, conn.getBacklog(), "a queued reply counts before the writer hands it over");
			assertFalse(conn.isBacklogged());
			assertTrue(conn.trySendMessage(m));
			assertTrue(conn.isBacklogged());

			// The allowance bounds what is handed to Netty: a burst beyond it waits in the shared queue
			for (int i = 0; i < 4; i++) assertTrue(conn.trySendMessage(m));
			assertEquals(6 * size, conn.getBacklog());
			assertEquals(0, conn.getPendingBytes());

			// Replies for a channel that closes before hand-over leave the backlog too
			ch.close().syncUninterruptibly();
			assertEquals(6, queue.drainBatch());
			assertEquals(0, conn.getBacklog());
			assertFalse(conn.isBacklogged());
		} finally {
			queue.close();
			ch.finishAndReleaseAll();
		}
	}

	@Test
	public void testStuckChannelPinsOnlyItsOwnAllowance() throws Exception {
		Message m = message(600);
		int size = size(m);
		ServerOutboundQueue queue = new ServerOutboundQueue(size * 10, size + size / 2, false);
		StuckHandler stuck = new StuckHandler();
		EmbeddedChannel slow = new EmbeddedChannel(stuck);
		EmbeddedChannel other = new EmbeddedChannel(new NettyOutboundHandler());
		try {
			NettyServerConnection slowConn = connection(slow, queue);
			NettyServerConnection otherConn = connection(other, queue);

			// Two replies for the stuck reader are handed to Netty but never written
			assertTrue(slowConn.trySendMessage(m));
			assertTrue(slowConn.trySendMessage(m));
			assertEquals(2, queue.drainBatch());
			assertEquals(0, queue.getQueuedBytes(), "the shared queue holds nothing for the stuck reader");
			assertEquals(2 * size, slowConn.getPendingBytes());

			assertFalse(slowConn.trySendMessage(m), "over its cap, the stuck reader's further replies are refused");
			assertFalse(slowConn.sendMessage(m));
			assertTrue(otherConn.trySendMessage(m), "other connections are unaffected");
			assertEquals(1, queue.drainBatch());
			assertEquals(0, otherConn.getPendingBytes());

			stuck.complete();
			assertEquals(0, slowConn.getPendingBytes(), "pending bytes are released once the writes complete");
			assertTrue(slowConn.trySendMessage(m));
		} finally {
			queue.close();
			slow.finishAndReleaseAll();
			other.finishAndReleaseAll();
		}
	}

	@Test
	public void testVerifiedPeerHasItsOwnLargerAllowance() {
		Message m = message(600);
		int size = size(m);
		// A client may have 1.5 replies pending; a verified peer 3.5
		ServerOutboundQueue queue = new ServerOutboundQueue(size * 10, size + size / 2, 3 * size + size / 2, false);
		StuckHandler stuck = new StuckHandler();
		EmbeddedChannel slow = new EmbeddedChannel(stuck);
		try {
			NettyServerConnection conn = connection(slow, queue);
			conn.setVerifiedKey(AKeyPair.generate().getAccountKey());
			for (int i = 0; i < 4; i++) {
				assertTrue(conn.trySendMessage(m), "reply " + i + " is within the peer allowance");
				assertEquals(1, queue.drainBatch());
			}
			assertEquals(4 * size, conn.getPendingBytes());
			assertFalse(conn.isBacklogged(), "a verified peer's reads never pause for its replies");
			assertFalse(conn.trySendMessage(m), "over the peer allowance, further replies are refused");

			stuck.complete();
			assertEquals(0, conn.getPendingBytes());
			assertTrue(conn.trySendMessage(m));
		} finally {
			queue.close();
			slow.finishAndReleaseAll();
		}
	}

	@Test
	public void testTrustedRouteServedFirstAndNeverWaits() throws Exception {
		Message m = message(600);
		int size = size(m);
		ServerOutboundQueue queue = new ServerOutboundQueue(size + size / 2, size * 10, false);
		EmbeddedChannel client = new EmbeddedChannel(new NettyOutboundHandler());
		EmbeddedChannel peer = new EmbeddedChannel(new NettyOutboundHandler());
		try {
			NettyServerConnection clientConn = connection(client, queue);
			NettyServerConnection peerConn = connection(peer, queue);
			// As a lattice node trusts a connection it admits as a route
			peerConn.setTrustedKey(AKeyPair.createSeeded(7).getAccountKey());

			assertTrue(clientConn.trySendMessage(m));
			assertFalse(clientConn.trySendMessage(m), "shared bound is full");
			assertTrue(peerConn.trySendMessage(m), "a trusted route is exempt from the shared bound");
			assertTrue(peerConn.sendMessage(m), "and never waits for it");

			// The writer hands the trusted route's replies over before the client's
			assertEquals(1, queue.drainBatch(1));
			assertTrue(peer.outboundMessages().size() > 0);
			assertEquals(0, client.outboundMessages().size());
			assertEquals(2, queue.drainBatch());
			assertTrue(client.outboundMessages().size() > 0);
		} finally {
			queue.close();
			client.finishAndReleaseAll();
			peer.finishAndReleaseAll();
		}
	}

	/** Closing stops the writer and returns once it has ended, though it was handing a reply to Netty. */
	@Test
	public void testCloseWaitsForTheWriter() throws Exception {
		Message m = message(100);
		Thread closer = Thread.currentThread();
		CountDownLatch writing = new CountDownLatch(1);
		AtomicBoolean closing = new AtomicBoolean();
		AtomicBoolean closeReturned = new AtomicBoolean();
		AtomicBoolean written = new AtomicBoolean();
		ServerOutboundQueue queue = new ServerOutboundQueue(1 << 20, 1 << 20, true);
		EmbeddedChannel ch = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
			@Override
			public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
				writing.countDown();
				// Held until the close waits, so a close that does not wait finds the write unfinished
				while (!(closing.get() && closer.getState() == Thread.State.TIMED_WAITING) && !closeReturned.get()) {
					Thread.onSpinWait();
				}
				written.set(true);
				promise.trySuccess();
			}
		});
		try {
			NettyServerConnection conn = connection(ch, queue);
			assertTrue(conn.trySendMessage(m));
			assertTrue(writing.await(5, TimeUnit.SECONDS));
			closing.set(true);
			queue.close();
			boolean waited = written.get();
			closeReturned.set(true);
			assertTrue(waited, "the writer finished before close returned");
		} finally {
			closeReturned.set(true);
			queue.close();
			ch.finishAndReleaseAll();
		}
	}

	@Test
	public void testClosedChannelRefused() {
		Message m = message(100);
		ServerOutboundQueue queue = new ServerOutboundQueue(1 << 20, 1 << 20, false);
		EmbeddedChannel ch = new EmbeddedChannel(new NettyOutboundHandler());
		try {
			NettyServerConnection conn = connection(ch, queue);
			ch.close().syncUninterruptibly();
			assertFalse(conn.trySendMessage(m));
			assertThrows(ClosedChannelException.class, () -> conn.sendMessage(m));
			assertEquals(0, queue.getQueuedBytes());
		} finally {
			queue.close();
			ch.finishAndReleaseAll();
		}
	}

	@Test
	public void testFlushOutboundCompletesOnceQueuedWritesFinish() throws Exception {
		Message m = message(600);
		int size = size(m);
		ServerOutboundQueue queue = new ServerOutboundQueue(size * 10, size, false);
		StuckHandler stuck = new StuckHandler();
		EmbeddedChannel ch = new EmbeddedChannel(stuck);
		try {
			NettyServerConnection conn = connection(ch, queue);
			// Nothing written yet: completes as soon as the barrier runs
			CompletableFuture<Void> emptyFlush = conn.flushOutbound();
			assertFalse(emptyFlush.isDone());
			assertEquals(1, queue.drainBatch());
			emptyFlush.get(5, TimeUnit.SECONDS);

			// Queue a message and a flush barrier; barrier waits until Netty completes the write
			assertTrue(conn.trySendMessage(m));
			CompletableFuture<Void> written = conn.flushOutbound();
			assertFalse(written.isDone());
			assertEquals(2, queue.drainBatch());
			assertEquals(size, conn.getPendingBytes());
			assertFalse(written.isDone(), "write promise is still held by Netty");

			// Flush is never blocked by the connection's pending-byte allowance
			assertFalse(conn.trySendMessage(m), "at allowance, further sends are refused");
			CompletableFuture<Void> secondFlush = conn.flushOutbound();
			assertEquals(1, queue.drainBatch());
			assertFalse(secondFlush.isDone());

			stuck.complete();
			written.get(5, TimeUnit.SECONDS);
			secondFlush.get(5, TimeUnit.SECONDS);
		} finally {
			queue.close();
			ch.finishAndReleaseAll();
		}
	}

	@Test
	public void testFlushOutboundRespectsLanePromotion() throws Exception {
		Message m = message(300);
		int size = size(m);
		ServerOutboundQueue queue = new ServerOutboundQueue(size * 10, size * 10, false);
		StuckHandler stuck = new StuckHandler();
		EmbeddedChannel ch = new EmbeddedChannel(stuck);
		try {
			NettyServerConnection conn = connection(ch, queue);
			// First message queued in ordinary lane before trust upgrade
			assertTrue(conn.trySendMessage(m));
			conn.setTrustedKey(AKeyPair.createSeeded(787).getAccountKey());
			// Second message queued in priority lane after trust upgrade
			assertTrue(conn.trySendMessage(m));
			CompletableFuture<Void> written = conn.flushOutbound();

			// Drain priority message alone: ordinary message is still queued ahead of the barrier
			assertEquals(1, queue.drainBatch(1));
			stuck.complete();
			assertFalse(written.isDone(), "barrier waits for earlier ordinary-lane message too");

			// Drain ordinary message and barrier, then finish the Netty write
			assertEquals(2, queue.drainBatch());
			assertFalse(written.isDone());
			stuck.complete();
			written.get(5, TimeUnit.SECONDS);
		} finally {
			queue.close();
			ch.finishAndReleaseAll();
		}
	}

	@Test
	public void testFlushOutboundFailsOnClosedChannelAndClosedQueue() {
		ServerOutboundQueue queue = new ServerOutboundQueue(1 << 20, 1 << 20, false);
		EmbeddedChannel ch = new EmbeddedChannel(new NettyOutboundHandler());
		EmbeddedChannel closedCh = new EmbeddedChannel(new NettyOutboundHandler());
		try {
			NettyServerConnection conn = connection(ch, queue);
			NettyServerConnection closedConn = connection(closedCh, queue);
			closedCh.close().syncUninterruptibly();

			ExecutionException closedFailure = assertThrows(ExecutionException.class,
				() -> closedConn.flushOutbound().get(5, TimeUnit.SECONDS));
			assertInstanceOf(IOException.class, closedFailure.getCause());

			// A barrier still queued when the queue closes must fail rather than hang
			CompletableFuture<Void> pending = conn.flushOutbound();
			assertFalse(pending.isDone());
			queue.close();
			ExecutionException queueClosed = assertThrows(ExecutionException.class,
				() -> pending.get(5, TimeUnit.SECONDS));
			assertInstanceOf(IOException.class, queueClosed.getCause());

			// Flushing after queue close fails immediately
			ExecutionException afterClose = assertThrows(ExecutionException.class,
				() -> conn.flushOutbound().get(5, TimeUnit.SECONDS));
			assertInstanceOf(IOException.class, afterClose.getCause());
		} finally {
			queue.close();
			ch.finishAndReleaseAll();
			closedCh.finishAndReleaseAll();
		}
	}
}
