package convex.db.calcite;

import java.sql.SQLException;
import java.sql.SQLTransactionRollbackException;
import java.util.Map;
import java.util.Set;

import convex.core.data.ACell;
import convex.db.lattice.MultiSchemaDatabase;
import convex.db.lattice.SchemaCatalog;
import convex.lattice.MergeConflictException;

/** SQL mounts over one native multi-schema root, pinned or forked as a unit. */
public final class SqlSchemaCatalog implements SchemaCatalog {
	private final MultiSchemaDatabase database;
	private final Map<String, SqlTableAdapter<?>> adapters;

	public SqlSchemaCatalog(MultiSchemaDatabase database, SqlTableAdapter<?>... additional) {
		this(database, SqlDatabaseAdapter.adapters(additional));
	}

	private SqlSchemaCatalog(MultiSchemaDatabase database, Map<String, SqlTableAdapter<?>> adapters) {
		this.database = database;
		this.adapters = adapters;
	}

	@Override public Set<String> schemaNames() { return database.schemaNames(); }
	@Override public boolean isReadOnly() { return database.isReadOnly(); }
	@Override public SqlSchemaCatalog snapshot() { return new SqlSchemaCatalog(database.snapshot(), adapters); }
	@Override public SqlSchemaCatalog fork() { return new SqlSchemaCatalog(database.fork(), adapters); }
	@Override public ACell sync() { return database.sync(); }

	@Override public Mount mount(String name) {
		var nativeSchema = database.schema(name);
		if (nativeSchema == null) return null;
		if (isReadOnly()) return new Mount(nativeSchema, null, null, null);
		var db = new SqlDatabaseAdapter(nativeSchema, adapters);
		return new Mount(db, db, db, db);
	}

	@Override public void createSchema(String name, boolean ifNotExists) throws SQLException {
		if (name.isEmpty()) throw new SQLException("Empty schema name", "42602");
		edit(db -> {
			if (!db.createSchema(name) && !ifNotExists) throw new SQLException("Schema already exists: " + name, "42P06");
			return 0;
		});
	}

	@Override public void dropSchema(String name, boolean ifExists) throws SQLException {
		edit(db -> {
			var schema = db.schema(name);
			if (schema == null) {
				if (!ifExists) throw new SQLException("Unknown schema: " + name, "3F000");
			} else {
				if (schema.getTableNames().length != 0) throw new SQLException("Schema is not empty: " + name, "2BP01");
				db.dropSchema(name);
			}
			return 0;
		});
	}

	private static final class Failure extends RuntimeException {
		private static final long serialVersionUID = 1L;
		Failure(SQLException cause) { super(cause); }
	}

	@Override public long statement(Statement action) throws SQLException { return edit(db -> action.apply(new SqlSchemaCatalog(db, adapters))); }

	@FunctionalInterface
	private interface Edit { long apply(MultiSchemaDatabase draft) throws SQLException; }

	private long edit(Edit action) throws SQLException {
		if (isReadOnly()) throw new SQLException("Database is read-only", "25006");
		try {
			return database.exclusive().transact(db -> {
				try { return action.apply(db); }
				catch (SQLException e) { throw new Failure(e); }
			});
		} catch (Failure failure) {
			throw (SQLException) failure.getCause();
		} catch (MergeConflictException conflict) {
			throw new SQLTransactionRollbackException("Concurrent database edit", "40001", conflict);
		}
	}
}
