package convex.db.calcite;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLTransactionRollbackException;
import java.util.Objects;

import convex.core.data.Strings;
import convex.db.lattice.DuplicateKeyException;
import convex.db.lattice.SQLDatabase;
import convex.db.lattice.TableView;
import convex.lattice.MergeConflictException;

/** The standard database stores each row under its first column. */
final class SQLDatabaseWriter implements DatabaseWriter {
	private final SQLDatabase database;

	SQLDatabaseWriter(SQLDatabase database) {
		this.database = database;
	}

	@Override
	public long apply(String table, TableView.Binding binding, StatementChanges changes) throws SQLException {
		try {
			if (changes.operation() == Operation.INSERT) {
				// Check uniqueness inside the atomic insert, including on a concurrent retry.
				long inserted = database.tables().insertNew(Strings.create(table),
					changes.rows().stream().map(RowChange::after).toList(), binding);
				if (inserted < 0) throw new StalePlanException(table);
				return inserted;
			}

			// A statement publishes only into the current working state. A database
			// merge here could silently accept a key acquired during validation.
			var draft = database.fork();
			var tables = draft.tables();
			if (!binding.equals(tables.getBinding(table))) throw new StalePlanException(table);
			long count = 0;
			for (var change : changes.rows()) {
				var oldKey = change.before().get(0);
				if (changes.operation() == Operation.DELETE) {
					if (tables.deleteByKey(table, oldKey)) count++;
					continue;
				}
				// SQL projections can lose the original CVM representation (e.g. ANY).
				// Use the converted values only for columns assigned by SET.
				var row = tables.selectByKey(table, oldKey);
				if (row == null) throw new SQLTransactionRollbackException("Row disappeared from " + table, "40001");
				for (int i : changes.targetColumns()) row = row.assoc(i, change.after().get(i));
				var newKey = row.get(0);
				// An in-place replacement must never create a competing tombstone.
				if (!Objects.equals(oldKey, newKey)) {
					if (tables.selectByKey(table, newKey) != null) throw new DuplicateKeyException(row);
					tables.deleteByKey(table, oldKey);
				}
				if (tables.insert(table, row)) count++;
			}
			if (count > 0) publish(draft, table, binding, changes);
			return count;
		} catch (DuplicateKeyException duplicate) {
			String message = "Unique constraint violation: duplicate key value violates the primary key of table \""
				+ table + "\": key (" + duplicate.getRow().get(0) + ") already exists";
			throw new SQLIntegrityConstraintViolationException(message, "23000", duplicate);
		}
	}

	private void publish(SQLDatabase draft, String table, TableView.Binding binding, StatementChanges changes) throws SQLException {
		try {
			draft.syncIfUnchanged();
		} catch (MergeConflictException conflict) {
			// Report a newly occupied destination just as we would during validation.
			// Never replay already evaluated SQL expressions against a newer state.
			var current = database.tables().getTableView(table);
			if (current == null || !binding.equals(current.getBinding())) throw new StalePlanException(table);
			if (changes.targetColumns().contains(0) && current instanceof TableView.Keyed keyed) {
				for (var change : changes.rows()) {
					var key = change.after().get(0);
					if (!Objects.equals(change.before().get(0), key) && keyed.selectByKey(key) != null) {
						throw new DuplicateKeyException(change.after());
					}
				}
			}
			throw new SQLTransactionRollbackException("Concurrent change while writing " + table, "40001", conflict);
		}
	}
}
