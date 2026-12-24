package convex.db.calcite;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.Table;
import org.apache.calcite.schema.impl.AbstractSchema;

import convex.db.calcite.pgcatalog.PgCatalogSchema;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.SQLDatabase;
import convex.db.lattice.SQLSchema;

/**
 * Calcite schema over a {@link DatabaseView}. A standard {@link SQLDatabase}
 * also supplies transactions, DML and DDL.
 */
public class ConvexSchema extends AbstractSchema {

	private final SQLDatabase database;
	private final DatabaseView view;
	private final String name;

	/**
	 * Creates a new ConvexSchema backed by the given database.
	 *
	 * @param database The SQLDatabase instance
	 * @param name Schema name
	 */
	public ConvexSchema(SQLDatabase database, String name) {
		this.database = database;
		this.view = database.tables();
		this.name = Objects.requireNonNull(name);
	}

	/** Mounts a custom database for reads under the given Calcite schema name. */
	public ConvexSchema(DatabaseView view, String name) {
		this.database = null;
		this.view = Objects.requireNonNull(view);
		this.name = Objects.requireNonNull(name);
	}

	/** The logical database used for all queries and metadata. */
	public DatabaseView getView() {
		return view;
	}

	/**
	 * Gets the underlying SQLDatabase, or null for a custom read view.
	 *
	 * @return The SQLDatabase backing this schema
	 */
	public SQLDatabase getDatabase() {
		return database;
	}

	/** Refuses SQL writes before evaluating rows or changing the catalogue. */
	public void requireWritable() {
		if (database == null || database.isReadOnly()) {
			throw new RuntimeException(new java.sql.SQLException("Database binding is read-only", "25006"));
		}
	}

	@Override
	public boolean isMutable() {
		return database != null;
	}

	@Override
	protected Map<String, Table> getTableMap() {
		Map<String, Table> tableMap = new HashMap<>();
		String[] tableNames = view.getTableNames();
		for (String tableName : tableNames) {
			tableMap.put(tableName, new ConvexTable(this, tableName));
		}
		return tableMap;
	}

	@Override
	protected Map<String, Schema> getSubSchemaMap() {
		Map<String, Schema> subSchemas = new HashMap<>();
		subSchemas.put("pg_catalog", new PgCatalogSchema(this));
		return subSchemas;
	}

	/**
	 * Gets the underlying SQLSchema instance.
	 *
	 * @return SQLSchema backing store
	 * @throws UnsupportedOperationException for a custom view. Use {@link #getView()} for reads.
	 */
	public SQLSchema getTables() {
		if (database != null && view instanceof SQLSchema tables) return tables;
		throw new UnsupportedOperationException("No standard SQL table store for this view");
	}

	/**
	 * Gets the schema name.
	 *
	 * @return Schema name
	 */
	public String getName() {
		return name;
	}

	/**
	 * Creates a table in the schema.
	 *
	 * @param tableName Table name
	 * @param columnNames Column names
	 * @return true if table was created, false if it already exists
	 */
	public boolean createTable(String tableName, String... columnNames) {
		requireWritable();
		return getTables().createTable(tableName, columnNames);
	}

	/**
	 * Drops a table from the schema.
	 *
	 * <p>Called by the DDL executor when processing DROP TABLE statements.
	 *
	 * @param tableName Table name
	 * @return true if table was dropped, false if it didn't exist
	 */
	public boolean dropTable(String tableName) {
		requireWritable();
		return getTables().dropTable(tableName);
	}

	/**
	 * Checks if a table exists in the schema.
	 *
	 * @param tableName Table name
	 * @return true if table exists
	 */
	public boolean tableExists(String tableName) {
		return view.getTableView(tableName) != null;
	}

	/**
	 * Gets a ConvexTable by name.
	 *
	 * @param tableName Table name
	 * @return The ConvexTable
	 */
	public ConvexTable getConvexTable(String tableName) {
		return new ConvexTable(this, tableName);
	}
}
