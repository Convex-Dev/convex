package org.apache.calcite.jdbc;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.calcite.DataContext;
import org.apache.calcite.avatica.AvaticaConnection;
import org.apache.calcite.avatica.AvaticaStatement;
import org.apache.calcite.avatica.NoSuchStatementException;
import org.apache.calcite.schema.SchemaPlus;

import convex.db.calcite.CatalogMetadata;
import convex.db.calcite.CatalogRoot;
import convex.db.calcite.CatalogSchema;
import convex.db.calcite.ConvexSchema;
import convex.db.calcite.PointQueryPlans;
import convex.db.lattice.TableView;
import convex.lattice.MergeConflictException;

/**
 * Calcite Meta implementation for Convex SQL databases.
 *
 * <p>Adds JDBC transaction support by overriding CalciteMetaImpl (which throws
 * UnsupportedOperationException for commit/rollback). Transaction isolation
 * uses Convex's lattice component fork/sync model:
 * <ul>
 *   <li><b>BEGIN</b> (setAutoCommit(false)): forks the selected database or takes a read snapshot</li>
 *   <li><b>COMMIT</b>: syncs a writable fork back into the live database;
 *       a read-only snapshot is discarded</li>
 *   <li><b>ROLLBACK</b>: discards the fork</li>
 * </ul>
 *
 * <p>During a transaction, the connection's ConvexSchema is swapped to one
 * backed by the fork's working cursor, so SELECT queries read from the fork. Other
 * connections continue to read from the live cursor.
 *
 * <p>An optional durability action, supplied by the driver for store-backed
 * databases, runs after each writable commit and when a writable connection closes.
 * A read-only connection requests it only to retain the save obligation of earlier writes.
 *
 * <p>Must live in {@code org.apache.calcite.jdbc} to access the package-private
 * CalciteConnectionImpl.
 */
public class ConvexMeta extends CalciteMetaImpl {

	private final CalciteConnectionImpl calciteConnection;
	private final PointQueryPlans pointQueries = new PointQueryPlans();
	private CatalogRoot catalog;
	private List<String> searchPath;

	public void setSearchPath(List<String> names) {
		searchPath = names == null ? null : List.copyOf(names);
		pointQueries().clear();
	}

	public boolean hasSearchPath() { return searchPath != null; }

	/** Null means the normal Calcite connection default. Never cache schema handles across drafts. */
	public static List<String> searchPath(DataContext context) {
		if (context.getQueryProvider() instanceof CalciteConnectionImpl connection
				&& connection.meta() instanceof ConvexMeta meta) return meta.searchPath;
		return null;
	}

	private volatile AtomicBoolean cancelFlag;

	/** Stops this connection's statements while the flag is set, or never for null. */
	public void setCancelFlag(AtomicBoolean flag) { cancelFlag = flag; }

	/** The flag that stops every statement of the executing connection, or null if it has none. */
	public static AtomicBoolean cancelFlag(DataContext context) {
		if (context.getQueryProvider() instanceof CalciteConnectionImpl connection
				&& connection.meta() instanceof ConvexMeta meta) return meta.cancelFlag;
		return null;
	}

	/** The flag that JDBC's cancel sets on one statement, or null once it is closed. */
	public AtomicBoolean cancelFlag(AvaticaStatement statement) {
		try {
			return calciteConnection.getCancelFlag(statement.handle);
		} catch (NoSuchStatementException closed) {
			return null;
		}
	}

	private List<CatalogMetadata.Relation> relations(String catalogName, String schema, String table) {
		if (catalogName != null && !catalogName.isEmpty() && !catalogName.equals(connProps.getCatalog())) return List.of();
		return CatalogMetadata.forConnection(calciteConnection).relations(schema, table);
	}

	@Override public MetaResultSet getPrimaryKeys(ConnectionHandle ch, String catalog, String schema, String table) {
		var rows = new ArrayList<Object>();
		for (var relation : relations(catalog, schema, table)) {
			var binding = relation.table().getBinding();
			var columns = binding.columnNames();
			var keys = binding.primaryKey();
			// JDBC sorts by column name. KEY_SEQ retains the declared order.
			var sorted = keys.stream().sorted(Comparator.comparing(i -> columns[i])).toList();
			for (int key : sorted) {
				rows.add(new Object[]{connProps.getCatalog(), relation.schema(), relation.name(), columns[key],
						(short) (1 + keys.indexOf(key)), relation.primaryName()});
			}
		}
		return createResultSet(Map.of(), fieldMetaData(MetaPrimaryKey.class).columns, CursorFactory.ARRAY, new Frame(0, true, rows));
	}

