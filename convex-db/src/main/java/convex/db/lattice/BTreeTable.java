package convex.db.lattice;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AOrderedTree;
import convex.core.data.AVector;
import convex.core.data.OrderedTrees;
import convex.core.data.VectorComparator;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.ALatticeComponent;
import convex.lattice.BTreeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.DefaultCursor;
import convex.lattice.cursor.Transactions;

/**
 * Experimental application-owned table with one primary and one secondary B-tree.
 * The stored vector holds both roots. Reopen trusted state with the same immutable
 * binding, column and stable comparators. The application supplies cells of the
 * declared column types and chooses how to reconcile whole tables.
 *
 * <p>Each edit publishes both roots together. Use {@link #view()} for a consistent
 * read, including when mounting the table through a {@link DatabaseView}.
 * This is a custom table format, separate from {@link SQLTable}.</p>
 */
public final class BTreeTable extends ALatticeComponent<AVector<ACell>>
		implements TransactionalComponent<AVector<ACell>, BTreeTable> {

	private static final AVector<ACell> EMPTY = Vectors.create(Vectors.empty(), Vectors.empty());

	private record Definition(TableView.Binding binding, int width, int column,
			Comparator<ACell> primary, VectorComparator secondary) {}

	private final Definition definition;

	/**
	 * Binds a table without reading or creating it. The first column is the
	 * non-null primary key. The secondary order must handle nil if the indexed
	 * column is nullable. Both orders must accept the corresponding cell types.
	 *
	 * @param secondaryColumn zero-based ordinal of a non-primary column
	 */
	public BTreeTable(AForkableCursor<AVector<ACell>> cursor, TableView.Binding binding,
			Comparator<ACell> primaryOrder, int secondaryColumn, Comparator<? extends ACell> secondaryOrder) {
		super(cursor);
		int width = binding.columnNames().length;
		if (binding.columnTypes().length != width || !binding.primaryKey().equals(List.of(0))) {
			throw new IllegalArgumentException("Expected matching columns and types with primary key [0]");
		}
		if (secondaryColumn <= 0 || secondaryColumn >= width) {
			throw new IllegalArgumentException("Expected a secondary column in 1.." + (width - 1));
		}
		definition = new Definition(binding, width, secondaryColumn, primaryOrder,
				VectorComparator.of(secondaryOrder, primaryOrder));
	}

	private BTreeTable(AForkableCursor<AVector<ACell>> cursor, Definition definition) {
		super(cursor);
		this.definition = definition;
	}

	@Override public BTreeTable rebind(AForkableCursor<AVector<ACell>> cursor) {
		return new BTreeTable(cursor, definition);
	}

	@Override public BTreeTable snapshot() { return rebind(storage.snapshot()); }
	@Override public BTreeTable fork() { return rebind(storage.fork()); }

	@Override
	public <R> R runTransaction(boolean exclusive, Function<? super BTreeTable, ? extends R> action) {
		// Supply both child locations on the private draft, even on the first insert.
		var target = DefaultCursor.create(storage, EMPTY);
		Function<AForkableCursor<AVector<ACell>>, R> attempt = cursor -> action.apply(rebind(cursor));
		return exclusive ? Transactions.transactExclusively(target, attempt, reconciler())
				: Transactions.transact(target, attempt, reconciler());
	}

	private BTreeComponent<ACell, AVector<ACell>> primary() {
		return new BTreeComponent<>(storage.path(CVMLong.ZERO), definition.primary);
	}

	private BTreeComponent<AVector<ACell>, ACell> secondary() {
		return new BTreeComponent<>(storage.path(CVMLong.ONE), definition.secondary);
	}

	private AVector<ACell> indexKey(AVector<ACell> row) {
		return Vectors.create(row.get(definition.column), row.get(0));
	}

	/** Inserts a new row, throwing {@link DuplicateKeyException} for an occupied key. */
	public void insert(AVector<ACell> row) {
		write(row, true);
	}

	/** Inserts or replaces the row with this primary key, returning its previous value. */
	public AVector<ACell> put(AVector<ACell> row) {
		return write(row, false);
	}

	private AVector<ACell> write(AVector<ACell> row, boolean newOnly) {
		if (row == null || row.count() != definition.width || row.get(0) == null) {
			throw new InvalidRowException("Expected " + definition.width + " columns and a non-null primary key");
		}
		ACell key = row.get(0);
		return transact(draft -> {
			var previous = draft.primary().put(key, row);
			if (previous != null) {
				// A comparator alias must not silently replace a different logical key.
				if (newOnly || !key.equals(previous.get(0))) throw new DuplicateKeyException(row);
				if (Objects.equals(previous.get(definition.column), row.get(definition.column))) return previous;
			}
			var index = draft.secondary();
			if (previous != null) index.remove(indexKey(previous));
			index.put(indexKey(row), null);
			return previous;
		});
	}

	/** Removes the row with this logical primary key, returning false for a miss. */
	public boolean deleteByKey(ACell key) {
		if (key == null) return false;
		return transact(draft -> {
			var rows = draft.primary();
			var row = rows.get(key);
			if (row == null || !key.equals(row.get(0))) return false;
			rows.remove(key);
			draft.secondary().remove(indexKey(row));
			return true;
		});
	}

	/** Captures both indexes at the same instant. */
	public View view() {
		return new View(snapshot());
	}

	/** Read-only table snapshot. The ordered trees can also be scanned directly. */
	public static final class View implements TableView.Keyed {
		// Bind the roots lazily. A primary lookup need not fetch the secondary tree.
		private final BTreeTable fixed;

		private View(BTreeTable fixed) { this.fixed = fixed; }

		@Override public Binding getBinding() { return fixed.definition.binding; }
		@Override public long getRowCount() { return primary().count(); }

		/** Primary key to complete row, in primary order. */
		public AOrderedTree<ACell, AVector<ACell>> primary() { return fixed.primary().tree(); }

		/** [Indexed value, primary key] to nil, in secondary then primary order. */
		public AOrderedTree<AVector<ACell>, ACell> secondary() { return fixed.secondary().tree(); }

		@Override public void forEachRow(Consumer<AVector<ACell>> action) {
			primary().forEach((key, row) -> action.accept(row));
		}

		@Override public AVector<ACell> selectByKey(ACell key) {
			if (key == null) return null;
			var row = primary().get(key);
			return row != null && key.equals(row.get(0)) ? row : null;
		}

		/** Visits rows equivalent under the secondary comparator, in primary key order. */
		public void forEachMatch(ACell value, Consumer<AVector<ACell>> action) {
			var rows = primary();
			OrderedTrees.forEachPrefix(secondary(), Vectors.create(value), (key, ignored) ->
					action.accept(rows.get(key.get(1))));
		}
	}
}
