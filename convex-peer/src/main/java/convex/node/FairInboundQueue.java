package convex.node;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import convex.core.message.AConnection;
import convex.core.message.Message;

/**
 * Bounded per-connection fair inbound queue for one {@link LatticeProtocolEndpoint}.
 *
 * <p>Enforces hard global message and encoded-byte limits across the group while
 * capping each connection to a bounded share so no single peer can occupy the
 * entire queue ahead of others. Connections with queued messages are served in
 * round-robin order (at most one message per turn) with byte-deficit repayment
 * for oversized frames, preserving strict FIFO order within each connection.</p>
 *
 * <p>When only one connection is active (the common uncontended case), polling
 * takes an O(1) fast path without ring rotation or deficit arithmetic, and neither
 * {@link #offer} nor {@link #poll} allocates per message. Internal acquisition
 * completions use a separately bounded lane drained first so bulk traffic on a
 * connection cannot deadlock its own in-flight acquisitions.</p>
 */
final class FairInboundQueue {

	/** Byte quantum per round for deficit repayment on oversized frames. */
	static final long BYTE_QUANTUM = 64L * 1024L;

	private final int maxMessages;
	private final long maxBytes;
	private final int untrustedConnMessages;
	private final int trustedConnMessages;
	private final long untrustedConnBytes;
	private final long trustedConnBytes;

	private final IdentityHashMap<AConnection, ConnectionQueue> connections = new IdentityHashMap<>();
	/** Subqueue for connection-less messages (e.g. deterministic unit tests). */
	private final ConnectionQueue anonymousQueue = new ConnectionQueue(null);
	/** Active non-empty connection subqueues in round-robin order. */
	private final ArrayDeque<ConnectionQueue> activeRing = new ArrayDeque<>();
	/** Separately bounded lane for internal acquisition completions/failures. */
	private final ArrayDeque<Message> internalLane = new ArrayDeque<>();

	private int queuedMessages;
	private long queuedBytes;
	private int maxObservedMessages;
	private long maxObservedBytes;
	private long totalBackpressured;

	private int waitingConsumer;
	private int waitingProducers;
	private boolean closed;

	FairInboundQueue(int maxMessages, long maxBytes) {
		if (maxMessages < 1) throw new IllegalArgumentException("Message limit must be positive");
		if (maxBytes < 1) throw new IllegalArgumentException("Byte limit must be positive");
		this.maxMessages = maxMessages;
		this.maxBytes = maxBytes;
		this.untrustedConnMessages = Math.max(1, maxMessages / 4);
		this.trustedConnMessages = Math.max(1, maxMessages / 2);
		this.untrustedConnBytes = Math.max(1L, maxBytes / 4);
		this.trustedConnBytes = Math.max(1L, maxBytes / 2);
	}

	/**
	 * Non-blocking admission of an inbound message. Returns {@code false} when the
	 * queue is closed, the connection is closed, the connection's allowance is full,
	 * or the global message/byte limit would be exceeded.
	 */
	synchronized boolean offer(Message message) {
		long bytes = messageBytes(message);
		if (closed) return false;
		AConnection conn = message.getConnection();
		if (conn != null && conn.isClosed()) return false;
		ConnectionQueue cq = queueFor(conn);
		if (!canOffer(cq, conn, bytes)) {
			cq.backpressured++;
			totalBackpressured++;
			return false;
		}
		enqueue(cq, message, bytes);
		return true;
	}

	/**
	 * Blocking admission used by per-channel backpressure retry threads.
	 * Waits until space opens for this connection (and globally), the timeout
	 * elapses, the queue closes, or the connection closes.
	 */
	synchronized boolean offer(Message message, long timeout, TimeUnit unit)
			throws InterruptedException {
		long bytes = messageBytes(message);
		if (bytes > maxBytes) return false;
		AConnection conn = message.getConnection();
		if (conn != null && conn.isClosed()) return false;
		long remaining = unit.toNanos(timeout);
		long deadline = System.nanoTime() + remaining;
		ConnectionQueue cq = queueFor(conn);
		if (closed) return false;
		while (!canOffer(cq, conn, bytes)) {
			if (closed || cq.removed || (conn != null && conn.isClosed()) || remaining <= 0) {
				return false;
			}
			waitingProducers++;
			try {
				TimeUnit.NANOSECONDS.timedWait(this, remaining);
			} finally {
				waitingProducers--;
			}
			if (closed || cq.removed || (conn != null && conn.isClosed())) return false;
			remaining = deadline - System.nanoTime();
		}
		enqueue(cq, message, bytes);
		return true;
	}

	/**
	 * Enqueues an internal acquisition completion or failure into the reserved
	 * completion lane (already bounded by the endpoint's acquisition permits).
	 * Never blocked by bulk traffic in connection subqueues.
	 */
	synchronized boolean offerInternal(Message message) {
		if (message == null) throw new NullPointerException("Message");
		if (closed || (message.getConnection()!=null && message.getConnection().isClosed())) return false;
		internalLane.addLast(message);
		if (waitingConsumer > 0) notifyAll();
		return true;
	}

