package convex.db.psql;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** The sessions open on one server, up to a limit, found by process ID for a cancel request. */
final class PgSessions {

	private final int limit;

	// Guarded by this
	private final Map<Integer, PgSession> open = new HashMap<>();
	private boolean closed = false;

	PgSessions(int limit) {
		this.limit = limit;
	}

	/** Adds a session, or returns false if the server has no room for it or is stopping. */
	synchronized boolean add(PgSession session) {
		if (closed || open.size() >= limit) return false;
		open.put(session.processId(), session);
		return true;
	}

	synchronized void remove(PgSession session) {
		open.remove(session.processId());
		notifyAll();
	}

	/** Cancels what a session is doing, if the secret key is the one its client was given. */
	void cancel(PgMessageDecoder.CancelRequest request) {
		PgSession session;
		synchronized (this) {
			session = open.get(request.processId());
		}
		if (session != null) session.cancel(request.secretKey());
	}

	/**
	 * Closes every session, stopping what each is doing, and accepts no more.
	 *
	 * @return true if they all ended within the time given
	 */
	boolean close(long timeoutMillis) throws InterruptedException {
		List<PgSession> ending;
		synchronized (this) {
			closed = true;
			ending = List.copyOf(open.values());
		}
		ending.forEach(PgSession::close);
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
		synchronized (this) {
			while (!open.isEmpty()) {
				long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
				if (left <= 0) return false;
				wait(left);
			}
		}
		return true;
	}
}
