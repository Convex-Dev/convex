package convex.db.calcite;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.Table;
import org.apache.calcite.schema.impl.AbstractSchema;

import convex.db.calcite.pgcatalog.PgCatalogSchema;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.SchemaCatalog;
import convex.db.lattice.SQLDatabase;
import convex.db.lattice.SQLSchema;
import convex.db.lattice.TableView;

/**
 * Calcite schema over a {@link DatabaseView}. A standard {@link SQLDatabase}
 * also supplies transactions, DML and DDL. A custom mount grants each capability separately.
 */
public class ConvexSchema extends AbstractSchema {

	private final SQLDatabase database;
	private final SchemaCatalog catalog;
	private final DatabaseView view;
	private final DatabaseWriter writer;
	private final IndexDdl indexDdl;
	private final TableDdl tableDdl;
	private final String name;

	/**
	 * Creates a new ConvexSchema backed by the given database.
	 *
	 * @param database The SQLDatabase instance
	 * @param name Schema name
	 */
	public ConvexSchema(SQLDatabase database, String name) {
		this.database = database;
		this.catalog = null;
		this.view = database.tables();
		this.writer = null;
		this.indexDdl = null;
		this.tableDdl = null;
		this.name = Objects.requireNonNull(name);
	}

	/** Mounts a custom database for reads under the given Calcite schema name. */
	public ConvexSchema(DatabaseView view, String name) {
		this(view, null, null, name);
	}

	/** Mounts reads and statement writes over the same application-controlled state. */
	public ConvexSchema(DatabaseView view, DatabaseWriter writer, String name) {
		this(view, Objects.requireNonNull(writer), null, name);
	}

	/** Grants statement writes and index DDL independently. A null capability withholds that grant. */
	public ConvexSchema(DatabaseView view, DatabaseWriter writer, IndexDdl indexDdl, String name) {
		this(view, writer, indexDdl, null, name);
	}

	/** A table DDL grant is independent of both writes and index DDL. */
	public ConvexSchema(DatabaseView view, DatabaseWriter writer, IndexDdl indexDdl, TableDdl tableDdl, String name) {
		this(view, writer, indexDdl, tableDdl, name, null);
	}

	private ConvexSchema(DatabaseView view, DatabaseWriter writer, IndexDdl indexDdl, TableDdl tableDdl, String name,
			SchemaCatalog catalog) {
		this.database = null;
		this.catalog = catalog;
		this.view = Objects.requireNonNull(view);
		boolean readOnly = view instanceof DatabaseView.Forkable db && db.isReadOnly();
		this.writer = readOnly ? null : writer;
		this.indexDdl = readOnly ? null : indexDdl;
		this.tableDdl = readOnly ? null : tableDdl;
		this.name = Objects.requireNonNull(name);
	}

	static ConvexSchema mount(SchemaCatalog catalog, String name, boolean readOnly) {
		var mount = catalog.mount(name);
		if (mount == null) return null;
		if (readOnly || catalog.isReadOnly()) return new ConvexSchema(mount.view(), null, null, null, name, catalog);
		return new ConvexSchema(mount.view(), mount.writer(), mount.indexes(), mount.tables(), name, catalog);
	}

	public SchemaCatalog catalog() { return catalog; }

	TableDdl tableDdl() { return tableDdl; }

	/** True if this mount grants no SQL writes of any kind. */
	public boolean isReadOnly() {
		return database != null ? database.isReadOnly() : writer == null && indexDdl == null && tableDdl == null;
	}

	/** Only grants belonging to this same database can follow it onto its fork. */
	public boolean supportsTransactions() {
		return database != null || (view instanceof DatabaseView.Forkable
				&& (writer == null || writer == view) && (indexDdl == null || indexDdl == view)
				&& (tableDdl == null || tableDdl == view));
	}

	/** Strip write grants without changing the live read source. */
	public ConvexSchema readOnly() {
		return database != null ? new ConvexSchema(database.readOnly(), name) : new ConvexSchema(view, name);
	}

	/** Open a JDBC transaction on this mount with exactly the existing grants. */
	public ConvexSchema transaction(boolean readOnly) {
		if (database != null) return new ConvexSchema(database.fork(), name);
		if (!supportsTransactions()) throw new UnsupportedOperationException("Mount cannot fork its grants");
		if (readOnly || isReadOnly()) return new ConvexSchema(view.forQuery(), name);
		var draft = ((DatabaseView.Forkable) view).fork();
		return new ConvexSchema(draft, writer == null ? null : (DatabaseWriter) draft,
				indexDdl == null ? null : (IndexDdl) draft, tableDdl == null ? null : (TableDdl) draft, name);
	}

	/** Publish the current transaction into its immediate parent. */
	public void commitTransaction() {
		if (database != null) database.sync();
		else if (!isReadOnly()) ((DatabaseView.Forkable) view).sync();
	}

	IndexDdl indexDdl() throws SQLException {
		if (indexDdl != null) return indexDdl;
		if (database != null && !database.isReadOnly()) {
			throw new java.sql.SQLFeatureNotSupportedException("Standard SQL tables do not support index DDL", "0A000");
		}
		throw new SQLException("Index DDL is not granted on this schema", "25006");
	}

	/** The logical database used for all queries and metadata. */
	public DatabaseView getView() {
		return view;
	}

	/**
	 * Gets the underlying SQLDatabase, or null for a custom mount.
	 *
	 * @return The SQLDatabase backing this schema
	 */
	public SQLDatabase getDatabase() {
		return database;
	}

	/** Evaluate the input inside the same database draft that receives the edits. */
	long write(String table, TableView.Binding binding,
			Function<ConvexSchema, DatabaseWriter.StatementChanges> evaluate) throws SQLException {
		if (database != null) {
			requireWritable();
			return new SQLDatabaseWriter(table, binding).execute(database,
					draft -> evaluate.apply(new ConvexSchema(draft, name)));
		}
		if (writer == null) throw new SQLException("Database binding is read-only", "25006");
		if (catalog != null) {
			return catalog.statement(draft -> {
				var target = draft.mount(name);
				if (target == null) throw new StalePlanException(table);
				if (target.writer() == null) throw new SQLException("Schema is read-only", "25006");
				var read = mount(draft.snapshot(), name, true);
				read.getConvexTable(table).boundTable(binding);
				return target.writer().apply(table, binding, evaluate.apply(read));
			});
		}
		if (writer == view && writer instanceof DatabaseWriter.Transactional transactional) {
			return transactional.executeStatement(table, binding, draft -> evaluate.apply(new ConvexSchema(draft, name)));
		}
		var changes = evaluate.apply(this);
		getConvexTable(table).boundTable(binding);
		return writer.apply(table, binding, changes);
	}

	/** Require access to the standard database's writable catalogue. */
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
			tableMap.put(tableName, getConvexTable(tableName));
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
	 * Creates the table adapter used for planning and execution. Custom mounts can
	 * override this to supply Calcite metadata such as a stored column initializer.
	 *
	 * @param tableName Table name
	 * @return The ConvexTable
	 */
	public ConvexTable getConvexTable(String tableName) {
		return new ConvexTable(this, tableName);
	}
}
