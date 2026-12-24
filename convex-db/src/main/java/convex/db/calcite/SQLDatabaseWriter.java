package convex.db.calcite;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.Objects;

import convex.core.data.Strings;
import convex.db.lattice.DuplicateKeyException;
import convex.db.lattice.SQLDatabase;
import convex.db.lattice.TableView;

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
				return database.tables().insertNew(Strings.create(table),
					changes.rows().stream().map(RowChange::after).toList());
			}

			// A separate statement fork keeps a late failure out of the enclosing
			// JDBC transaction. Only that transaction's owner can publish it.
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
				var row = change.after();
				var newKey = row.get(0);
				// An in-place replacement must never create a competing tombstone.
				if (!Objects.equals(oldKey, newKey)) {
					if (tables.selectByKey(table, newKey) != null) throw new DuplicateKeyException(row);
					tables.deleteByKey(table, oldKey);
				}
				if (tables.insert(table, row)) count++;
			}
			if (count > 0) draft.sync();
			return count;
		} catch (DuplicateKeyException duplicate) {
			String message = "Unique constraint violation: duplicate key value violates the primary key of table \""
				+ table + "\": key (" + duplicate.getRow().get(0) + ") already exists";
			throw new SQLIntegrityConstraintViolationException(message, "23000", duplicate);
		}
	}
}
