package convex.db.calcite;

import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.TableView;

/**
 * Optional DML capability mounted alongside a database view. Each invocation
 * represents one SQL statement, including one that matched no rows.
 * Implementations decide how to identify rows and enforce constraints.
 */
@FunctionalInterface
public interface DatabaseWriter {

	/**
	 * A database that can evaluate an entire statement on a private draft.
	 * Used only when this exact object supplies both the view and the write
	 * grant. Evaluate once on the draft and commit the result atomically.
	 */
	interface Transactional extends DatabaseWriter, DatabaseView {
		long executeStatement(String table, TableView.Binding binding,
				Function<DatabaseView, StatementChanges> evaluate) throws SQLException;
	}

	enum Operation { INSERT, UPDATE, DELETE }

	/**
	 * Complete logical rows in column order. Only INSERT lacks a before row and
	 * only DELETE lacks an after row. A null cell within a row is SQL NULL.
	 */
	record RowChange(AVector<ACell> before, AVector<ACell> after) {}

	/**
	 * Materialised changes for one execution. They capture neither the query
	 * predicate nor any earlier reads that informed the caller's decision.
	 * UPDATE targets are zero-based column ordinals in SET
	 * order, including assignments that preserve the value. Other operations
	 * have an empty target list.
	 */
	record StatementChanges(Operation operation, List<Integer> targetColumns, List<RowChange> rows) {
		public StatementChanges {
			Objects.requireNonNull(operation);
			targetColumns = List.copyOf(targetColumns);
			rows = List.copyOf(rows);
		}
	}

	/**
	 * Apply all changes atomically to the same state the mounted view reads.
	 * Check the binding and any constraints against the state being changed.
	 * On failure leave that state unchanged, even inside a caller-owned draft.
	 * The caller retains control of its enclosing transaction. Signal a
	 * serialization failure with SQLSTATE 40001 so the caller can restart the
	 * entire decision. The adapter does not retry the statement on a conflict.
	 *
	 * @param table resolved table name
	 * @param binding immutable definition used to plan and convert these rows
	 * @param changes typed inputs materialised once by Calcite
	 * @return affected row count
	 * @throws SQLException on refusal or failure, with the applicable SQLSTATE
	 */
	long apply(String table, TableView.Binding binding, StatementChanges changes) throws SQLException;
}