	@Override public MetaResultSet getIndexInfo(ConnectionHandle ch, String catalog, String schema, String table,
			boolean unique, boolean approximate) {
		var rows = new ArrayList<Object>();
		for (var relation : relations(catalog, schema, table)) {
			var columns = relation.table().getBinding().columnNames();
			var order = Comparator.comparing(TableView.IndexInfo::unique).reversed().thenComparing(relation::indexName);
			for (var index : relation.table().indexes().stream().sorted(order).toList()) {
				if (unique && !index.unique()) continue;
				short position = 0;
				for (var column : index.columns()) {
					String direction = switch (column.direction()) {
						case ASC -> "A";
						case DESC -> "D";
						case UNSPECIFIED -> null;
					};
					rows.add(new Object[]{connProps.getCatalog(), relation.schema(), relation.name(), !index.unique(),
							null, relation.indexName(index), DatabaseMetaData.tableIndexOther, ++position,
							columns[column.ordinal()], direction, null, null, null});
				}
			}
		}
		return createResultSet(Map.of(), fieldMetaData(MetaIndexInfo.class).columns, CursorFactory.ARRAY, new Frame(0, true, rows));
	}

	/** Supply the connection's dynamic root through Calcite's package-private driver API. */
	public static CalciteConnection openCatalog(Driver driver, Properties properties, CatalogRoot catalog) {
		var root = CalciteSchema.createRootSchema(true, false, "", catalog);
		var connection = (CalciteConnectionImpl) driver.connect(root, null, properties);
		((ConvexMeta) connection.meta()).catalog = catalog;
		connection.init();
		return connection;
	}

	/** Only schemas from the directory share its snapshot. An explicit mount takes precedence in Calcite. */
	public static boolean explicitMount(SchemaPlus root, String name) {
		return CalciteSchema.from(root).subSchemaMap.containsKey(name, true);
	}

	public static List<String> implicitCatalogs(CalciteSchema root) {
		var names = new ArrayList<String>();
		root.subSchemaMap.map().forEach((name, sub) -> {
			if (sub.schema instanceof CatalogSchema catalog && catalog.implicit()) names.add(name);
		});
		return names;
	}

	public static Set<String> mountedNames(SchemaPlus root) {
		var names = new TreeSet<String>();
		CalciteSchema.from(root).subSchemaMap.map().forEach((name, sub) -> {
			if (sub.schema instanceof ConvexSchema) names.add(name);
		});
		return names;
	}

	public static CatalogRoot catalog(DataContext context) {
		if (context.getQueryProvider() instanceof CalciteConnectionImpl connection
				&& connection.meta() instanceof ConvexMeta meta) return meta.catalog;
		return null;
	}

	/** Accept the parsed SELECT already checked at the JDBC boundary. */
	public PointQueryPlans pointQueries() { return pointQueries; }

	/** The executing connection owns compiled point queries, even for a shared database. */
	public static PointQueryPlans pointQueries(DataContext context) {
		if (context.getQueryProvider() instanceof CalciteConnectionImpl connection
				&& connection.meta() instanceof ConvexMeta meta) return meta.pointQueries;
		return null;
	}

	/** Saves published state durably, or null for an in-memory database. */
	private final Runnable durability;
	private final boolean permanentlyReadOnly;
	private boolean readOnly;
	private boolean savePending;
	/** Retained only for a reversible JDBC setting, never for a restricted binding. */
	private ConvexSchema writableSchema;

	/** The forked database for the current transaction, or null if not in a transaction. */
	private ConvexSchema txSchema;

	/** The original ConvexSchema to restore on commit/rollback. */
	private ConvexSchema originalSchema;

	protected ConvexMeta(CalciteConnectionImpl connection, Runnable durability) {
		this(connection, durability, false);
	}

	protected ConvexMeta(CalciteConnectionImpl connection, Runnable durability, boolean readOnly) {
		super(connection,
			CalciteMetaTableFactoryImpl.INSTANCE,
			CalciteMetaColumnFactoryImpl.INSTANCE);
		this.calciteConnection = connection;
		this.durability = durability;
		this.permanentlyReadOnly = readOnly;
		this.readOnly = readOnly;
	}

	/** Creates a meta for an in-memory database. */
	public static ConvexMeta create(AvaticaConnection connection) {
		return create(connection, null);
	}

	/**
	 * Factory method called by {@link convex.db.jdbc.ConvexDriver#createMeta}.
	 *
	 * @param durability Saves published state durably, or null for none
	 */
	public static ConvexMeta create(AvaticaConnection connection, Runnable durability) {
		return create(connection, durability, false);
	}

	/** Creates transaction handling with an immutable upper bound on write access. */
	public static ConvexMeta create(AvaticaConnection connection, Runnable durability, boolean readOnly) {
		return new ConvexMeta((CalciteConnectionImpl) connection, durability, readOnly);
	}

	/** Syncs fork to parent and saves, then starts a new fork if still in manual-commit mode. */
	@Override
	public void commit(ConnectionHandle ch) {
		if (inTransaction() && !readOnly) publish();
		if (inTransaction()) beginTransaction(originalSchema);
		save();
	}

	private void publish() {
		try {
			if (catalog != null) catalog.current().sync();
			else txSchema.commitTransaction();
		} catch (MergeConflictException conflict) {
			throw new RuntimeException(new java.sql.SQLTransactionRollbackException("Concurrent database edit", "40001", conflict));
		}
	}

	/** Saves published state, excluding any open transaction, before closing. */
	@Override
	public void closeConnection(ConnectionHandle ch) {
		pointQueries.clear();
		try {
			save();
		} finally {
			super.closeConnection(ch);
		}
	}

