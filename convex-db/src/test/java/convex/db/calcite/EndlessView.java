package convex.db.calcite;

import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.TableView;

/**
 * A database whose one table, ENDLESS (ID, LABEL), has a scan that does not end until its
 * reader stops it, so a test can stop a statement that is certainly running.
 */
public final class EndlessView implements DatabaseView {
	/** Has a permit for each scan that has delivered its first rows. */
	public final Semaphore started = new Semaphore(0);
	/** Has a permit for each scan that has ended, however it ended. */
	public final Semaphore stopped = new Semaphore(0);
	/** Set to make every scan end after this many rows. */
	public volatile long rows = Long.MAX_VALUE;
	/** Set to make every scan fail once it has started. */
	public volatile Error failure;

	/** Waits for a statement to start a scan, failing if it ends without doing so. */
	public void awaitStart(Future<?> statement) throws InterruptedException {
		while (!started.tryAcquire(50, TimeUnit.MILLISECONDS)) {
			if (statement.isDone()) throw new AssertionError("Ended without a scan: " + statement);
		}
	}

	private static final TableView.Binding BINDING = new TableView.Binding() {
		@Override public String[] columnNames() { return new String[] {"ID", "LABEL"}; }
		@Override public ConvexColumnType[] columnTypes() {
			return new ConvexColumnType[] {ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.of(ConvexType.VARCHAR)};
		}
	};

	@Override public String[] getTableNames() { return new String[] {"ENDLESS"}; }

	@Override public TableView getTableView(String name) {
		if (!"ENDLESS".equalsIgnoreCase(name)) return null;
		return new TableView() {
			@Override public Binding getBinding() { return BINDING; }
			@Override public List<IndexInfo> indexes() { return List.of(); }
			@Override public void forEachRow(Consumer<AVector<ACell>> action) {
				try {
					for (long i = 1; i <= rows; i++) {
						action.accept(Vectors.of(i, "row"));
						if (i == 10) {
							started.release();
							if (failure != null) throw failure;
						}
						// Slow enough that a query which keeps its rows cannot fill the heap
						if (rows == Long.MAX_VALUE && i > 1000) LockSupport.parkNanos(10_000);
					}
				} finally {
					stopped.release();
				}
			}
		};
	}
}
