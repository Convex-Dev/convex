package convex.db.calcite;

import java.sql.SQLException;
import java.util.List;

import convex.db.lattice.TableView;

/**
 * Optional, explicit authority to change indexes in one mounted schema.
 * Names are resolved as for queries. Index names are schema-scoped.
 * A provider checks authority and the expected binding on its current draft,
 * builds or removes the index and changes its catalogue atomically. It owns
 * conflict handling and publication. Report refusals with the relevant SQLSTATE.
 * Never silently weaken an unsupported unique or ordering constraint.
 */
public interface IndexDdl {
	/** Stored column name and requested sort direction, in key order. */
	record Column(String name, boolean descending) {}

	/** Create an index on an existing table, including its visible rows. */
	void createIndex(String table, TableView.Binding binding, String name, List<Column> columns,
			boolean unique, boolean ifNotExists) throws SQLException;

	/** Resolve the index by name in this schema, including after reopening it. */
	void dropIndex(String name, boolean ifExists) throws SQLException;
}
