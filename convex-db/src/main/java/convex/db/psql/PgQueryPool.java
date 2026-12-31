package convex.db.psql;

import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.util.concurrent.DefaultThreadFactory;

/**
 * Runs tasks on at most a set number of threads at once, starting them in the order they
 * arrive. A task that must wait for something slow can give up its place meanwhile.
 *
 * <p>Running tasks are never interrupted: an interrupt during a read closes an Etch file.
 */
final class PgQueryPool implements Executor {

	private static final Logger log = LoggerFactory.getLogger(PgQueryPool.class);

	private final int places;
	/** Reuses idle threads. The places limit how many run, and paused tasks keep theirs. */
	private final ExecutorService threads = Executors.newCachedThreadPool(new DefaultThreadFactory("pg-query", true));

	// Guarded by this. Work waits only while every place is taken
	private final ArrayDeque<Runnable> waiting = new ArrayDeque<>();
	private int taken = 0;

	/**
	 * @param places Most tasks that can run at once
	 */
	PgQueryPool(int places) {
		this.places = places;
	}

	@Override
	public void execute(Runnable task) {
		if (!takePlace(task)) return;
		threads.execute(() -> work(task));
	}

	/**
	 * Gives up the calling task's place while it waits, then waits its turn for another.
	 *
	 * @param wait Returns when the task can go on
	 */
	void pause(Runnable wait) {
		Runnable next = nextOrLeave();
		if (next != null) threads.execute(() -> work(next));
		try {
			wait.run();
		} finally {
			var turn = new Turn(new Semaphore(0));
			if (!takePlace(turn)) turn.granted().acquireUninterruptibly();
		}
	}

	/** Lets idle threads end. Tasks already given to the pool still run, but it accepts no more. */
	void close() {
		threads.shutdown();
	}

	/** A paused task that wants a place again. Whichever thread takes this gives up its own place to it. */
	private record Turn(Semaphore granted) implements Runnable {
		@Override public void run() { granted.release(); }
	}

	private void work(Runnable task) {
		while (task != null) {
			try {
				task.run();
			} catch (Throwable e) {
				// Whatever a task does, its place goes to the next one
				log.error("Unexpected failure of a query task", e);
			}
			if (task instanceof Turn) return;
			task = nextOrLeave();
		}
	}

	/** Takes a place, or else leaves the task waiting for one. */
	private synchronized boolean takePlace(Runnable task) {
		if (taken == places) {
			waiting.add(task);
			return false;
		}
		taken++;
		return true;
	}

	/** The next task for the caller's place, or null if none waits and the place is now free. */
	private synchronized Runnable nextOrLeave() {
		Runnable next = waiting.poll();
		if (next == null) taken--;
		return next;
	}
}
