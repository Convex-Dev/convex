package convex.db.calcite;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLTransactionRollbackException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.db.lattice.DatabaseComponent;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.DuplicateKeyException;
import convex.db.lattice.TableView;
import convex.lattice.MergeConflictException;

/**
 * SQL grants over a native catalogue. Custom formats are readable without an
 * adapter. Write adapters belong to this mount and follow its transaction forks.
 */
public final class SqlDatabaseAdapter implements DatabaseView.Forkable, DatabaseWriter.Transactional, IndexDdl, TableDdl {
	private final DatabaseComponent database;
	private final Map<String, SqlTableAdapter<?>> adapters;

	public SqlDatabaseAdapter(DatabaseComponent database, SqlTableAdapter<?>... additional) {
		this(database, adapters(additional));
	}

	static Map<String, SqlTableAdapter<?>> adapters(SqlTableAdapter<?>[] additional) {
		var adapters = new HashMap<String, SqlTableAdapter<?>>();
		var standard = BTreeDatabaseView.ADAPTER;
		adapters.put(standard.provider().type(), standard);
		for (var adapter : additional) {
			var type = adapter.provider().type();
			if (adapters.put(type, adapter) != null) throw new IllegalArgumentException("Duplicate SQL adapter " + type);
		}
		return Map.copyOf(adapters);
	}

	SqlDatabaseAdapter(DatabaseComponent database, Map<String, SqlTableAdapter<?>> adapters) {
		this.database = Objects.requireNonNull(database);
		this.adapters = adapters;
	}

	@Override public String[] getTableNames() { return database.getTableNames(); }
	@Override public TableView getTableView(String name) { return database.getTableView(name); }
	@Override public DatabaseView forQuery() { return database.forQuery(); }
	@Override public boolean isReadOnly() { return database.isReadOnly(); }
	@Override public SqlDatabaseAdapter fork() { return new SqlDatabaseAdapter(database.fork(), adapters); }
	@Override public ACell sync() { return database.sync(); }

	@FunctionalInterface private interface Edit<T,R> {
		R apply(T table) throws SQLException;
	}

	private record Target<T>(DatabaseComponent db, String table, SqlTableAdapter<T> adapter) {
		private <R> R edit(Edit<T,R> action) {
			return db.transactTable(table, adapter.provider(), handle -> {
				try { return action.apply(handle); }
				catch (SQLException e) { throw new Failure(e); }
			});
		}

		long apply(StatementChanges changes) {
			return edit(t -> adapter.apply(t, table, changes));
		}
		boolean createIndex(String name, List<IndexDdl.Column> columns, boolean unique) {
			return edit(t -> adapter.createIndex(t, name, columns, unique));
		}
		boolean dropIndex(String name) { return edit(t -> adapter.dropIndex(t, name)); }
	}

	private Target<?> target(DatabaseComponent db, String name, TableView.Binding binding) throws SQLException {
		var provider = db.tableProvider(name);
		if (provider == null || (binding != null && !binding.equals(db.getTableView(name).getBinding()))) {
			throw new StalePlanException(name);
		}
		var adapter = adapters.get(provider.type());
		if (adapter == null || adapter.provider() != provider) {
			throw new SQLFeatureNotSupportedException("No SQL adapter for " + provider.type(), "0A000");
		}
		return new Target<>(db, name, adapter);
	}

	private static String owner(DatabaseComponent db, String name) throws SQLException {
		try { return db.indexOwner(name); }
		catch (DatabaseComponent.AmbiguousIndexException e) { throw new SQLException(e.getMessage(), "42725", e); }
	}

	@Override public long apply(String table, TableView.Binding binding, StatementChanges changes) throws SQLException {
		return executeStatement(table, binding, ignored -> changes);
	}

	@Override public long executeStatement(String table, TableView.Binding binding,
			Function<DatabaseView, StatementChanges> evaluate) throws SQLException {
		return statement(db -> {
			var target = target(db, table, Objects.requireNonNull(binding));
			return target.apply(evaluate.apply(db.snapshot()));
		});
	}

	@Override public void createTable(String name, List<TableDdl.Column> columns, List<Integer> primaryKey,
			boolean ifNotExists) throws SQLException {
		statement(db -> {
			if (db.tableProvider(name) != null) {
				if (ifNotExists) return 0;
				throw new SQLException("Table already exists: " + name, "42P07");
			}
			var keys = primaryKey.isEmpty() ? List.of(0) : primaryKey;
			for (int i = 0; i < columns.size(); i++) {
				if (!columns.get(i).nullable() && !keys.contains(i)) {
					throw new SQLFeatureNotSupportedException("NOT NULL outside the primary key", "0A000");
				}
			}
			var names = columns.stream().map(TableDdl.Column::name).toArray(String[]::new);
			var types = columns.stream().map(TableDdl.Column::type).toArray(TableView.ColumnType[]::new);
			db.createTable(name, names, types, keys);
			return 0;
		});
	}

	@Override public void dropTable(String name, TableView.Binding binding, boolean ifExists) throws SQLException {
		statement(db -> {
			var table = db.getTableView(name);
			if (table == null) {
				if (ifExists) return 0;
				throw new SQLException("Unknown table " + name, "42P01");
			}
			if (!table.getBinding().equals(binding)) throw new StalePlanException(name);
			db.dropTable(name);
			return 0;
		});
	}

	@Override public void createIndex(String table, TableView.Binding binding, String name, List<IndexDdl.Column> columns,
			boolean unique, boolean ifNotExists) throws SQLException {
		statement(db -> {
			var target = target(db, table, Objects.requireNonNull(binding));
			if ((owner(db, name) != null || !target.createIndex(name, columns, unique)) && !ifNotExists) {
				throw new SQLException("Index already exists: " + name, "42P07");
			}
			return 0;
		});
	}

	@Override public void dropIndex(String name, boolean ifExists) throws SQLException {
		statement(db -> {
			var owner = owner(db, name);
			if ((owner == null || !target(db, owner, null).dropIndex(name)) && !ifExists) {
				throw new SQLException("Unknown index " + name, "42704");
			}
			return 0;
		});
	}

	@FunctionalInterface private interface Statement {
		long run(DatabaseComponent draft) throws SQLException;
	}

	private static final class Failure extends RuntimeException {
		private static final long serialVersionUID = 1L;
		Failure(SQLException cause) { super(cause); }
	}

	// A materialised SQL statement must never be replayed on a different root.
	private long statement(Statement action) throws SQLException {
		if (isReadOnly()) throw new SQLException("Database is read-only", "25006");
		try {
			return database.exclusive().transact(db -> {
				try { return action.run(db); }
				catch (SQLException e) { throw new Failure(e); }
			});
		} catch (Failure failure) {
			throw (SQLException) failure.getCause();
		} catch (DuplicateKeyException constraint) {
			throw new SQLIntegrityConstraintViolationException(constraint.getMessage(), "23000", constraint);
		} catch (UnsupportedOperationException unsupported) {
			throw new SQLFeatureNotSupportedException(unsupported.getMessage(), "0A000", unsupported);
		} catch (MergeConflictException conflict) {
			throw new SQLTransactionRollbackException("Concurrent database edit", "40001", conflict);
		}
	}
}