	private void save() {
		if ((!readOnly || savePending) && durability != null) {
			durability.run();
			savePending = false;
		}
	}

	/** Retains the save obligation of earlier writes when the caller later becomes read-only. */
	public void writeAttempted() { if (durability != null) savePending = true; }

	/** Discards fork, then starts a new fork if still in manual-commit mode. */
	@Override
	public void rollback(ConnectionHandle ch) {
		if (inTransaction()) beginTransaction(originalSchema);
	}

	@Override
	public ConnectionProperties connectionSync(ConnectionHandle ch, ConnectionProperties connProps) {
		Integer requestedIsolation = connProps.getTransactionIsolation();
		if (requestedIsolation != null && (requestedIsolation == Connection.TRANSACTION_NONE
				|| requestedIsolation != transactionIsolation())) {
			throw new RuntimeException(new SQLFeatureNotSupportedException(
				"Unsupported transaction isolation level: " + requestedIsolation, "0A000"));
		}
		Boolean requestedReadOnly = connProps.isReadOnly();
		if (Boolean.FALSE.equals(requestedReadOnly) && permanentlyReadOnly) {
			throw new RuntimeException(new SQLException("Database binding is permanently read-only", "25006"));
		}
		if (requestedReadOnly != null && requestedReadOnly != readOnly) {
			if (inTransaction()) {
				throw new RuntimeException(new SQLException("Cannot change read-only mode during a transaction", "25001"));
			}
			if (catalog != null) {
				catalog.setReadOnly(requestedReadOnly);
			} else if (requestedReadOnly) {
				ConvexSchema schema = selectedDatabase();
				if (schema != null) {
					String name = schema.getName();
					writableSchema = schema;
					calciteConnection.getRootSchema().add(name, schema.readOnly());
				}
			} else if (writableSchema != null) {
				calciteConnection.getRootSchema().add(writableSchema.getName(), writableSchema);
				writableSchema = null;
			}
			readOnly = requestedReadOnly;
		}
		// Missing properties are null, not requests to reset the connection defaults.
		Boolean requestedAutoCommit = connProps.isAutoCommit();
		boolean autoCommit = !inTransaction();
		if (requestedAutoCommit != null && requestedAutoCommit != autoCommit) {
			if (!requestedAutoCommit) {
				beginTransaction(selectedDatabase());
			} else {
				if (!readOnly) publish();
				endTransaction();
				save();
			}
		}
		ConnectionProperties synced = super.connectionSync(ch, connProps);
		return synced.setTransactionIsolation(transactionIsolation());
	}

	private ConvexSchema selectedDatabase() {
		// Asking the JDBC connection for its schema would recursively call connectionSync.
		String name = connProps.getSchema();
		SchemaPlus sub = name == null ? null : calciteConnection.getRootSchema().getSubSchema(name);
		if (sub == null) return null;
		try {
			ConvexSchema selected = sub.unwrap(ConvexSchema.class);
			return selected != null && selected.supportsTransactions() ? selected : null;
		} catch (ClassCastException foreignSchema) {
			return null;
		}
	}

	/** A JDBC rollback can only discard writes against this transaction's own draft. */
	public static void checkWriteTarget(DataContext context, ConvexSchema target) {
		if (context.getQueryProvider() instanceof CalciteConnectionImpl connection
				&& connection.meta() instanceof ConvexMeta meta
				&& meta.inTransaction() && (meta.catalog == null ? meta.txSchema != target
						: target.catalog() != meta.catalog.current())) {
			throw new RuntimeException(new SQLException("Write outside the active JDBC transaction", "25000"));
		}
	}

	private boolean inTransaction() {
		return catalog == null ? txSchema != null : catalog.inTransaction();
	}

	/** The active fork owns the transaction even when a query selects a different schema. */
	private int transactionIsolation() {
		return catalog != null || txSchema != null || selectedDatabase() != null
				? Connection.TRANSACTION_REPEATABLE_READ : Connection.TRANSACTION_NONE;
	}

	/** Only entry into manual mode selects a database. Commit and rollback renew the same one. */
	private void beginTransaction(ConvexSchema owner) {
		if (catalog != null) {
			pointQueries.clear();
			catalog.begin(readOnly);
			return;
		}
		if (owner == null) throw new RuntimeException(new SQLFeatureNotSupportedException(
				"JDBC transactions require a forkable database as the selected schema", "0A000"));
		ConvexSchema draft = owner.transaction(readOnly);
		pointQueries.clear();
		calciteConnection.getRootSchema().add(owner.getName(), draft);
		originalSchema = owner;
		txSchema = draft;
	}

	/** Restores the original schema and discards the fork. */
	private void endTransaction() {
		if (catalog != null) {
			pointQueries.clear();
			catalog.end();
			return;
		}
		if (txSchema == null) return;
		pointQueries.clear();

		// The caller may have selected another mounted schema during the transaction.
		calciteConnection.getRootSchema().add(originalSchema.getName(), originalSchema);
		txSchema = null;
		originalSchema = null;
	}
}
