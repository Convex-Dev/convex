package convex.db.calcite;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTransactionRollbackException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.db.lattice.BTreeTable;
import convex.db.lattice.BTreeTableProvider;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.DuplicateKeyException;
import convex.db.lattice.TableView;
import convex.lattice.MergeConflictException;

/**
 * Mounts application-owned B-tree tables for SQL reads and optional DML.
 * The supplied names are fixed. Use the same instance as view and writer
 * with ConvexDriver.connectView to enable writes. Pass it as the index DDL
 * capability to manage SQL indexes. Share one instance per mutable schema
 * to coordinate index names across tables. The application controls
 * the surrounding transaction and publication across tables.
 */
public final class BTreeDatabaseView implements DatabaseView, DatabaseWriter, IndexDdl {
	/** SQL operations for a catalogue's standard table provider. */
	public static final SqlTableAdapter<BTreeTable> ADAPTER = new SqlTableAdapter<>() {
		@Override public BTreeTableProvider provider() { return BTreeTableProvider.INSTANCE; }

		@Override public long apply(BTreeTable table, String name, StatementChanges changes) throws SQLException {
			return BTreeDatabaseView.apply(table, name, table.view().getBinding(), changes);
		}

		@Override public boolean createIndex(BTreeTable table, String name, List<IndexDdl.Column> columns,
				boolean unique) throws SQLException {
			return BTreeDatabaseView.createIndex(table, name, columns, unique);
		}

		@Override public boolean dropIndex(BTreeTable table, String name) { return table.dropIndex(name); }
	};

	private final Map<String, BTreeTable> tables;

	public BTreeDatabaseView(Map<String, BTreeTable> tables) {
		this.tables = Map.copyOf(tables);
	}

	@Override public String[] getTableNames() { return tables.keySet().toArray(String[]::new); }

	/** Independent table roots remain independent. Pin each once, on first use. */
	@Override public DatabaseView forQuery() {
		return new DatabaseView() {
			private final Map<String, BTreeTable.View> reads = new java.util.concurrent.ConcurrentHashMap<>();
			@Override public String[] getTableNames() { return BTreeDatabaseView.this.getTableNames(); }
			@Override public TableView getTableView(String name) {
				return reads.computeIfAbsent(name, BTreeDatabaseView.this::getTableView);
			}
		};
	}

	@Override public BTreeTable.View getTableView(String name) {
		var table = tables.get(name);
		return table == null ? null : table.view();
	}

	// The catalogue lives with each table. Serialize schema name checks and
	// edits on this mount, without a separate registry to recover on reopen.
	private BTreeTable owner(String name) throws SQLException {
		BTreeTable found = null;
		for (var table : tables.values()) {
			if (!table.view().indexNames().contains(name)) continue;
			if (found != null) throw new SQLException("Ambiguous index " + name, "42725");
			found = table;
		}
		return found;
	}

	@Override public synchronized void createIndex(String table, TableView.Binding binding, String name,
			List<Column> columns, boolean unique, boolean ifNotExists) throws SQLException {
		var target = tables.get(table);
		if (target == null || !binding.equals(target.view().getBinding())) throw new StalePlanException(table);
		try {
			if ((owner(name) != null || !createIndex(target, name, columns, unique)) && !ifNotExists) {
				throw new SQLException("Index already exists: " + name, "42P07");
			}
		} catch (DuplicateKeyException constraint) {
			throw new SQLIntegrityConstraintViolationException(constraint.getMessage(), "23000", constraint);
		} catch (UnsupportedOperationException unsupported) {
			throw new SQLFeatureNotSupportedException(unsupported.getMessage(), "0A000", unsupported);
		} catch (MergeConflictException conflict) {
			throw new SQLTransactionRollbackException("Concurrent index change", "40001", conflict);
		}
	}

	/** Apply resolved SQL columns to a B-tree table on the caller's draft. */
	public static boolean createIndex(BTreeTable target, String name, List<Column> columns, boolean unique) throws SQLException {
		var names = Arrays.asList(target.view().getBinding().columnNames());
		var orders = new ArrayList<BTreeTable.Order>();
		for (var column : columns) {
			int ordinal = names.indexOf(column.name());
			if (ordinal < 0) throw new SQLException("Unknown column " + column.name(), "42703");
			orders.add(new BTreeTable.Order(ordinal, column.descending()));
		}
		return target.createIndex(name, unique, orders);
	}