	/** Polls the next message without waiting, or {@code null} if empty. */
	synchronized Message poll() {
		return pollNext();
	}

	/** Polls the next message, waiting up to the timeout unless closed. */
	synchronized Message poll(long timeout, TimeUnit unit) throws InterruptedException {
		long remaining = unit.toNanos(timeout);
		long deadline = System.nanoTime() + remaining;
		while (internalLane.isEmpty() && activeRing.isEmpty()) {
			if (closed || remaining <= 0) return null;
			waitingConsumer++;
			try {
				TimeUnit.NANOSECONDS.timedWait(this, remaining);
			} finally {
				waitingConsumer--;
			}
			remaining = deadline - System.nanoTime();
		}
		return pollNext();
	}

	/** Removes a specific message (used for the shutdown admission race check). */
	synchronized boolean remove(Message message) {
		if (message == null) return false;
		if (internalLane.removeFirstOccurrence(message)) return true;
		AConnection conn = message.getConnection();
		ConnectionQueue cq = (conn == null) ? anonymousQueue : connections.get(conn);
		if (cq == null || !cq.messages.removeFirstOccurrence(message)) return false;
		long bytes = messageBytes(message);
		cq.bytes -= bytes;
		queuedMessages--;
		queuedBytes -= bytes;
		if (cq.messages.isEmpty() && cq.inRing) {
			activeRing.remove(cq);
			cq.inRing = false;
			cq.credit = 0;
		}
		if (waitingProducers > 0) notifyAll();
		return true;
	}

	/**
	 * Detach a closed socket from admission. Its already accepted frames stay in
	 * the ring, in order and charged to the same limits until polled. Only the
	 * dispatcher can tell a final delta from a request without decoding on I/O.
	 */
	synchronized void disconnect(AConnection connection) {
		ConnectionQueue cq=connections.remove(connection);
		if (cq==null) return;
		cq.removed=true;
		if (waitingProducers>0) notifyAll();
	}

	/**
	 * Evict all work immediately for a faulting or revoked connection.
	 *
	 * @return number of queued messages evicted
	 */
	synchronized int removeConnection(AConnection connection) {
		if (connection == null) return 0;
		int evicted = 0;
		if (!internalLane.isEmpty()) {
			var it = internalLane.iterator();
			while (it.hasNext()) {
				if (it.next().getConnection() == connection) {
					it.remove();
					evicted++;
				}
			}
		}
		ConnectionQueue cq = connections.get(connection);
		if (cq != null) {
			disconnect(connection);
			int dropped = cq.messages.size();
			if (dropped > 0) {
				evicted += dropped;
				queuedMessages -= dropped;
				queuedBytes -= cq.bytes;
				cq.messages.clear();
				cq.bytes = 0;
			}
			if (cq.inRing) {
				activeRing.remove(cq);
				cq.inRing = false;
			}
			cq.credit = 0;
		}
		return evicted;
	}

	/** Snapshot of tracked physical connections for periodic closed-connection sweeps. */
	synchronized Set<AConnection> trackedConnections() {
		return new HashSet<>(connections.keySet());
	}

	synchronized boolean isEmpty() {
		return internalLane.isEmpty() && queuedMessages == 0;
	}

	synchronized int size() {
		return queuedMessages + internalLane.size();
	}

	synchronized int getQueuedMessages() {
		return queuedMessages;
	}

	synchronized long getQueuedBytes() {
		return queuedBytes;
	}

	synchronized QueueSnapshot getQueueStats() {
		return new QueueSnapshot(queuedMessages, queuedBytes,
			maxObservedMessages, maxObservedBytes, totalBackpressured, activeRing.size());
	}

	synchronized ConnectionQueueSnapshot getConnectionStats(AConnection connection) {
		ConnectionQueue cq = (connection == null) ? anonymousQueue : connections.get(connection);
		if (cq == null) return ConnectionQueueSnapshot.EMPTY;
		return new ConnectionQueueSnapshot(cq.backpressured, cq.messages.size(), cq.bytes,
			cq.maxObservedMessages, cq.maxObservedBytes);
	}

	synchronized void close() {
		closed = true;
		notifyAll();
	}

	synchronized void open() {
		closed = false;
	}

	int getUntrustedConnectionMessageLimit() { return untrustedConnMessages; }
	int getTrustedConnectionMessageLimit() { return trustedConnMessages; }
	long getUntrustedConnectionByteLimit() { return untrustedConnBytes; }
	long getTrustedConnectionByteLimit() { return trustedConnBytes; }

	// ========== Internal helpers (called with monitor held) ==========

	private ConnectionQueue queueFor(AConnection conn) {
		if (conn == null) return anonymousQueue;
		ConnectionQueue cq = connections.get(conn);
		if (cq == null) {
			cq = new ConnectionQueue(conn);
			connections.put(conn, cq);
		}
		return cq;
	}

