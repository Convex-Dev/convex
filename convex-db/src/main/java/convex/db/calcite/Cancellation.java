package convex.db.calcite;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.calcite.DataContext;
import org.apache.calcite.jdbc.ConvexMeta;

/**
 * Stops one execution of a statement when it is cancelled or its time runs out. Operators call
 * {@link #check(DataContext)} for each row they read, and for each pair of rows they compare.
 */
public final class Cancellation {

	/** PostgreSQL's query_canceled, for a cancelled statement and for one that ran out of time. */
	public static final String SQLSTATE = "57014";

	private final AtomicBoolean statement;
	private final AtomicBoolean connection;
	private final boolean timed;
	private final long deadline;

	/** Starts the time allowed for an execution, if its statement has a query timeout. */
	Cancellation(DataContext context) {
		statement = DataContext.Variable.CANCEL_FLAG.get(context);
		connection = ConvexMeta.cancelFlag(context);
		Long millis = DataContext.Variable.TIMEOUT.get(context);
		timed = millis != null;
		deadline = timed ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis) : 0;
	}

	/**
	 * Throws if the execution that a context belongs to should stop.
	 *
	 * @param context Data context given to the operator
	 */
	public static void check(DataContext context) {
		if (context instanceof ConvexSchemaFactory.StatementContext write) context = write.source();
		if (context instanceof ConvexSchemaFactory.QueryContext query) query.cancellation.check();
	}

	/**
	 * The flag that Calcite's own operators read, which can be only one. A recursive query, for
	 * example, may never read a Convex table. It ends its rows early rather than fail.
	 */
	AtomicBoolean flag() { return connection != null ? connection : statement; }

	private void check() {
		if (isSet(statement) || isSet(connection)) throw cancelled(null);
		if (timed && System.nanoTime() - deadline >= 0) {
			throw new RuntimeException(new SQLTimeoutException("Statement ran out of time", SQLSTATE));
		}
	}

	/** Reports a plan that {@link convex.db.jdbc.ConvexConnection#setCancelFlag} stopped. */
	static RuntimeException cancelled(Throwable cause) {
		return new RuntimeException(new SQLException("Statement cancelled", SQLSTATE, cause));
	}

	static boolean isSet(AtomicBoolean flag) { return flag != null && flag.get(); }
}
