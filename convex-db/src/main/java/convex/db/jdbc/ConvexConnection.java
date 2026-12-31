package convex.db.jdbc;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.calcite.jdbc.CalciteConnection;

/** Optional connection operations for clients that need multiple schema search paths. */
public interface ConvexConnection extends CalciteConnection {
	/**
	 * Search these stored schema names in order when preparing SQL. Missing schemas
	 * are skipped. An empty list requires qualified names. Pass null or call
	 * {@link #setSchema(String)} to return to JDBC single-schema resolution.
	 */
	void setSearchPath(List<String> schemas) throws SQLException;

	/**
	 * Shares a flag that stops this connection's statements. While it is set, a statement
	 * being planned or reading rows fails with SQLSTATE 57014, and so does the next one to
	 * start. Any thread may set the flag. The caller clears it.
	 *
	 * @param flag The flag, or null for none
	 */
	void setCancelFlag(AtomicBoolean flag) throws SQLException;
}
