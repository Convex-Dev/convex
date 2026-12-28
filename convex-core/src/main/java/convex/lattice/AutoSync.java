package convex.lattice;

import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;

/**
 * A host's scoped sync worker, for a service that accepts delayed durability.
 * Every interval it runs the service's application sync, if it was given one, then
 * syncs the host: the root is retained and handed to any attached node. The host
 * never chooses which applications sync; the service names them in the application
 * sync, such as {@code application::sync}. A failed application sync skips that
 * interval's host sync, as a failed stage of an application sync stops the later
 * ones.
 *
 * <p>The worker never flushes on its interval: pair it with
 * {@link LatticeHost#autoFlush(Duration)} for periodic barriers. Closing it ends
 * with a final sync and save. Closing the host closes this resource first. Its
 * owner closes it, directly or by closing the host, never from two threads at once;
 * closing again does nothing. The store remains caller-owned.</p>
 */
public final class AutoSync implements Closeable {
	private final LatticeHost<?> host;
	private final Runnable applicationSync;
	private final HostWorker worker;
	private boolean closed;

	AutoSync(LatticeHost<?> host,Duration interval,Runnable applicationSync) {
		this.host=host;
		this.applicationSync=applicationSync;
		worker=new HostWorker("Lattice host auto sync",interval,this::sync);
	}

	/**
	 * Completes with the first background failure, if any, including the application
	 * sync's last run when the host closes this resource. Later successful runs do
	 * not erase this signal. Monitoring code can subscribe without polling.
	 */
	public CompletionStage<Throwable> failure() {
		return worker.failure();
	}

	private void sync() {
		if (applicationSync!=null) applicationSync.run();
		host.sync();
	}

	/**
	 * Stops and drains the worker, then syncs the applications and checkpoints once
	 * more. The checkpoint runs even if the application sync fails, saving what the
	 * host already holds; the application sync's failure is then thrown. Does not
	 * close the store.
	 *
	 * @throws IOException if the final checkpoint fails
	 * @throws IllegalStateException if called by the worker or from a host publication callback
	 */
	@Override
	public void close() throws IOException {
		if (worker.isWorker()) {
			throw new IllegalStateException("Close automatic sync from its owner, not its failure callback");
		}
		stop(this::finish);
	}

	/**
	 * Stops and drains the worker, then syncs the applications once more, for the
	 * host's close, whose checkpoint saves the result. A failure of the application
	 * sync is reported through {@link #failure()}; one no service can carry on from is
	 * also thrown, and the host's close still saves before throwing it.
	 */
	void closeForHost() throws IOException {
		stop(() -> {
			Throwable failed=syncApplicationsLast();
			if (failed==null) return;
			worker.report(failed);
			if (HostWorker.isFatal(failed)) throw (Error)failed;
		});
	}

	boolean isWorker() {
		return worker.isWorker();
	}

	/** Gets the schedule of runs, which is done once it has ended, failing if a fatal failure ended it. */
	Future<?> schedule() {
		return worker.schedule();
	}

	private void finish() throws IOException {
		Throwable failed=syncApplicationsLast();
		try {
			host.checkpoint();
		} catch (IOException | RuntimeException | Error e) {
			if (failed!=null) e.addSuppressed(failed);
			throw e;
		}
		if (failed instanceof RuntimeException e) throw e;
		if (failed instanceof Error e) throw e;
	}

	/** Runs the application sync once more, returning its failure so the save can still run. */
	private Throwable syncApplicationsLast() {
		if (applicationSync==null) return null;
		try {
			applicationSync.run();
			return null;
		} catch (RuntimeException | Error e) {
			return e;
		}
	}

	private void stop(HostWorker.Step last) throws IOException {
		if (closed) return;
		host.checkNotPublishing();
		try {
			worker.stop(last);
		} finally {
			closed=true;
			host.releaseAutoSync(this);
		}
	}
}
