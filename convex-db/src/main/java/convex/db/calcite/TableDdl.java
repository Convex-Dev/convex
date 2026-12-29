package convex.db.calcite;

import java.sql.SQLException;
import java.util.List;

import convex.db.lattice.TableView;

/** Optional authority for table DDL, independent of row and index writes. */
public interface TableDdl {
	/** Declared column in SQL order. Primary columns are always non-null. */
	record Column(String name, TableView.ColumnType type, boolean nullable) {}

	/**
	 * Create atomically. Primary key ordinals are zero-based and in key order.
	 * An empty key list leaves the default to the provider. Reject unsupported
	 * constraints rather than silently weakening them.
	 */
	void createTable(String name, List<Column> columns, List<Integer> primaryKey, boolean ifNotExists) throws SQLException;

	/** Drop only the table with the resolved binding, including all its indexes. */
	void dropTable(String name, TableView.Binding binding, boolean ifExists) throws SQLException;
}
