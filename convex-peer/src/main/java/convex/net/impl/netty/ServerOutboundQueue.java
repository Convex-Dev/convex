package convex.net.impl.netty;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.message.Message;
import convex.core.util.ThreadUtils;
import convex.peer.Config;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;

/**
 * Server-wide outbound queue for replies to inbound connections.
 *
 * <p>Replies are queued in FIFO order and handed to Netty by a single writer
 * thread, which flushes each touched channel once per batch. The queue is a
 * burst absorber bounded by the total encoded bytes it holds: bytes are
 * released as soon as a message is handed to Netty, so a slow reader can never
 * pin the shared bound or delay other connections. Traffic to peer links, those
 * verified as a staked peer's own and those a lattice node trusts, is queued in a
 * lane that the writer drains first and that is exempt from the shared bound, so
 * consensus and lattice replies are never held up behind client results.</p>
 *
 * <p>Nothing waits to add a message: it is queued, or refused at once. The writer
 * is the only thread that waits, for work. What a connection has handed to Netty
 * but not yet written is bounded by an allowance: a small one for a client, a
 * large one for a verified peer, which is buffered for rather than cut off when it
 * lags. Over its allowance a connection's further replies are refused, and only
 * its own. Each connection also counts its backlog, the bytes queued for it or
 * handed to Netty and not yet written. From half the client allowance, a client's
 * requests stop being read until its backlog is written down to a quarter (see
 * {@link NettyInboundHandler}), so a client that sends faster than it reads is
 * slowed at its socket rather than losing results. A client reply that finds the
 * shared bound full is refused: the server is shedding load.</p>
 */
final class ServerOutboundQueue {

	static final Logger log = LoggerFactory.getLogger(ServerOutboundQueue.class);

	/** Maximum messages handed to Netty between flushes. */
	private static final int MAX_BATCH = 256;

	private record Entry(NettyServerConnection connection, Channel channel, Message message, int bytes,
			CompletableFuture<Void> barrier) {}

	private final long byteLimit;
	private final long connectionByteLimit;
	private final long peerConnectionByteLimit;

	/** Replies to peer links, drained first and exempt from the shared bound. Guarded by this. */
	private final ArrayDeque<Entry> priority = new ArrayDeque<>();
	/** Replies to everyone else, bounded by {@link #byteLimit}. Guarded by this. */
	private final ArrayDeque<Entry> ordinary = new ArrayDeque<>();
	/** Encoded bytes held in {@link #ordinary}. Guarded by this. */
	private long queuedBytes;

	private volatile boolean running = true;
	private final Thread writer;

	/**
	 * @param byteLimit Maximum encoded bytes held in the queue for connections other than peer links
	 * @param connectionByteLimit Bytes handed to Netty but unwritten beyond which a client connection's replies are refused
	 */
	ServerOutboundQueue(long byteLimit, long connectionByteLimit) {
		this(byteLimit, connectionByteLimit, Config.PEER_OUTBOUND_QUEUE_BYTE_LIMIT, true);
	}

	/** Test hook: a queue without a writer thread is drained explicitly via {@link #drainBatch()}. */
	ServerOutboundQueue(long byteLimit, long connectionByteLimit, boolean startWriter) {
		this(byteLimit, connectionByteLimit, Config.PEER_OUTBOUND_QUEUE_BYTE_LIMIT, startWriter);
	}

	/**
	 * @param peerConnectionByteLimit The same allowance for a peer link
	 */
	ServerOutboundQueue(long byteLimit, long connectionByteLimit, long peerConnectionByteLimit, boolean startWriter) {
		if (byteLimit < 1 || connectionByteLimit < 1 || peerConnectionByteLimit < 1) {
			throw new IllegalArgumentException("Byte limits must be positive");
		}
		this.byteLimit = byteLimit;
		this.connectionByteLimit = connectionByteLimit;
		this.peerConnectionByteLimit = peerConnectionByteLimit;
		this.writer = startWriter ? Thread.ofVirtual().name("Server outbound writer").start(this::drain) : null;
	}

