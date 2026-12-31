package convex.db.psql;

import java.sql.SQLException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import convex.db.calcite.Cancellation;
import io.netty.channel.Channel;

/**
 * Stops the statement a client connection is running, or is about to run, for one of the
 * reasons in {@link Stop}. The protocol handler runs each statement between {@link #begin} and
 * {@link #end}. Any thread can stop it.
 *
 * <p>A reason lasts until the server is next ready for a query, so it stops the rest of the
 * messages sent with that statement but never a later query.
 */
final class PgQueryControl {

	/** Why a statement stops, with the message its client receives. */
	enum Stop {
		CANCELLED("canceling statement due to user request"),
		TIMED_OUT("canceling statement due to statement timeout"),
		DISCONNECTED("client has disconnected");

		private final String message;

		Stop(String message) { this.message = message; }
	}

	/** Null for a handler used without a server, which runs on the channel's own thread. */
	private final PgQueryPool pool;
	private final ReentrantLock lock = new ReentrantLock();
	private final Condition changed = lock.newCondition();
	/** Set exactly while there is a reason to stop. The JDBC connection reads it as it works. */
	private final AtomicBoolean flag = new AtomicBoolean();

	// Guarded by the lock
	private Stop reason;
	private boolean busy;
	/** Clock reading from which the next statement's time counts */
	private long since;
	/** Changes with every statement, so that a late timer cannot stop the next one */
	private long statement;
	private ScheduledFuture<?> timer;

	PgQueryControl(PgQueryPool pool) {
		this.pool = pool;
	}

	/** The flag to share with the connection that runs the statements. */
	AtomicBoolean flag() { return flag; }

	/** Notes the arrival of a message when none was in progress. A statement's time includes any wait for a thread. */
	void busy() {
		locked(() -> {
			busy = true;
			since = System.nanoTime();
		});
	}

	/** Notes that every message has been handled, leaving nothing to stop. */
	void idle() {
		locked(() -> {
			busy = false;
			clear();
		});
	}

	/** Forgets a reason to stop, once the client is told that the server is ready for another query. */
	void ready() {
		locked(this::clear);
	}

	/** Stops the work in progress, if there is any. */
	void stop(Stop why) {
		locked(() -> {
			if (busy) set(why);
		});
	}

	/**
	 * Starts a statement.
	 *
	 * @param timeoutMillis Time it may take, or 0 for no limit
	 * @param timers Runs the timer
	 * @throws SQLException if it must not start
	 */
	void begin(long timeoutMillis, ScheduledExecutorService timers) throws SQLException {
		lock.lock();
		try {
			long current = ++statement;
			if (busy && timeoutMillis > 0) {
				long left = timeoutMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since);
				if (left <= 0) set(Stop.TIMED_OUT);
				else timer = timers.schedule(() -> timeOut(current), left, TimeUnit.MILLISECONDS);
			}
		} finally {
			lock.unlock();
		}
		check();
	}

	/** Ends a statement, after which the time of the next one counts. */
	void end() {
		locked(() -> {
			statement++;
			since = System.nanoTime();
			if (timer != null) timer.cancel(false);
			timer = null;
		});
	}

	/** Throws the reason to stop, if there is one. */
	void check() throws SQLException {
		if (!flag.get()) return;
		var stopped = stopped(null);
		if (stopped != null) throw stopped;
	}

	/** The error to report for a statement that failed: the reason it was stopped, or null if it was not. */
	SQLException stopped(Throwable failure) {
		lock.lock();
		try {
			if (reason == null) return null;
			var stopped = new SQLException(reason.message, Cancellation.SQLSTATE);
			if (failure != null) stopped.addSuppressed(failure);
			return stopped;
		} finally {
			lock.unlock();
		}
	}

	/** Waits, without a place in the pool, for a client that is slow to read its rows. */
	void awaitClient(Channel client) throws SQLException {
		if (pool == null || client.isWritable()) return;
		pool.pause(() -> locked(() -> {
			while (!client.isWritable() && reason == null) changed.awaitUninterruptibly();
		}));
		check();
	}

	/** Wakes a statement that waits for its client, to look again. */
	void clientChanged() {
		locked(changed::signalAll);
	}

	private void timeOut(long timed) {
		locked(() -> {
			if (timed == statement) set(Stop.TIMED_OUT);
		});
	}

	private void set(Stop why) {
		if (reason == null) reason = why;
		flag.set(true);
		changed.signalAll();
	}

	private void clear() {
		reason = null;
		flag.set(false);
	}

	private void locked(Runnable change) {
		lock.lock();
		try {
			change.run();
		} finally {
			lock.unlock();
		}
	}
}
