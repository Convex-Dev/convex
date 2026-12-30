package convex.db.calcite;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;

import convex.db.calcite.DatabaseWriter.StatementChanges;
import convex.db.lattice.TableProvider;

/**
 * Optional SQL operations on a native provider's private table handle.
 * Bind per database connection. Keep SQL conversion, refusal and error
 * reporting here. The native provider owns storage and its invariants.
 */
public interface SqlTableAdapter<T> {
	/** The exact provider registered in the native database. */
	TableProvider<?, T> provider();

	/** Apply only the materialised row changes, maintaining existing indexes. This grant excludes DDL. */
	default long apply(T table, String name, StatementChanges changes) throws SQLException {
		throw new SQLFeatureNotSupportedException("No row writes for " + provider().type(), "0A000");
	}

	/** Build the complete index. Return false only if the name already exists. */
	default boolean createIndex(T table, String name, List<IndexDdl.Column> columns, boolean unique) throws SQLException {
		throw new SQLFeatureNotSupportedException("No index creation for " + provider().type(), "0A000");
	}

	/** Drop the named index, returning false if absent. */
	default boolean dropIndex(T table, String name) throws SQLException {
		throw new SQLFeatureNotSupportedException("No index removal for " + provider().type(), "0A000");
	}
}
