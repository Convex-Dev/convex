package convex.db.lattice;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLTransactionRollbackException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.db.calcite.DatabaseWriter;
import convex.db.calcite.IndexDdl;
import convex.db.calcite.StalePlanException;
import convex.db.calcite.TableDdl;
import convex.lattice.AMapComponent;
import convex.lattice.MergeConflictException;
import convex.lattice.TransactionalComponent;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.DefaultCursor;
import convex.lattice.cursor.Transactions;

/**
 * A catalogue of independently typed tables under one transaction boundary.
 * Each name maps to [versioned provider type, definition, state]. The last
 * two cells belong to that provider. Reopen trusted values with the same
 * providers. No application-wide registry, signing or replication is implied.
 *
 * <p>The default reconciliation rejects concurrent edits to the database.
 * Use a database draft for decisions spanning tables and sync a fork only
 * when the complete result is ready. SQL grants are independent at mount time.
 */
public final class DatabaseComponent extends AMapComponent<AString, AVector<ACell>, AHashMap<AString, AVector<ACell>>>
		implements TransactionalComponent<AHashMap<AString, AVector<ACell>>, DatabaseComponent>,
		DatabaseView.Forkable, DatabaseWriter.Transactional, IndexDdl, TableDdl {

	private final Map<String, TableProvider<?, ?>> providers;

	/** Standalone empty database with the standard B-tree provider and any additional formats. */
	public static DatabaseComponent create(TableProvider<?, ?>... additional) {
		return new DatabaseComponent(Cursors.root(Maps.empty()), additional);
	}

	/** Bind without reading or materialising storage. Type names must be unique within the database. */
	public DatabaseComponent(AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor, TableProvider<?, ?>... additional) {
		super(cursor);
		var types = new HashMap<String, TableProvider<?, ?>>();
		types.put(BTreeTableProvider.INSTANCE.type(), BTreeTableProvider.INSTANCE);
		types.put(BTreeTableProvider.LEGACY_TYPE, BTreeTableProvider.INSTANCE);
		for (var provider : additional) {
			if (provider.type().isBlank() || types.put(provider.type(), provider) != null) {
				throw new IllegalArgumentException("Invalid or duplicate table type " + provider.type());
			}
		}
		providers = Map.copyOf(types);
	}

	private DatabaseComponent(AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor, Map<String, TableProvider<?, ?>> providers) {
		super(cursor);
		this.providers = providers;
	}

	@Override protected AHashMap<AString, AVector<ACell>> createContainer() { return Maps.empty(); }

	@Override protected AHashMap<AString, AVector<ACell>> requireMap(ACell value) {
		if (value == null) return null;
		AHashMap<AString, AVector<ACell>> catalogue = RT.ensureHashMap(value);
		if (catalogue == null) throw new IllegalStateException("Expected a database catalogue");
		return catalogue;
	}

	@Override public DatabaseComponent rebind(AForkableCursor<AHashMap<AString, AVector<ACell>>> cursor) {
		return new DatabaseComponent(cursor, providers);
	}

	@Override public DatabaseComponent fork() { return rebind(storage.fork()); }
	@Override public DatabaseComponent snapshot() { return rebind(storage.snapshot()); }
	@Override public DatabaseComponent forQuery() { return snapshot(); }
	@Override public boolean isReadOnly() { return storage.isReadOnly(); }

	/** Observe committed changes as fixed database snapshots with this binding's providers. */
	@Override public Watcher<DatabaseComponent> getWatcher() { return Watcher.create(storage, this::rebind); }

	/** A lazy parent can supply an absent catalogue. Only a changed attempt creates it. */
	@Override public <R> R runTransaction(boolean exclusive, Function<? super DatabaseComponent, ? extends R> action) {
		var target = DefaultCursor.create(storage, createContainer());
		Function<AForkableCursor<AHashMap<AString, AVector<ACell>>>, R> attempt = cursor -> {
			var draft = rebind(cursor);
			R result = action.apply(draft);
			draft.syncChildren();
			return result;
		};
		return exclusive ? Transactions.transactExclusively(target, attempt, reconciler())
				: Transactions.transact(target, attempt, reconciler());
	}

	@Override public String[] getTableNames() {
		var catalogue = get();
		return catalogue == null ? new String[0] : catalogue.keySet().stream().map(Object::toString).toArray(String[]::new);
	}

	private TableProvider<?, ?> provider(AVector<ACell> record) {
		if (record.count() != 3 || !(record.get(0) instanceof AString id)) {
			throw new IllegalStateException("Invalid table descriptor");
		}
		var provider = providers.get(id.toString());
		if (provider == null) throw new IllegalStateException("Unregistered table type " + id);
		return provider;
	}

	private record Open<T>(TableProvider<?, T> provider, T table) {
		TableView view() { return provider.view(table); }
		Set<String> indexNames() { return provider.indexNames(table); }
		long apply(String name, StatementChanges changes) throws SQLException { return provider.apply(table, name, changes); }
		boolean createIndex(String name, List<IndexDdl.Column> columns, boolean unique) throws SQLException {
			return provider.createIndex(table, name, columns, unique);
		}
		boolean dropIndex(String name) throws SQLException { return provider.dropIndex(table, name); }
	}

	private static <T> Open<T> open(TableProvider<?, T> provider, AForkableCursor<AVector<ACell>> record) {
		return new Open<>(provider, provider.open(record.path(CVMLong.ONE), record.path(CVMLong.TWO)));
	}

	private Open<?> read(AVector<ACell> record) {
		return open(provider(record), Cursors.immutable(record));
	}

	@Override public TableView getTableView(String name) {
		var record = get(Strings.create(name));
		return record == null ? null : read(record).view();
	}

	/** Create a standard B-tree table. Column zero must have a supported SQL order. */
	public boolean createTable(String name, String[] names, TableView.ColumnType[] types) {
		return createTable(name, names, types, List.of(0));
	}

	/** Create a B-tree table with non-null primary columns in the specified order. */
	public boolean createTable(String name, String[] names, TableView.ColumnType[] types, List<Integer> primaryKey) {
		return createTable(name, BTreeTableProvider.INSTANCE, BTreeTableProvider.definition(names, types, primaryKey));
	}

	/** Install a new empty table if absent, checking its definition on the private draft. */
	public boolean createTable(String name, TableProvider<?, ?> provider, ACell definition) {
		if (name.isEmpty() || providers.get(provider.type()) != provider) throw new IllegalArgumentException("Invalid name or provider");
		var key = Strings.create(name);
		return exclusive().transact(db -> {
			if (db.containsKey(key)) return false;
			AVector<ACell> record = Vectors.of(provider.type(), definition, null);
			var opened = db.read(record);
			Objects.requireNonNull(opened.view().getBinding(), "Missing table binding");
			db.checkNames(name, opened.indexNames());
			db.put(key, record);
			return true;
		});
	}

	/** Remove the table, its definition and all its index names together. */
	public boolean dropTable(String name) {
		return remove(Strings.create(name)) != null;
	}

	/** Run native table operations on one private draft. Retained handles cannot edit the published database. */
	public <T> void edit(String name, TableProvider<?, T> provider, Consumer<? super T> action) {
		Objects.requireNonNull(action);
		transactTable(name, provider, table -> {
			action.accept(table);
			return null;
		});
	}

	/**
	 * Run a native operation and return its result after a successful commit.
	 * The database claims its working storage and invokes the operation at most
	 * once. An enclosing optimistic transaction can repeat the entire decision.
	 * Use the handle only during this call. On a fork the result stays local.
	 */
	public <T, R> R transactTable(String name, TableProvider<?, T> provider, Function<? super T, ? extends R> action) {
		Objects.requireNonNull(action);
		var key = Strings.create(name);
		return exclusive().transact(db -> {
			var record = db.get(key);
			if (record == null || db.provider(record) != provider) throw new IllegalArgumentException("Missing or incompatible table " + name);
			var target = open(provider, db.entry(key));
			var previous = Set.copyOf(target.indexNames());
			R result = action.apply(target.table);
			var names = db.read(db.get(key)).indexNames();
			if (!previous.containsAll(names)) db.checkNames(name, names);
			return result;
		});
	}

	private void checkNames(String table, Set<String> names) {
		if (names.isEmpty()) return;
		for (String other : getTableNames()) {
			if (other.equals(table)) continue;
			var reserved = read(get(Strings.create(other))).indexNames();
			for (String index : names) {
				if (reserved.contains(index)) throw new IllegalArgumentException("Index already exists: " + index);
			}
		}
	}

	private String owner(String index) throws SQLException {
		String owner = null;
		for (String name : getTableNames()) {
			if (!read(get(Strings.create(name))).indexNames().contains(index)) continue;
			if (owner != null) throw new SQLException("Ambiguous index " + index, "42725");
			owner = name;
		}
		return owner;
	}

	private Open<?> target(String name, TableView.Binding binding) {
		var key = Strings.create(name);
		var record = get(key);
		if (record == null) throw new StalePlanException(name);
		var target = open(provider(record), entry(key));
		if (binding != null && !binding.equals(target.view().getBinding())) throw new StalePlanException(name);
		return target;
	}

	@Override public long apply(String table, TableView.Binding binding, StatementChanges changes) throws SQLException {
		return executeStatement(table, binding, ignored -> changes);
	}

	@Override public long executeStatement(String table, TableView.Binding binding,
			Function<DatabaseView, StatementChanges> evaluate) throws SQLException {
		return statement(db -> {
			var target = db.target(table, Objects.requireNonNull(binding));
			return target.apply(table, evaluate.apply(db.snapshot()));
		});
	}

	@Override public void createTable(String name, List<TableDdl.Column> columns, List<Integer> primaryKey,
			boolean ifNotExists) throws SQLException {
		statement(db -> {
			if (db.containsKey(Strings.create(name))) {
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
			var target = db.target(table, Objects.requireNonNull(binding));
			if ((db.owner(name) != null || !target.createIndex(name, columns, unique)) && !ifNotExists) {
				throw new SQLException("Index already exists: " + name, "42P07");
			}
			return 0;
		});
	}

	@Override public void dropIndex(String name, boolean ifExists) throws SQLException {
		statement(db -> {
			var owner = db.owner(name);
			if ((owner == null || !db.target(owner, null).dropIndex(name)) && !ifExists) {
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
		if (storage.isReadOnly()) throw new SQLException("Database is read-only", "25006");
		try {
			return exclusive().transact(db -> {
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