	/**
	 * Queues a message for a connection, never waiting. The message's bytes count
	 * towards the connection's backlog until written or discarded.
	 *
	 * @return true if queued; false if the queue is closed, the shared bound is full, or the
	 *         connection already has more than its allowance handed to Netty and unwritten
	 */
	boolean offer(NettyServerConnection connection, Channel channel, Message message, int bytes) {
		if (bytes < 0 || connection.getPendingBytes() >= allowance(connection)) return false;
		Entry e = new Entry(connection, channel, message, bytes, null);
		synchronized (this) {
			if (!running) return false;
			if (isPeerLink(connection)) {
				priority.addLast(e);
			} else {
				if (queuedBytes + bytes > byteLimit) return false;
				queuedBytes += bytes;
				ordinary.addLast(e);
			}
			connection.addBacklog(bytes);
			notify(); // only the writer waits
		}
		return true;
	}

	/**
	 * Returns a future that completes once every message already queued for
	 * {@code connection} has been handed to Netty and written to {@code channel}.
	 * Never blocked by byte bounds or connection allowances; fails if the channel
	 * or queue closes before the write finishes.
	 */
	CompletableFuture<Void> flush(NettyServerConnection connection, Channel channel) {
		if (channel == null || !channel.isActive()) {
			return CompletableFuture.failedFuture(new IOException("Connection is closed"));
		}
		CompletableFuture<Void> barrier = new CompletableFuture<>();
		Entry e = new Entry(connection, channel, null, 0, barrier);
		synchronized (this) {
			if (!running) {
				return CompletableFuture.failedFuture(new IOException("Server outbound queue closed"));
			}
			// Priority drains before ordinary. If this connection was recently promoted to a
			// peer link while an earlier message is still in ordinary, place the barrier in
			// ordinary so both lanes drain ahead of it for this connection.
			if (isPeerLink(connection) && !hasQueuedEntries(ordinary, connection)) {
				priority.addLast(e);
			} else {
				ordinary.addLast(e);
			}
			notify(); // only the writer waits
		}
		return barrier;
	}

	private static boolean hasQueuedEntries(ArrayDeque<Entry> lane, NettyServerConnection connection) {
		for (Entry entry : lane) {
			if (entry.connection() == connection) return true;
		}
		return false;
	}

	/**
	 * Whether a connection's backlog is high enough that its requests should not be
	 * read: half the client allowance. A verified peer's reads are never paused for
	 * its replies, which it is buffered for instead.
	 */
	boolean isBacklogged(NettyServerConnection connection) {
		return !isPeerLink(connection) && connection.getBacklog() >= connectionByteLimit / 2;
	}

	/**
	 * Whether a connection is a peer link: verified by a consensus peer as a staked peer's
	 * own, or trusted by a lattice node, which trusts the connections it admits as routes.
	 */
	private static boolean isPeerLink(NettyServerConnection connection) {
		return connection.isVerified() || connection.isTrusted();
	}

	/**
	 * Releases bytes of a connection's backlog once written or discarded. Crossing
	 * down to a quarter of the client allowance lets a connection that stopped
	 * reading resume.
	 */
	private void release(NettyServerConnection connection, int bytes) {
		long after = connection.addBacklog(-bytes);
		long resume = connectionByteLimit / 4;
		if (after <= resume && after + bytes > resume) connection.backlogDrained();
	}

	private long allowance(NettyServerConnection connection) {
		return isPeerLink(connection) ? peerConnectionByteLimit : connectionByteLimit;
	}

	/** Encoded bytes currently held for connections other than peer links, not yet handed to Netty. */
	synchronized long getQueuedBytes() {
		return queuedBytes;
	}

	/** Next entry to hand over, peer lane first, or null if nothing is queued. */
	private synchronized Entry poll() {
		Entry e = priority.pollFirst();
		if (e != null) return e;
		e = ordinary.pollFirst();
		if (e != null) queuedBytes -= e.bytes();
		return e;
	}

