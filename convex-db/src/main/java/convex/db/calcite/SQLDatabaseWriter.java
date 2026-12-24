package convex.db.calcite;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLTransactionRollbackException;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import convex.core.data.Strings;
import convex.db.calcite.DatabaseWriter.Operation;
import convex.db.calcite.DatabaseWriter.RowChange;
import convex.db.calcite.DatabaseWriter.StatementChanges;
import convex.db.lattice.DuplicateKeyException;
import convex.db.lattice.SQLDatabase;
import convex.db.lattice.SQLSchema;
import convex.db.lattice.TableView;

/** One execution against the standard database, whose first column identifies the row. */
final class SQLDatabaseWriter {
	private final String table;
	private final TableView.Binding binding;
	private StatementChanges changes;

	SQLDatabaseWriter(String table, TableView.Binding binding) {
		this.table = table;
		this.binding = binding;
	}

	long execute(SQLDatabase database, Function<SQLDatabase, StatementChanges> evaluate) throws SQLException {
		try {
			return database.transactExclusively(draft -> {
				changes = evaluate.apply(draft);
				return apply(draft.tables());
			});
		} catch (SQLDatabase.Conflict conflict) {
			// A parent or reentrant edit bypassed the claim. Classify it using
			// the actual destination at the failed commit, never a subsequent read.
			var current = conflict.destination().getTableView(table);
			if (current == null || !binding.equals(current.getBinding())) throw new StalePlanException(table);
			if (changes != null && current instanceof TableView.Keyed keyed) {
				for (var change : changes.rows()) {
					if (needsKey(change) && keyed.selectByKey(change.after().get(0)) != null) {
						throw duplicate(change.after().get(0), conflict);
					}
				}
			}
			throw new SQLTransactionRollbackException("Concurrent change while writing " + table, "40001", conflict);
		} catch (DuplicateKeyException duplicate) {
			throw duplicate(duplicate.getRow().get(0), duplicate);
		}
	}

	private static boolean needsKey(RowChange row) {
		return row.after() != null && (row.before() == null || !Objects.equals(row.before().get(0), row.after().get(0)));
	}

	private long apply(SQLSchema tables) {
		var name = Strings.create(table);
		if (changes.operation() == Operation.INSERT) {
			return tables.insertNew(name, changes.rows().stream().map(RowChange::after).toList());
		}

		// Check destinations against the original state before vacating any keys.
		// insertNew also catches two moves to the same previously unused key.
		if (changes.targetColumns().contains(0)) {
			for (var change : changes.rows()) {
				if (needsKey(change) && tables.selectByKey(name, change.after().get(0)) != null) {
					throw new DuplicateKeyException(change.after());
				}
			}
		}
		for (var change : changes.rows()) {
			var key = change.before().get(0);
			if (changes.operation() == Operation.DELETE) {
				tables.deleteByKey(name, key);
			} else if (needsKey(change)) {
				tables.deleteByKey(name, key);
				tables.insertNew(name, List.of(change.after()));
			} else {
				tables.insert(name, change.after());
			}
		}
		return changes.rows().size();
	}

	private SQLException duplicate(Object key, Throwable cause) {
		return new SQLIntegrityConstraintViolationException("Unique constraint violation: duplicate primary key " + key + " in " + table, "23000", cause);
	}
}
