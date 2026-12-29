package convex.db.calcite;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLTransactionRollbackException;
import java.util.Map;

import convex.db.lattice.BTreeTable;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.DuplicateKeyException;
import convex.db.lattice.TableView;
import convex.lattice.MergeConflictException;

/**
 * Mounts application-owned B-tree tables for SQL reads and optional DML.
 * The supplied names are fixed. Use the same instance as view and writer
 * with ConvexDriver.connectView to enable writes. The application controls
 * the surrounding transaction and publication across tables.
 */
public final class BTreeDatabaseView implements DatabaseView, DatabaseWriter {
	private final Map<String, BTreeTable> tables;

	public BTreeDatabaseView(Map<String, BTreeTable> tables) {
		this.tables = Map.copyOf(tables);
	}

	@Override public String[] getTableNames() { return tables.keySet().toArray(String[]::new); }

	@Override public BTreeTable.View getTableView(String name) {
		var table = tables.get(name);
		return table == null ? null : table.view();
	}

	@Override public long apply(String name, TableView.Binding binding, StatementChanges changes) throws SQLException {
		var table = tables.get(name);
		if (table == null) throw new StalePlanException(name);
		try {
			return table.exclusive().transact(draft -> {
				var original = draft.view();
				if (!binding.equals(original.getBinding())) throw new StalePlanException(name);
				for (var change : changes.rows()) {
					var before = change.before();
					var after = change.after();
					if (before != null && !before.equals(original.selectByKey(before.get(0)))) {
						throw new MergeConflictException("Row changed during statement");
					}
					if (after != null && after.get(0) == null) throw new NullKey();
					if (before == null) {
						draft.insert(after);
					} else if (after == null) {
						draft.deleteByKey(before.get(0));
					} else if (before.get(0).equals(after.get(0))) {
						draft.put(after);
					} else {
						draft.deleteByKey(before.get(0));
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

	private static final class NullKey extends IllegalArgumentException {
		private static final long serialVersionUID = 1L;
		NullKey() { super("Primary key cannot be null"); }
	}
}