	private synchronized Entry take() throws InterruptedException {
		while (priority.isEmpty() && ordinary.isEmpty()) {
			if (!running) return null;
			wait();
		}
		return poll();
	}

	private void drain() {
		try {
			while (running) {
				Entry e = take();
				if (e == null) break;
				drainBatch(e, MAX_BATCH);
			}
		} catch (InterruptedException ex) {
			// shutting down
		}
	}

	/** Test hook: hands queued messages to Netty up to one batch, then flushes. Returns the number handed over. */
	int drainBatch() {
		return drainBatch(MAX_BATCH);
	}

	/** Test hook: hands up to {@code max} queued messages to Netty, then flushes. */
	int drainBatch(int max) {
		Entry first = poll();
		return (first == null) ? 0 : drainBatch(first, max);
	}

	private int drainBatch(Entry first, int max) {
		LinkedHashSet<Channel> touched = new LinkedHashSet<>();
		Entry e = first;
		int n = 0;
		while (e != null) {
			write(e, touched);
			e = (++n < max) ? poll() : null;
		}
		for (Channel ch : touched) ch.flush();
		return n;
	}

	private void write(Entry e, LinkedHashSet<Channel> touched) {
		Channel ch = e.channel();
		NettyServerConnection conn = e.connection();
		CompletableFuture<Void> barrier = e.barrier();
		if (barrier != null) {
			if (touched.remove(ch)) ch.flush();
			if (!ch.isActive()) {
				barrier.completeExceptionally(new IOException("Connection is closed"));
				return;
			}
			ChannelFuture last = conn.getLastWrite();
			if (last == null) {
				barrier.complete(null);
			} else {
				last.addListener(f -> {
					if (f.isSuccess()) barrier.complete(null);
					else barrier.completeExceptionally(
						f.cause() != null ? f.cause() : new IOException("Write failed"));
				});
			}
			return;
		}
		int bytes = e.bytes();
		if (!ch.isActive()) {
			release(conn, bytes);
			return;
		}
		conn.addPendingBytes(bytes);
		try {
			ChannelFuture wf = ch.write(e.message());
			conn.setLastWrite(wf);
			wf.addListener(f -> {
				conn.addPendingBytes(-bytes);
				release(conn, bytes);
			});
			touched.add(ch);
		} catch (RuntimeException ex) {
			conn.addPendingBytes(-bytes);
			release(conn, bytes);
			log.warn("Failed to write server reply", ex);
		}
	}

	/**
	 * Stops the writer and waits for it, at most the internal timeout. Replies still
	 * queued are discarded: their channels are closed by now. Any queued flush barriers
	 * are failed so callers never wait on a stopped queue.
	 */
	void close() {
		ArrayList<CompletableFuture<Void>> pendingBarriers = null;
		synchronized (this) {
			running = false;
			pendingBarriers = drainBarriers(priority, pendingBarriers);
			pendingBarriers = drainBarriers(ordinary, pendingBarriers);
			notifyAll();
		}
		if (pendingBarriers != null) {
			IOException closed = new IOException("Server outbound queue closed");
			for (CompletableFuture<Void> barrier : pendingBarriers) {
				barrier.completeExceptionally(closed);
			}
		}
		if (writer == null) return;
		writer.interrupt();
		// Bounded: the writer only hands replies to Netty, which never waits, so this is prompt
		if (!ThreadUtils.joinUninterruptibly(writer, Duration.ofMillis(Config.DEFAULT_INTERNAL_TIMEOUT))
				&& (writer != Thread.currentThread())) {
			log.warn("Server outbound writer did not stop within {} ms", Config.DEFAULT_INTERNAL_TIMEOUT);
		}
	}

	private static ArrayList<CompletableFuture<Void>> drainBarriers(
			ArrayDeque<Entry> lane, ArrayList<CompletableFuture<Void>> out) {
		var it = lane.iterator();
		while (it.hasNext()) {
			Entry entry = it.next();
			if (entry.barrier() != null) {
				if (out == null) out = new ArrayList<>();
				out.add(entry.barrier());
				it.remove();
			}
		}
		return out;
	}
}