	@Override public synchronized void dropIndex(String name, boolean ifExists) throws SQLException {
		var target = owner(name);
		try {
			if ((target == null || !target.dropIndex(name)) && !ifExists) {
				throw new SQLException("Unknown index " + name, "42704");
			}
		} catch (UnsupportedOperationException unsupported) {
			throw new SQLFeatureNotSupportedException(unsupported.getMessage(), "0A000", unsupported);
		} catch (MergeConflictException conflict) {
			throw new SQLTransactionRollbackException("Concurrent index change", "40001", conflict);
		}
	}

	@Override public long apply(String name, TableView.Binding binding, StatementChanges changes) throws SQLException {
		var table = tables.get(name);
		if (table == null) throw new StalePlanException(name);
		return apply(table, name, binding, changes);
	}

	/** Apply one SQL statement to a B-tree table, including a private database draft. */
	public static long apply(BTreeTable table, String name, TableView.Binding binding, StatementChanges changes) throws SQLException {
		try {
			return table.exclusive().transact(draft -> {
				var original = draft.view();
				if (!binding.equals(original.getBinding())) throw new StalePlanException(name);
				if (changes.rows().size() > 1) return applyBatch(draft, original, changes);
				for (var change : changes.rows()) {
					var before = change.before();
					var after = change.after();
					var oldKey = before == null ? null : draft.primaryKey(before);
					var newKey = after == null ? null : draft.primaryKey(after);
					if (before != null && !before.equals(original.selectByKey(oldKey))) {
						throw new MergeConflictException("Row changed during statement");
					}
					if (after != null && newKey == null) throw new NullKey();
					if (before == null) {
						draft.insert(after);
					} else if (after == null) {
						draft.deleteByKey(oldKey);
					} else if (oldKey.equals(newKey)) {
						draft.put(after);
					} else {
						// A move cannot reuse a key vacated earlier in this statement.
						if (original.selectByKey(newKey) != null) throw new DuplicateKeyException(after, newKey);
						draft.deleteByKey(oldKey);
						draft.insert(after);
					}
				}
				return (long) changes.rows().size();
			});
		} catch (DuplicateKeyException | NullKey constraint) {
			throw new SQLIntegrityConstraintViolationException(constraint.getMessage(), "23000", constraint);
		} catch (MergeConflictException conflict) {
			throw new SQLTransactionRollbackException("Concurrent change to " + name, "40001", conflict);
		}
	}

	// Validate the statement against the original snapshot before changing
	// any keys. A moved key must be free even when another row will vacate it.
	private static long applyBatch(BTreeTable draft, BTreeTable.View original, StatementChanges changes) {
		var remove = new ArrayList<ACell>();
		var write = new ArrayList<AVector<ACell>>();
		var targets = new HashSet<ACell>();
		for (var change : changes.rows()) {
			var before = change.before();
			var after = change.after();
			var oldKey = before == null ? null : draft.primaryKey(before);
			if (before != null && !before.equals(original.selectByKey(oldKey))) {
				throw new MergeConflictException("Row changed during statement");
			}
			if (after == null) {
				remove.add(oldKey);
				continue;
			}
			var key = draft.primaryKey(after);
			if (key == null) throw new NullKey();
			if (before != null) {
				if (!targets.add(key)) throw new DuplicateKeyException(after, key);
				if (!key.equals(oldKey)) {
					if (original.primary().getEntry(key) != null) throw new DuplicateKeyException(after, key);
					remove.add(oldKey);
				}
			}
			write.add(after);
		}
		if (!remove.isEmpty()) draft.deleteAll(remove);
		if (changes.operation() == Operation.INSERT) draft.insertAll(write);
		else if (!write.isEmpty()) draft.putAll(write);
		return changes.rows().size();
	}

	private static final class NullKey extends IllegalArgumentException {
		private static final long serialVersionUID = 1L;
		NullKey() { super("Primary key cannot be null"); }
	}
}
