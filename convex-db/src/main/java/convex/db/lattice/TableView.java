package convex.db.lattice;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

import convex.core.data.ACell;
import convex.core.data.AVector;

/**
 * Logical rows and metadata from one state of a table. All access paths must
 * expose the same visible rows. No particular storage layout or order is required.
 */
public interface TableView {

	/** Logical SQL type identifier with optional precision and scale (-1 when absent). */
	interface ColumnType {
		String typeName();
		default int precision() { return -1; }
		default int scale() { return -1; }
	}

	/**
	 * Immutable plan identity. Equal bindings must have interchangeable column
	 * definitions, keys and value semantics. Do not capture a cursor or caller here.
	 */
	interface Binding {
		/** Column names in row order. */
		String[] columnNames();

		/** Logical column types in row order. */
		ColumnType[] columnTypes();

		/** Zero-based primary key columns in key order, or empty if none declared. */
		default List<Integer> primaryKey() { return List.of(); }

		/** Nullability guaranteed by this binding, in zero-based column order. */
		default boolean nullable(int column) { return !primaryKey().contains(column); }
	}

	/** Unspecified when a comparator has no equivalent SQL ordering. */
	enum Direction { ASC, DESC, UNSPECIFIED }
	/** Zero-based table column and its order within the index. */
	record IndexColumn(int ordinal, Direction direction) {}
	/** Snapshot metadata, separate from plan identity. Only an implicit primary key can be unnamed. */
	record IndexInfo(String name, boolean unique, boolean primary, List<IndexColumn> columns) {
		public IndexInfo {
			if (!primary && name == null) throw new IllegalArgumentException("Missing index name");
			columns = List.copyOf(columns);
		}
	}

	/** Declared indexes visible to this reader. Omit implementation-only key suffixes. */
	default List<IndexInfo> indexes() {
		var key = getBinding().primaryKey();
		if (key.isEmpty()) return List.of();
		return List.of(new IndexInfo(null, true, true,
				key.stream().map(i -> new IndexColumn(i, Direction.UNSPECIFIED)).toList()));
	}

	/** Definition against which a query can be planned. */
	Binding getBinding();

	/** Visits each visible row once, in unspecified order. */
	void forEachRow(Consumer<AVector<ACell>> action);

	/**
	 * Optional fast path for {@link TableChange#visitRows}. Given an equally
	 * bound, keyed view, report changes to visible rows by exact primary key.
	 * Return false before any callback to request the generic scan.
	 */
	default boolean tryVisitDifferences(TableView after, BiConsumer<AVector<ACell>, AVector<ACell>> visitor) {
		return false;
	}

	/** Visible row estimate for planning, or a negative value if unknown. */
	default long getRowCount() { return -1; }

	/**
	 * Exact number of visible rows in this view, as for SQL COUNT(*).
	 * Override when the snapshot carries an exact count with the same visibility
	 * and validation guarantees as {@link #forEachRow}.
	 */
	default long countRows() {
		long[] count = {0};
		forEachRow(row -> count[0]++);
		return count[0];
	}

	/** Whether any visible row matches. Providers can stop the scan at the first match. */
	default boolean anyRow(Predicate<AVector<ACell>> predicate) {
		boolean[] found = {false};
		forEachRow(row -> {
			if (!found[0]) found[0] = predicate.test(row);
		});
		return found[0];
	}

	/** Optional point lookup by scalar key or vector in declared composite key order. */
	interface Keyed extends TableView {
		/** The visible row with this logical key, or null if absent. */
		AVector<ACell> selectByKey(ACell key);
	}

	/**
	 * Optional equality access path. A table can use any subset of the supplied
	 * column constraints. A null value means IS NULL. Return false without
	 * visiting anything to request a scan. On success visit each candidate once,
	 * including every matching row. The caller checks the complete predicate.
	 */
	interface Indexed extends TableView {
		boolean tryCandidates(Map<Integer, ACell> equalities, Consumer<AVector<ACell>> action);

