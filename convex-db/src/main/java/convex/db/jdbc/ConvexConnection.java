package convex.db.jdbc;

import java.sql.SQLException;
import java.util.List;

import org.apache.calcite.jdbc.CalciteConnection;

/** Optional connection operations for clients that need multiple schema search paths. */
public interface ConvexConnection extends CalciteConnection {
	/**
	 * Search these stored schema names in order when preparing SQL. Missing schemas
	 * are skipped. An empty list requires qualified names. Pass null or call
	 * {@link #setSchema(String)} to return to JDBC single-schema resolution.
	 */
	void setSearchPath(List<String> schemas) throws SQLException;
}
