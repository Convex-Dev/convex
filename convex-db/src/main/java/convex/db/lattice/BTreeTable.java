package convex.db.lattice;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AOrderedTree;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.BTree;
import convex.core.data.MapEntry;
import convex.core.data.Maps;
import convex.core.data.OrderedTrees;
import convex.core.data.Strings;
import convex.core.data.VectorComparator;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.ALatticeComponent;
import convex.lattice.BTreeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.DefaultCursor;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Transactions;

/**
 * Application-owned table with a primary tree and named secondary B-trees.
 * The stored vector holds the primary root, named secondary roots and an
 * optional catalogue of indexes created at runtime. Reopen trusted state
 * with the same immutable binding, application-defined indexes and stable
 * comparators. The application supplies cells of the declared column types
 * and chooses how to reconcile whole tables.
 *
 * <p>Each edit publishes all roots together. Use {@link #view()} for a consistent
 * read, including when mounting the table through a {@link DatabaseView}.
 * This is a custom table format, separate from {@link SQLTable}.</p>
 */
public final class BTreeTable extends ALatticeComponent<AVector<ACell>>
		implements BulkTable, TransactionalComponent<AVector<ACell>, BTreeTable> {

	/** Zero-based column and its order, including the desired ordering of nulls. */
	public record Column(int ordinal, Comparator<? extends ACell> order) {
		public Column { Objects.requireNonNull(order); }
	}

	/** Ordered columns of a secondary index. Unique indexes treat nulls as distinct. */
	public record Index(String name, boolean unique, List<Column> columns) {
		public Index {
			if (name.isBlank() || columns.isEmpty()) throw new IllegalArgumentException("Expected index name and columns");
			columns = List.copyOf(columns);
			var seen = new HashSet<Integer>();
			for (var column : columns) {
				if (column.ordinal < 0 || !seen.add(column.ordinal)) throw new IllegalArgumentException("Invalid index column");
			}
		}

		public Index(String name, Column... columns) { this(name, false, List.of(columns)); }

		@SuppressWarnings("unchecked")
		VectorComparator order(Comparator<ACell> primary) {
			Comparator<? extends ACell>[] orders = (Comparator<? extends ACell>[]) new Comparator<?>[columns.size() + 1];
			for (int i = 0; i < columns.size(); i++) orders[i] = columns.get(i).order;
			orders[columns.size()] = primary;
			return VectorComparator.of(orders);
		}

		AVector<ACell> key(AVector<ACell> row, ACell primaryKey) {
			ACell[] parts = new ACell[columns.size() + 1];
			for (int i = 0; i < columns.size(); i++) parts[i] = row.get(columns.get(i).ordinal);
			parts[columns.size()] = primaryKey;
			return Vectors.create(parts);
		}

		boolean changed(AVector<ACell> before, AVector<ACell> after) {
			for (var column : columns) {
				if (!Objects.equals(before.get(column.ordinal), after.get(column.ordinal))) return true;
			}
			return false;
		}

		boolean requiresUniqueKey(AVector<ACell> row) {
			if (!unique) return false;
			for (var column : columns) if (row.get(column.ordinal) == null) return false;
			return true;
		}

		void checkUnique(AOrderedTree<AVector<ACell>, ACell> tree, AVector<ACell> key, AVector<ACell> row) {
			if (OrderedTrees.firstEntryWithPrefix(tree, key.slice(0, columns.size())) != null) {
				throw new DuplicateKeyException(row, name);
			}
		}
	}

	/** A persistable column order, using the table's declared logical type. */
	public record Order(int ordinal, boolean descending) {}

	private record Definition(TableView.Binding binding, TableView.ColumnType[] types,
			List<Integer> keys, List<Order> sqlPrimary,
			Comparator<ACell> primary, Map<String, SecondaryIndex> indexes, AVector<ACell> empty) {}

	private final Definition definition;

	private static boolean compatiblePrimary(Definition a, Definition b) {
		return a.binding.equals(b.binding) && a.sqlPrimary.equals(b.sqlPrimary)
				&& (!a.sqlPrimary.isEmpty() || a.primary == b.primary);
	}

	// Cache only the compilation of one immutable catalogue. A draft or
	// snapshot always selects its own catalogue by identity before use.
	private record Catalogue(ACell stored, Map<String, SecondaryIndex> indexes) {}
	private volatile Catalogue compiled;

	/**
	 * Binds a table without reading or creating it. The primary comparator
	 * accepts a scalar for one column or a vector in declared key order.
	 * SQL-equal values must compare equal. A broader order is allowed for
	 * candidate selection because SQL checks the full predicate.
	 */
	public BTreeTable(AForkableCursor<AVector<ACell>> cursor, TableView.Binding binding,
			Comparator<ACell> primaryOrder, Index... indexes) {
		this(cursor, binding, primaryOrder, List.of(), indexes);
	}

	/** Use SQL order for each primary column, enabling ordered and prefix scans. */
	@SuppressWarnings({"unchecked", "rawtypes"})
	public static BTreeTable forSql(AForkableCursor<AVector<ACell>> cursor, TableView.Binding binding) {
		var types = binding.columnTypes();
		var keys = binding.primaryKey();
		if (keys.isEmpty()) throw new IllegalArgumentException("Missing primary key");
		Comparator<ACell>[] orders = new Comparator[keys.size()];
		for (int i = 0; i < orders.length; i++) {
			int key = keys.get(i);
			if (key < 0 || key >= types.length) throw new IllegalArgumentException("Invalid key column " + key);
			orders[i] = SecondaryIndex.sqlOrder(types[key].typeName());
		}
		// Keep the actual VectorComparator so OrderedTrees can seek prefixes.
		var comparator = orders.length == 1 ? orders[0] : (Comparator<ACell>) (Comparator<?>) VectorComparator.of(orders);
		return new BTreeTable(cursor, binding, comparator, keys.stream().map(i -> new Order(i, false)).toList());
	}

	private BTreeTable(AForkableCursor<AVector<ACell>> cursor, TableView.Binding binding,
			Comparator<ACell> primaryOrder, List<Order> sqlPrimary, Index... indexes) {
		super(cursor);
		var types = binding.columnTypes();
		var keys = List.copyOf(binding.primaryKey());
		if (types.length != binding.columnNames().length || keys.isEmpty() || new HashSet<>(keys).size() != keys.size()
				|| keys.stream().anyMatch(i -> i < 0 || i >= types.length)) {
			throw new IllegalArgumentException("Expected typed columns and a valid primary key");
		}
		var entries = new LinkedHashMap<String, SecondaryIndex>();
		AHashMap<AString, AVector<ACell>> roots = Maps.empty();
		for (var index : indexes) {
			for (var column : index.columns) {
				if (column.ordinal >= types.length) throw new IllegalArgumentException("Unknown column " + column.ordinal);
			}
			var name = Strings.create(index.name);
			var secondary = new SecondaryIndex(index, name, index.order(primaryOrder), List.of());
			if (entries.put(index.name, secondary) != null) throw new IllegalArgumentException("Duplicate index " + name);
			roots = roots.assoc(name, Vectors.empty());
		}
		definition = new Definition(binding, types.clone(), keys, sqlPrimary, Objects.requireNonNull(primaryOrder),
				entries, Vectors.create(Vectors.empty(), roots));
	}

	private BTreeTable(AForkableCursor<AVector<ACell>> cursor, Definition definition) {
		super(cursor);
		this.definition = definition;
	}

	@Override public BTreeTable rebind(AForkableCursor<AVector<ACell>> cursor) {
		var result = new BTreeTable(cursor, definition);
		result.compiled = compiled;
		return result;
	}

	@Override public BTreeTable snapshot() { return rebind(storage.snapshot()); }
	@Override public BTreeTable fork() { return rebind(storage.fork()); }

	@Override
	public <R> R runTransaction(boolean exclusive, Function<? super BTreeTable, ? extends R> action) {
		// Supply all child locations on the private draft, even on the first insert.
		var target = DefaultCursor.create(storage, definition.empty);
		Function<AForkableCursor<AVector<ACell>>, R> attempt = cursor -> {
			// Never edit a subset of the persisted indexes after a configuration change.
			var state = cursor.get();
			if (state != definition.empty) {
				var indexes = indexes(state);
				if ((state.count() != 2 && state.count() != 3) || !(state.get(1) instanceof AHashMap<?, ?> roots)
						|| roots.count() != indexes.size()) {
					throw new IllegalStateException("Stored indexes do not match table definition");
				}
				for (var index : indexes.values()) {
					if (!roots.containsKey(index.name)) throw new IllegalStateException("Missing index " + index.name);
				}
			}
			return action.apply(rebind(cursor));
		};
		return exclusive ? Transactions.transactExclusively(target, attempt, reconciler())
				: Transactions.transact(target, attempt, reconciler());
	}

	private BTreeComponent<ACell, AVector<ACell>> primary() {
		return new BTreeComponent<>(storage.path(CVMLong.ZERO), definition.primary);
	}

	private BTreeComponent<AVector<ACell>, ACell> secondary(SecondaryIndex index) {
		return new BTreeComponent<>(storage.path(CVMLong.ONE, index.name), index.order);
	}

	@SuppressWarnings("unchecked")
	private static AHashMap<AString, AVector<ACell>> catalogue(AVector<ACell> state) {
		return state == null || state.count() < 3 ? Maps.empty() : (AHashMap<AString, AVector<ACell>>) state.get(2);
	}

	private Map<String, SecondaryIndex> indexes(AVector<ACell> state) {
		var stored = catalogue(state);
		if (stored.isEmpty()) return definition.indexes;
		var cached = compiled;
		if (cached != null && cached.stored == stored) return cached.indexes;
		var result = new LinkedHashMap<>(definition.indexes);
		stored.forEach((name, spec) -> {
			var index = SecondaryIndex.compile(name, spec, definition.types, definition.primary);
			if (result.put(index.spec.name, index) != null) {
				throw new IllegalStateException("Index conflicts with application definition: " + name);
			}
		});
		compiled = new Catalogue(stored, result);
		return result;
	}

	/**
	 * Prepared secondary root and its source primary snapshot. An application can
	 * build and refresh this immutable value away from the writer. No table or
	 * cursor is retained. Release it after installation to release the old roots.
	 */
	public static final class IndexBuild {
		private final Definition definition;
		private final SecondaryIndex index;
		private final AVector<ACell> descriptor;
		private final AOrderedTree<ACell, AVector<ACell>> source;
		private final AOrderedTree<AVector<ACell>, ACell> root;

		private IndexBuild(Definition definition, SecondaryIndex index, AVector<ACell> descriptor,
				AOrderedTree<ACell, AVector<ACell>> source, AOrderedTree<AVector<ACell>, ACell> root) {
			this.definition = definition;
			this.index = index;
			this.descriptor = descriptor;
			this.source = source;
			this.root = root;
		}

		/** Read the prepared keys without advertising an index on the table. */
		public AOrderedTree<AVector<ACell>, ACell> tree() { return root; }

		/** Incorporate changed rows from another compatible snapshot, without publishing. */
		public IndexBuild catchUp(View view) {
			var target = view.fixed.definition;
			if (!compatiblePrimary(definition, target)) {
				throw new IllegalArgumentException("Incompatible table binding or primary order");
			}
			var current = view.primary();
			if (source.getData() == current.getData()) return this;
			long growth = Math.abs(current.count() - source.count());
			var updated = dense(growth, source.count()) ? index.pack(current)
					: index.update(source, current, root);
			return new IndexBuild(definition, index, descriptor, current, updated);
		}
	}

	private IndexBuild prepareIndex(String name, boolean unique, List<Order> columns) {
		var descriptor = SecondaryIndex.descriptor(unique, columns);
		var index = SecondaryIndex.compile(Strings.create(name), descriptor, definition.types, definition.primary);
		var source = primary().tree();
		return new IndexBuild(definition, index, descriptor, source, index.pack(source));
	}

	/** Builds a complete index on the current rows. Returns false if the name is taken. */
	public boolean createIndex(String name, boolean unique, List<Order> columns) {
		return exclusive().transact(draft -> {
			if (draft.indexes(draft.value()).containsKey(name)) return false;
			draft.install(draft.prepareIndex(name, unique, columns));
			return true;
		});
	}

	/**
	 * Catch up to the current draft and install the descriptor and root together.
	 * Returns false for an occupied name. A unique conflict leaves the draft intact.
	 */
	public boolean installIndex(IndexBuild build) {
		return exclusive().transact(draft -> {
			var current = draft.view();
			if (current.indexes.containsKey(build.index.spec.name)) return false;
			draft.install(build.catchUp(current));
			return true;
		});
	}

	private void install(IndexBuild build) {
		var state = value();
		var roots = (AHashMap<?, ?>) state.get(1);
		var key = build.index.name;
		storage.set(Vectors.create(state.get(0), roots.assoc(key, build.root.getData()),
				catalogue(state).assoc(key, build.descriptor)));
	}

	/** Drops a runtime index. Application-defined indexes belong to the binding. */
	public boolean dropIndex(String name) {
		if (definition.indexes.containsKey(name)) throw new UnsupportedOperationException("Application-defined index " + name);
		var key = Strings.create(name);
		return exclusive().transact(draft -> {
			var state = draft.value();
			var current = catalogue(state);
			if (!current.containsKey(key)) return false;
			var remaining = current.dissoc(key);
			var roots = ((AHashMap<?, ?>) state.get(1)).dissoc(key);
			draft.storage.set(remaining.isEmpty() ? Vectors.create(state.get(0), roots)
					: Vectors.create(state.get(0), roots, remaining));
			return true;
		});
	}

	/** Inserts a new row, throwing {@link DuplicateKeyException} for an occupied key. */
	public void insert(AVector<ACell> row) {
		write(row, true);
	}

	/** Inserts or replaces the row with this primary key, returning its previous value. */
	public AVector<ACell> put(AVector<ACell> row) {
		return write(row, false);
	}

	/** Extract a scalar or vector primary key. A null component makes the whole key invalid. */
	public ACell primaryKey(AVector<ACell> row) {
		var keys = definition.keys;
		if (keys.size() == 1) return row.get(keys.getFirst());
		var parts = new ACell[keys.size()];
		for (int i = 0; i < parts.length; i++) {
			parts[i] = row.get(keys.get(i));
			if (parts[i] == null) return null;
		}
		return Vectors.create(parts);
	}

	/**
	 * Consume the remaining rows in any order, buffering at most batchSize input
	 * rows on a private fork. Sync once on success. A failed read, constraint
	 * or publication leaves all batches unpublished. The caller owns the source.
	 */
	public long insertStream(Iterator<? extends AVector<ACell>> rows, int batchSize) {
		if (storage.isReadOnly()) throw new ReadOnlyCursorException();
		var draft = fork();
		long count = BulkInserts.drain(draft, rows, batchSize);
		if (count != 0) draft.sync();
		return count;
	}

	@Override public long insertAll(Iterable<? extends AVector<ACell>> rows) {
		return writeAll(rows, true);
	}

	@Override public long putAll(Iterable<? extends AVector<ACell>> rows) {
		return writeAll(rows, false);
	}

	private long writeAll(Iterable<? extends AVector<ACell>> rows, boolean insertOnly) {
		var edits = new ArrayList<MapEntry<ACell, AVector<ACell>>>();
		for (var row : rows) edits.add(MapEntry.create(checkedKey(row), row));
		return batch(edits, insertOnly);
	}

	@Override public long deleteAll(Iterable<? extends ACell> keys) {
		var edits = new ArrayList<MapEntry<ACell, AVector<ACell>>>();
		for (var key : keys) if (validKey(key)) edits.add(MapEntry.create(key, null));
		return batch(edits, false);
	}

	private long batch(ArrayList<MapEntry<ACell, AVector<ACell>>> edits, boolean insertOnly) {
		if (edits.isEmpty()) return 0;
		// Stable sort preserves the last supplied row for each upsert key.
		edits.sort((a, b) -> definition.primary.compare(a.getKey(), b.getKey()));
		return exclusive().transact(draft -> draft.applyBatch(edits, insertOnly));
	}

	// Repack a dense interval, including a new run appended to a large tree.
	// Sparse edits must not stream through unrelated, potentially cold rows.
	static boolean dense(long edits, long span) {
		return span == 0 || (edits >= 32 && edits > (span - 1) / 8);
	}

	private long applyBatch(List<MapEntry<ACell, AVector<ACell>>> edits, boolean insertOnly) {
		var source = primary().tree();
		var order = definition.primary;
		long start = source.seek(edits.getFirst().getKey());
		long end = source.seek(edits.getLast().getKey());
		if (end < source.count()) end++;
		boolean pack = dense(edits.size(), end - start);
		var builder = pack ? new BTree.Builder<ACell, AVector<ACell>>(order) : null;
		var rows = pack ? source.iterator(start) : null;
		long remaining = end - start;
		var next = pack && remaining > 0 ? rows.next() : null;
		var result = source;
		// A payload-only update need not even open an unaffected secondary.
		var untouched = new ArrayList<>(indexes(value()).values());
		int changed = 0;
		long affected = 0;
		for (int i = 0; i < edits.size();) {
			var edit = edits.get(i++);
			var key = edit.getKey();
			// Find the original row with this comparator key. In a packed
			// merge, copy intervening entries without reading their values.
			MapEntry<ACell, AVector<ACell>> old;
			if (pack) {
				while (next != null && order.compare(next.getKey(), key) < 0) {
					builder.add(next);
					next = --remaining > 0 ? rows.next() : null;
				}
				old = next != null && order.compare(next.getKey(), key) == 0 ? next : null;
				if (old != null) next = --remaining > 0 ? rows.next() : null;
			} else {
				old = source.getEntry(key);
			}

			boolean exact = old != null && key.equals(old.getKey());
			while (i < edits.size() && order.compare(key, edits.get(i).getKey()) == 0) {
				edit = edits.get(i++);
				if (insertOnly || (edit.getValue() != null && !key.equals(edit.getKey()))) {
					throw new DuplicateKeyException(edit.getValue(), key);
				}
				exact |= old != null && edit.getKey().equals(old.getKey());
			}
			var row = edit.getValue();
			if (row == null) {
				if (!exact) {
					if (pack && old != null) builder.add(old);
					continue;
				}
				if (!pack) result = result.dissoc(key);
			} else {
				if (old != null && (insertOnly || !exact)) throw new DuplicateKeyException(row, key);
				if (pack) builder.add(edit);
				if (old != null && old.getValue().equals(row)) {
					affected++;
					continue;
				}
				if (!pack) result = result.assoc(key, row);
			}
			if (old == null || row == null) untouched.clear();
			else if (!untouched.isEmpty()) {
				var previous = old.getValue();
				untouched.removeIf(index -> index.spec.changed(previous, row));
			}
			changed++;
			affected++;
		}
		if (changed == 0) return affected;
		if (pack) {
			if (next != null) builder.add(next);
			result = source.slice(0, start).concat(builder.build()).concat(source.slice(end, source.count()));
		}
		installBatch(source, result, changed, untouched);
		return affected;
	}

	private void installBatch(BTree<ACell, AVector<ACell>> source, BTree<ACell, AVector<ACell>> result,
			int changed, List<SecondaryIndex> untouched) {
		var state = value();
		var roots = (AHashMap<?, ?>) state.get(1);
		for (var index : indexes(state).values()) {
			if (untouched.contains(index)) continue;
			var tree = dense(changed, source.count()) ? index.pack(result)
					: index.update(source, result, secondary(index).tree());
			roots = roots.assoc(index.name, tree.getData());
		}
		storage.set(state.assoc(0, result.getData()).assoc(1, roots));
	}

	private ACell checkedKey(AVector<ACell> row) {
		ACell key = row == null || row.count() != definition.types.length ? null : primaryKey(row);
		if (key == null) {
			throw new InvalidRowException("Expected " + definition.types.length + " columns and a non-null primary key");
		}
		return key;
	}

	private AVector<ACell> write(AVector<ACell> row, boolean newOnly) {
		ACell key = checkedKey(row);
		return transact(draft -> {
			var previous = draft.primary().put(key, row);
			if (previous != null) {
				// A comparator alias must not silently replace a different logical key.
				if (newOnly || !key.equals(primaryKey(previous))) throw new DuplicateKeyException(row, key);
			}
			for (var index : draft.indexes(draft.value()).values()) {
				var spec = index.spec;
				if (previous != null && !spec.changed(previous, row)) continue;
				var tree = draft.secondary(index);
				if (previous != null) tree.remove(spec.key(previous, key));
				var composite = spec.key(row, key);
				if (spec.requiresUniqueKey(row)) spec.checkUnique(tree.tree(), composite, row);
				tree.put(composite, null);
			}
			return previous;
		});
	}

	/** Removes the row with this logical primary key, returning false for a miss. */
	public boolean deleteByKey(ACell key) {
		if (!validKey(key)) return false;
		return transact(draft -> {
			var rows = draft.primary();
			var row = rows.get(key);
			if (row == null || !key.equals(primaryKey(row))) return false;
			rows.remove(key);
			for (var index : draft.indexes(draft.value()).values()) draft.secondary(index).remove(index.spec.key(row, key));
			return true;
		});
	}

	private boolean validKey(ACell key) {
		if (definition.keys.size() == 1) return key != null;
		return key instanceof AVector<?> parts && parts.count() == definition.keys.size() && !parts.contains(null);
	}

	/** Captures all indexes at the same instant. */
	public View view() {
		var fixed = snapshot();
		return new View(fixed, indexes(fixed.storage.getOrDefault(null)));
	}

	/** Read-only table snapshot. The ordered trees can also be scanned directly. */
	public static final class View extends IndexedTableView {
		// Bind the roots lazily. A primary lookup need not fetch the secondary tree.
		private final BTreeTable fixed;

		private View(BTreeTable fixed, Map<String, SecondaryIndex> indexes) {
			super(fixed.definition.keys, fixed.definition.types, fixed.definition.sqlPrimary, indexes);
			this.fixed = fixed;
		}

		/** Build from these fixed rows without acquiring a writer or changing any catalogue. */
		public IndexBuild prepareIndex(String name, boolean unique, List<Order> columns) {
			return fixed.prepareIndex(name, unique, columns);
		}

		/** All secondary index names in this snapshot. */
		public Set<String> indexNames() { return java.util.Collections.unmodifiableSet(indexes.keySet()); }

		@Override public Binding getBinding() { return fixed.definition.binding; }
		@Override public boolean tryVisitDifferences(TableView after, BiConsumer<AVector<ACell>, AVector<ACell>> visitor) {
			if (!(after instanceof View other) || !compatiblePrimary(fixed.definition, other.fixed.definition)) return false;
			primary().visitDifferences(other.primary(), (a, b) -> {
				if (a != null && b != null && !a.getKey().equals(b.getKey())) {
					// Distinct logical keys may share a custom comparator slot.
					visitor.accept(a.getValue(), null);
					visitor.accept(null, b.getValue());
				} else {
					visitor.accept(a == null ? null : a.getValue(), b == null ? null : b.getValue());
				}
			});
			return true;
		}

		@Override public long getRowCount() { return countRows(); }
		@Override public long countRows() { return primary().count(); }

		@Override Function<ACell, AVector<ACell>> lookup() { return primary()::get; }

		/** Primary key to complete row, in primary order. */
		public AOrderedTree<ACell, AVector<ACell>> primary() { return fixed.primary().tree(); }

		/** Indexed columns followed by the primary key, mapped to nil. */
		public AOrderedTree<AVector<ACell>, ACell> secondary(String name) {
			var index = indexes.get(name);
			if (index == null) throw new IllegalArgumentException("Unknown index " + name);
			var component = fixed.secondary(index);
			if (!component.exists() && fixed.storage.getOrDefault(null) != null) {
				throw new IllegalStateException("Missing index " + name);
			}
			return component.tree();
		}

		@Override public void forEachRow(Consumer<AVector<ACell>> action) {
			primary().forEach((key, row) -> action.accept(row));
		}

		@Override public boolean anyRow(Predicate<AVector<ACell>> predicate) {
			for (var entry : primary()) if (predicate.test(entry.getValue())) return true;
			return false;
		}

		@Override public AVector<ACell> selectByKey(ACell key) {
			if (!fixed.validKey(key)) return null;
			var row = primary().get(key);
			return row != null && key.equals(fixed.primaryKey(row)) ? row : null;
		}

		/** Visits a run of matching rows in index order, breaking ties by primary key. */
		public void forEachMatch(String name, AVector<ACell> prefix, Consumer<AVector<ACell>> action) {
			var rows = primary();
			OrderedTrees.forEachPrefix(secondary(name), prefix, (key, ignored) ->
					action.accept(rows.get(key.get(key.count() - 1))));
		}
	}
}