		/**
		 * Optional alternatives for a conjunction of column equalities. Literal
		 * nulls mean IS NULL. Parameters are column ordinals whose values are
		 * unknown until execution. Estimates must be cheap and side-effect free.
		 */
		default List<AccessPath> accessPaths(Map<Integer, ACell> literals, Set<Integer> parameters) {
			return List.of();
		}

		/**
		 * Try a planned path on this execution's view. Recheck availability and
		 * applicability, including parameter types. Returning false before
		 * visiting any rows requests a full scan. The name is only a hint.
		 */
		default boolean tryCandidates(String name, Map<Integer, ACell> equalities, Consumer<AVector<ACell>> action) {
			return tryCandidates(equalities, action);
		}
	}

	/**
	 * A provider-local name, expected candidate rows and total work in units
	 * of one row scanned. Estimates convey neither uniqueness nor a guaranteed
	 * result order. A prepared plan can run after the index has disappeared.
	 */
	record AccessPath(String name, double rows, double cost) {
		public AccessPath {
			if (name == null || name.isBlank() || !Double.isFinite(rows) || rows < 0
					|| !Double.isFinite(cost) || cost < 0) throw new IllegalArgumentException("Invalid access path");
		}
	}

	/** One side of a range. A null value denotes an unbound parameter during planning only. */
	record Bound(int column, boolean lower, boolean inclusive, ACell value) {}

	/** Required SQL ordering on a column, including null placement. */
	record Ordering(int column, boolean descending, boolean nullsFirst) {}

	/**
	 * Conjunctive constraints and required output order in table column ordinals.
	 * Equalities and parameters follow Indexed.accessPaths. The requested row
	 * count includes offset and is a costing hint only. Long.MAX_VALUE means all.
	 */
	record Scan(Map<Integer, ACell> equalities, Set<Integer> parameters, List<Bound> bounds,
			List<Ordering> order, long requestedRows) {}

	/** Exact matches in one snapshot, in the requested order. */
	interface Range {
		/** Exact number before pagination, independent of the costing hint. */
		long count();

		/**
		 * Visit from a zero-based match offset until the visitor returns false.
		 * Project the given column ordinals in order, including repeats. A null
		 * projection requests complete rows.
		 */
		void visit(long offset, List<Integer> projection, Predicate<AVector<ACell>> visitor);
	}

	/** Cost and repeatable, lazy traversal of rows in one snapshot. */
	record OrderedRows(AccessPath path, Iterable<AVector<ACell>> rows) {}

	/** Optional ordered or bounded access, independent of storage and Calcite. */
	interface Scannable extends TableView {
		/**
		 * Optional pull-based scan for joins. Return every visible row once in
		 * the required order, or null if unavailable. Empty order allows any
		 * order. Projection follows Range.visit. Planning reads only the path,
		 * so defer row access until iteration and do not sort to satisfy this.
		 */
		default OrderedRows orderedRows(List<Ordering> order, List<Integer> projection) { return null; }

		/** Every alternative must be able to deliver the requested order. */
		List<AccessPath> accessPaths(Scan request);

		/**
		 * Visit each candidate once in the required order, stopping when the
		 * visitor returns false. Include every matching row. Return true even
		 * for an empty run or early stop. Return false before visiting anything
		 * if this snapshot cannot provide the planned path and order.
		 */
		boolean tryScan(String name, Scan request, Predicate<AVector<ACell>> visitor);

		/**
		 * Optional exact match range for a fully bound request. All equalities,
		 * bounds and ordering must hold, with no residual filtering. A non-negative
		 * nonNullColumn additionally excludes nulls in that column (for MIN/MAX).
		 * Return null if the snapshot cannot guarantee this.
		 */
		default Range exactRange(Scan request, int nonNullColumn) { return null; }
	}
}