	private boolean canOffer(ConnectionQueue cq, AConnection conn, long bytes) {
		// Hard global outer bounds
		if (queuedMessages >= maxMessages) return false;
		if (bytes > maxBytes || queuedBytes + bytes > maxBytes) return false;

		// Per-connection bounds (trusted routes get a larger share, never unbounded)
		boolean trusted = (conn != null) && conn.isTrusted();
		int connMsgLimit = trusted ? trustedConnMessages : untrustedConnMessages;
		long connByteLimit = trusted ? trustedConnBytes : untrustedConnBytes;
		int connCount = cq.messages.size();
		if (connCount >= connMsgLimit) return false;
		// Allow a single legal frame up to maxBytes into an empty subqueue, then enforce connByteLimit
		if (connCount > 0 && cq.bytes + bytes > connByteLimit) return false;
		return true;
	}

	private void enqueue(ConnectionQueue cq, Message message, long bytes) {
		cq.messages.addLast(message);
		cq.bytes += bytes;
		int connCount = cq.messages.size();
		if (connCount > cq.maxObservedMessages) cq.maxObservedMessages = connCount;
		if (cq.bytes > cq.maxObservedBytes) cq.maxObservedBytes = cq.bytes;
		if (!cq.inRing) {
			cq.inRing = true;
			cq.credit = 0;
			activeRing.addLast(cq);
		}
		queuedMessages++;
		queuedBytes += bytes;
		if (queuedMessages > maxObservedMessages) maxObservedMessages = queuedMessages;
		if (queuedBytes > maxObservedBytes) maxObservedBytes = queuedBytes;
		if (waitingConsumer > 0) notifyAll();
	}

	private Message pollNext() {
		Message internal = internalLane.pollFirst();
		if (internal != null) return internal;

		int active = activeRing.size();
		if (active == 0) return null;

		// Fast path: single active connection — direct FIFO with zero ring rotation or deficit math
		if (active == 1) {
			ConnectionQueue sole = activeRing.peekFirst();
			Message m = sole.messages.pollFirst();
			long bytes = messageBytes(m);
			sole.bytes -= bytes;
			sole.credit = 0;
			queuedMessages--;
			queuedBytes -= bytes;
			if (sole.messages.isEmpty()) {
				activeRing.pollFirst();
				sole.inRing = false;
			}
			if (waitingProducers > 0) notifyAll();
			return m;
		}

		// Multi-connection fair path: 1 message per turn with byte-deficit repayment
		ConnectionQueue chosen = takeFairConnection(active);
		Message m = chosen.messages.pollFirst();
		long bytes = messageBytes(m);
		chosen.bytes -= bytes;
		queuedMessages--;
		queuedBytes -= bytes;
		// Never bank unused credit across turns; oversized frames leave negative deficit to repay
		chosen.credit = Math.min(0L, chosen.credit - bytes);
		if (chosen.messages.isEmpty()) {
			chosen.inRing = false;
			chosen.credit = 0;
		} else {
			activeRing.addLast(chosen);
		}
		if (waitingProducers > 0) notifyAll();
		return m;
	}

	private ConnectionQueue takeFairConnection(int active) {
		for (int i = 0; i < active; i++) {
			ConnectionQueue cq = activeRing.pollFirst();
			cq.credit += BYTE_QUANTUM;
			if (cq.credit > 0) return cq;
			activeRing.addLast(cq);
		}
		// Every active connection is still repaying an oversized frame: advance rounds in O(n)
		long rounds = Long.MAX_VALUE;
		for (ConnectionQueue cq : activeRing) {
			long needed = (BYTE_QUANTUM - cq.credit) / BYTE_QUANTUM;
			if (needed < 1) needed = 1;
			if (needed < rounds) rounds = needed;
		}
		long advance = rounds * BYTE_QUANTUM;
		for (ConnectionQueue cq : activeRing) cq.credit += advance;
		while (true) {
			ConnectionQueue cq = activeRing.pollFirst();
			if (cq.credit > 0) return cq;
			activeRing.addLast(cq);
		}
	}

	private static long messageBytes(Message message) {
		if (message == null) throw new NullPointerException("Message");
		return message.getMessageData().count();
	}

	private static final class ConnectionQueue {
		final AConnection connection;
		final ArrayDeque<Message> messages = new ArrayDeque<>();
		long bytes;
		long credit;
		boolean inRing;
		boolean removed;
		long backpressured;
		int maxObservedMessages;
		long maxObservedBytes;

		ConnectionQueue(AConnection connection) {
			this.connection = connection;
		}
	}

	record QueueSnapshot(int queuedMessages, long queuedBytes, int maxObservedMessages,
			long maxObservedBytes, long backpressured, int activeConnections) {}

	record ConnectionQueueSnapshot(long backpressured, int queuedMessages, long queuedBytes,
			int maxObservedMessages, long maxObservedBytes) {
		static final ConnectionQueueSnapshot EMPTY = new ConnectionQueueSnapshot(0, 0, 0, 0, 0);
	}
}
