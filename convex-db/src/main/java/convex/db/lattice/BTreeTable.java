package convex.db.lattice;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import convex.core.data.ABlob;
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
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBool;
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
		private VectorComparator order(Comparator<ACell> primary) {
			Comparator<? extends ACell>[] orders = (Comparator<? extends ACell>[]) new Comparator<?>[columns.size() + 1];
			for (int i = 0; i < columns.size(); i++) orders[i] = columns.get(i).order;
			orders[columns.size()] = primary;
			return VectorComparator.of(orders);
		}

		private AVector<ACell> key(AVector<ACell> row, ACell primaryKey) {
			ACell[] parts = new ACell[columns.size() + 1];
			for (int i = 0; i < columns.size(); i++) parts[i] = row.get(columns.get(i).ordinal);
			parts[columns.size()] = primaryKey;
			return Vectors.create(parts);
		}

		private boolean changed(AVector<ACell> before, AVector<ACell> after) {
			for (var column : columns) {
				if (!Objects.equals(before.get(column.ordinal), after.get(column.ordinal))) return true;
			}
			return false;
		}

		private boolean requiresUniqueKey(AVector<ACell> row) {
			if (!unique) return false;
			for (var column : columns) if (row.get(column.ordinal) == null) return false;
			return true;
		}

		private void checkUnique(AOrderedTree<AVector<ACell>, ACell> tree, AVector<ACell> key, AVector<ACell> row) {
			if (OrderedTrees.firstEntryWithPrefix(tree, key.slice(0, columns.size())) != null) {
				throw new DuplicateKeyException(row, name);
			}
		}
	}

	/** A persistable column order, using the table's declared logical type. */
	public record Order(int ordinal, boolean descending) {}

	private record Secondary(Index spec, AString name, VectorComparator order, List<Order> sqlOrder) {}

	private record Definition(TableView.Binding binding, TableView.ColumnType[] types,
			List<Integer> keys, List<Order> sqlPrimary,
			Comparator<ACell> primary, Map<String, Secondary> indexes, AVector<ACell> empty) {}

	private final Definition definition;

	private static boolean compatiblePrimary(Definition a, Definition b) {
		return a.binding.equals(b.binding) && a.sqlPrimary.equals(b.sqlPrimary)
				&& (!a.sqlPrimary.isEmpty() || a.primary == b.primary);
	}

	// Cache only the compilation of one immutable catalogue. A draft or
	// snapshot always selects its own catalogue by identity before use.
	private record Catalogue(ACell stored, Map<String, Secondary> indexes) {}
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
			orders[i] = sqlOrder(types[key].typeName());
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
		var entries = new LinkedHashMap<String, Secondary>();
		AHashMap<AString, AVector<ACell>> roots = Maps.empty();
		for (var index : indexes) {
			for (var column : index.columns) {
				if (column.ordinal >= types.length) throw new IllegalArgumentException("Unknown column " + column.ordinal);
			}
			var name = Strings.create(index.name);
			var secondary = new Secondary(index, name, index.order(primaryOrder), List.of());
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

	private BTreeComponent<AVector<ACell>, ACell> secondary(Secondary index) {
		return new BTreeComponent<>(storage.path(CVMLong.ONE, index.name), index.order);
	}

	@SuppressWarnings("unchecked")
	private static AHashMap<AString, AVector<ACell>> catalogue(AVector<ACell> state) {
		return state == null || state.count() < 3 ? Maps.empty() : (AHashMap<AString, AVector<ACell>>) state.get(2);
	}

	private Map<String, Secondary> indexes(AVector<ACell> state) {
		var stored = catalogue(state);
		if (stored.isEmpty()) return definition.indexes;
		var cached = compiled;
		if (cached != null && cached.stored == stored) return cached.indexes;
		var result = new LinkedHashMap<>(definition.indexes);
		stored.forEach((name, spec) -> {
			var index = compile(name, spec);
			if (result.put(index.spec.name, index) != null) {
				throw new IllegalStateException("Index conflicts with application definition: " + name);
			}
		});
		compiled = new Catalogue(stored, result);
		return result;
	}

	// Each descriptor holds [unique? [column descending?] ...]. Only these
	// reproducible orders may be added at runtime. Custom orders stay in Java.
	private Secondary compile(AString name, AVector<ACell> spec) {
		var columns = new ArrayList<Column>();
		var ordering = new ArrayList<Order>();
		for (int i = 1; i < spec.count(); i++) {
			var part = (AVector<?>) spec.get(i);
			int ordinal = Math.toIntExact(((AInteger) part.get(0)).longValue());
			String type = definition.types[Objects.checkIndex(ordinal, definition.types.length)].typeName();
			var order = Comparator.nullsLast(sqlOrder(type));
			boolean descending = CVMBool.TRUE.equals(part.get(1));
			columns.add(new Column(ordinal, descending ? order.reversed() : order));
			ordering.add(new Order(ordinal, descending));
		}
		var index = new Index(name.toString(), CVMBool.TRUE.equals(spec.get(0)), columns);
		return new Secondary(index, name, index.order(definition.primary), List.copyOf(ordering));
	}

	static Comparator<ACell> sqlOrder(String type) {
		var order = StandardType.orderFor(type);
		if (order == null) throw new UnsupportedOperationException("No stored index order for " + type);
		return order;
	}

	/**
	 * Prepared secondary root and its source primary snapshot. An application can
	 * build and refresh this immutable value away from the writer. No table or
	 * cursor is retained. Release it after installation to release the old roots.
	 */
	public static final class IndexBuild {
		private final Definition definition;
		private final Secondary index;
		private final AVector<ACell> descriptor;
		private final AOrderedTree<ACell, AVector<ACell>> source;
		private final AOrderedTree<AVector<ACell>, ACell> root;

		private IndexBuild(Definition definition, Secondary index, AVector<ACell> descriptor,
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
			var updated = dense(growth, source.count()) ? packIndex(index, current)
					: updateIndex(index, source, current, root);
			return new IndexBuild(definition, index, descriptor, current, updated);
		}
	}

	// Sparse changes keep untouched subtrees. For a large fraction of the
	// table, sort once by secondary order and pack the result in one pass.
	private static AOrderedTree<AVector<ACell>, ACell> updateIndex(Secondary index,
			AOrderedTree<ACell, AVector<ACell>> source, AOrderedTree<ACell, AVector<ACell>> current,
			AOrderedTree<AVector<ACell>, ACell> root) {
		var spec = index.spec;
		// Remove the old keys first. A pair of rows can legally exchange unique values.
		class Changes {
			AOrderedTree<AVector<ACell>, ACell> result = root;
			void apply(MapEntry<ACell, AVector<ACell>> before,
					MapEntry<ACell, AVector<ACell>> after, boolean remove, boolean add) {
				if (before != null && after != null && before.getKey().equals(after.getKey())
						&& !spec.changed(before.getValue(), after.getValue())) return;
				if (remove && before != null) result = result.dissoc(spec.key(before.getValue(), before.getKey()));
				if (add && after != null) {
					var row = after.getValue();
					var key = spec.key(row, after.getKey());
					if (spec.requiresUniqueKey(row)) spec.checkUnique(result, key, row);
					result = result.assoc(key, null);
				}
			}
		}
		var changes = new Changes();
		source.visitDifferences(current, (a, b) -> changes.apply(a, b, true, !spec.unique));
		if (spec.unique) source.visitDifferences(current, (a, b) -> changes.apply(a, b, false, true));
		return changes.result;
	}

	private static BTree<AVector<ACell>, ACell> packIndex(Secondary index,
			AOrderedTree<ACell, AVector<ACell>> rows) {
		var spec = index.spec;
		var keys = new ArrayList<AVector<ACell>>(Math.toIntExact(rows.count()));
		rows.forEach((key, row) -> keys.add(spec.key(row, key)));
		keys.sort(index.order);
		var builder = new BTree.Builder<AVector<ACell>, ACell>(index.order);
		AVector<ACell> previous = null;
		for (var key : keys) {
			if (spec.unique && !key.contains(null)) {
				var prefix = key.slice(0, spec.columns.size());
				if (previous != null && index.order.comparePrefix(previous, prefix) == 0) {
					throw new DuplicateKeyException(rows.get(key.get(spec.columns.size())), spec.name);
				}
				previous = key;
			}
			builder.add(MapEntry.create(key, null));
		}
		return builder.build();
	}

	private IndexBuild prepareIndex(String name, boolean unique, List<Order> columns) {
		ACell[] parts = new ACell[columns.size() + 1];
		parts[0] = CVMBool.create(unique);
		for (int i = 0; i < columns.size(); i++) {
			var column = columns.get(i);
			parts[i + 1] = Vectors.of(column.ordinal, column.descending);
		}
		var descriptor = Vectors.create(parts);
		var index = compile(Strings.create(name), descriptor);
		var source = primary().tree();
		return new IndexBuild(definition, index, descriptor, source, packIndex(index, source));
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
	private static boolean dense(long edits, long span) {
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
			int changed, List<Secondary> untouched) {
		var state = value();
		var roots = (AHashMap<?, ?>) state.get(1);
		for (var index : indexes(state).values()) {
			if (untouched.contains(index)) continue;
			var tree = dense(changed, source.count()) ? packIndex(index, result)
					: updateIndex(index, source, result, secondary(index).tree());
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
	public static final class View implements TableView.Keyed, TableView.Indexed, TableView.Scannable {
		// Bind the roots lazily. A primary lookup need not fetch the secondary tree.
		private final BTreeTable fixed;
		private final Map<String, Secondary> indexes;

		private View(BTreeTable fixed, Map<String, Secondary> indexes) {
			this.fixed = fixed;
			this.indexes = indexes;
		}

		/** Build from these fixed rows without acquiring a writer or changing any catalogue. */
		public IndexBuild prepareIndex(String name, boolean unique, List<Order> columns) {
			return fixed.prepareIndex(name, unique, columns);
		}

		/** All secondary index names in this snapshot. */
		public Set<String> indexNames() { return java.util.Collections.unmodifiableSet(indexes.keySet()); }

		@Override public List<IndexInfo> indexes() {
			var result = new ArrayList<IndexInfo>();
			var primary = fixed.definition.sqlPrimary;
			result.add(new IndexInfo(null, true, true, getBinding().primaryKey().stream()
					.map(i -> new IndexColumn(i, primary.isEmpty() ? Direction.UNSPECIFIED : Direction.ASC)).toList()));
			for (var index : indexes.values()) {
				var columns = new ArrayList<IndexColumn>();
				for (var column : index.spec.columns) {
					var direction = index.sqlOrder.isEmpty() ? Direction.UNSPECIFIED
							: index.sqlOrder.get(columns.size()).descending ? Direction.DESC : Direction.ASC;
					columns.add(new IndexColumn(column.ordinal, direction));
				}
				result.add(new IndexInfo(index.spec.name, index.spec.unique, false, columns));
			}
			return List.copyOf(result);
		}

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

		// Mixed numeric comparisons and dynamic types can have different SQL
		// equality and index orders. Stop the usable prefix at such a column.
		private boolean usable(int column, Map<Integer, ACell> equalities) {
			if (!equalities.containsKey(column)) return false;
			return compatible(column, equalities.get(column));
		}

		private boolean compatible(int column, ACell value) {
			if (value == null) return true;
			return switch (fixed.definition.types[column].typeName()) {
				case "INTEGER", "BIGINT", "DATE", "TIMESTAMP" -> value instanceof AInteger;
				case "CHAR", "VARCHAR" -> value instanceof AString;
				case "BLOB", "VARBINARY" -> value instanceof ABlob;
				case "BOOLEAN" -> value instanceof CVMBool;
				default -> false;
			};
		}

		private static AVector<ACell> prefix(Index spec, int length, Map<Integer, ACell> values) {
			ACell[] parts = new ACell[length];
			for (int i = 0; i < length; i++) parts[i] = values.get(spec.columns.get(i).ordinal);
			return Vectors.create(parts);
		}

		// Approximate one tree descent using the fanout. A secondary lookup
		// also fetches each candidate from the primary tree.
		private static double levels(long rows) {
			return Math.max(1, Math.ceil(Math.log(Math.max(1, rows)) / Math.log(16)));
		}

		private String primaryPath() {
			String name = "PRIMARY";
			while (indexes.containsKey(name)) name += "#";
			return name;
		}

		private int primaryPrefixLength(Map<Integer, ACell> values, Set<Integer> parameters) {
			int length = 0;
			for (int column : fixed.definition.keys) {
				if (!usable(column, values) && !parameters.contains(column)) break;
				length++;
			}
			return length;
		}

		private AVector<ACell> primaryPrefix(Map<Integer, ACell> values, int length) {
			ACell[] parts = new ACell[length];
			for (int i = 0; i < length; i++) parts[i] = values.get(fixed.definition.keys.get(i));
			return Vectors.create(parts);
		}

		@SuppressWarnings("unchecked")
		private AOrderedTree<AVector<ACell>, AVector<ACell>> compositePrimary() {
			// Only a multi-column SQL key uses this representation.
			return (AOrderedTree<AVector<ACell>, AVector<ACell>>) (AOrderedTree<?, ?>) primary();
		}

		@Override public List<AccessPath> accessPaths(Map<Integer, ACell> literals, Set<Integer> parameters) {
			long count = getRowCount();
			double depth = levels(count);
			int pk = primaryPrefixLength(literals, parameters);
			if (pk == fixed.definition.keys.size()) {
				return List.of(new AccessPath(primaryPath(), 1, depth));
			}
			var paths = new ArrayList<AccessPath>();
			if (pk > 0 && !fixed.definition.sqlPrimary.isEmpty()) {
				int known = primaryPrefixLength(literals, Set.of());
				var key = primaryPrefix(literals, known);
				var tree = compositePrimary();
				double rows = key.contains(null) ? 0 : OrderedTrees.seekAfterPrefix(tree, key) - OrderedTrees.seekPrefix(tree, key);
				rows *= Math.pow(0.15, pk - known);
				paths.add(new AccessPath(primaryPath(), rows, 2 * depth + rows));
			}
			for (var index : indexes.values()) {
				var spec = index.spec;
				int length = 0, known = 0;
				boolean nonNull = true;
				for (var column : spec.columns) {
					if (usable(column.ordinal, literals)) {
						if (length == known) known++;
						if (literals.get(column.ordinal) == null) nonNull = false;
					} else if (!parameters.contains(column.ordinal)) break;
					length++;
				}
				if (length == 0) continue;
				boolean point = spec.unique && nonNull && length == spec.columns.size();
				double rows = count;
				if (point) {
					rows = 1;
				} else {
					if (known > 0) {
						var tree = secondary(spec.name);
						var key = prefix(spec, known, literals);
						rows = OrderedTrees.seekAfterPrefix(tree, key) - OrderedTrees.seekPrefix(tree, key);
					}
					// Calcite's default equality selectivity for the unknown suffix.
					if (length > known) rows *= Math.pow(0.15, length - known);
				}
				paths.add(new AccessPath(spec.name, rows, depth * ((point ? 1 : 2) + rows)));
			}
			return paths;
		}

		@Override public boolean tryCandidates(Map<Integer, ACell> equalities, Consumer<AVector<ACell>> action) {
			return tryCandidates(null, equalities, action);
		}

		@Override public boolean tryCandidates(String name, Map<Integer, ACell> equalities, Consumer<AVector<ACell>> action) {
			int pk = primaryPrefixLength(equalities, Set.of());
			if (pk == fixed.definition.keys.size()) {
				var key = pk == 1 ? equalities.get(fixed.definition.keys.getFirst()) : primaryPrefix(equalities, pk);
				var row = selectByKey(key);
				if (row != null) action.accept(row);
				return true;
			}
			if (pk > 0 && !fixed.definition.sqlPrimary.isEmpty() && (name == null || name.equals(primaryPath()))) {
				var key = primaryPrefix(equalities, pk);
				if (!key.contains(null)) OrderedTrees.forEachPrefix(compositePrimary(), key, (k, row) -> action.accept(row));
				return true;
			}
			Index best = null;
			int length = 0;
			if (name != null) {
				var selected = indexes.get(name);
				if (selected == null) return false;
				best = selected.spec;
				length = usablePrefix(best, equalities);
			} else {
				// An unhinted plan may predate the index.
				for (var index : indexes.values()) {
					int n = usablePrefix(index.spec, equalities);
					if (n > length) {
						best = index.spec;
						length = n;
					}
				}
			}
			if (length == 0) return false;
			var key = prefix(best, length, equalities);
			var index = secondary(best.name);
			var rows = primary();
			if (best.unique && length == best.columns.size() && !key.contains(null)) {
				var first = OrderedTrees.firstEntryWithPrefix(index, key);
				if (first != null) action.accept(rows.get(first.getKey().get(length)));
				return true;
			}
			long start = OrderedTrees.seekPrefix(index, key);
			long end = OrderedTrees.seekAfterPrefix(index, key);
			// A bound parameter may cover most of the table. A sequential scan
			// then saves a primary lookup for each matching secondary entry.
			if (levels(rows.count()) * (end - start) > rows.count()) return false;
			index.forEach(start, end, (k, ignored) -> action.accept(rows.get(k.get(k.count() - 1))));
			return true;
		}

		private int usablePrefix(Index index, Map<Integer, ACell> equalities) {
			int length = 0;
			for (var column : index.columns) {
				if (!usable(column.ordinal, equalities)) break;
				length++;
			}
			return length;
		}

		private record Window(long start, long end, boolean reverse, double selectivity,
				int prefixLength, int usedBounds) {
			AccessPath path(String name, Scan request, double depth, double perEntry) {
				double entries = (end - start) * selectivity;
				long requested = request.requestedRows();
				if (requested >= entries) return new AccessPath(name, entries, 2 * depth + perEntry * entries);

				// LIMIT counts matches, not visited keys. Predicates outside the
				// seek window can reject entries before the page fills. Use the
				// same estimates as unbound prefix/range terms, once per term.
				int equalities = request.equalities().size() + request.parameters().size() - prefixLength;
				int bounds = request.bounds().size() - usedBounds;
				double fraction = Math.pow(0.15, equalities) * Math.pow(0.5, bounds);
				double visits = requested == 0 ? 0 : Math.min(entries, requested / fraction);
				return new AccessPath(name, visits, 2 * depth + perEntry * visits);
			}
		}

		// A null secondary denotes the primary tree. Single-column primary
		// keys stay scalar, including when reopening an original catalogue.
		private long seek(Secondary index, AVector<ACell> key, boolean after) {
			if (index == null && fixed.definition.keys.size() == 1) {
				var tree = primary();
				if (key.isEmpty()) return after ? tree.count() : 0;
				long position = tree.seek(key.get(0));
				if (after && position < tree.count() && tree.comparator().compare(tree.entryAt(position).getKey(), key.get(0)) == 0) position++;
				return position;
			}
			AOrderedTree<AVector<ACell>, ?> tree = index == null ? compositePrimary() : secondary(index.spec.name);
			return after ? OrderedTrees.seekAfterPrefix(tree, key) : OrderedTrees.seekPrefix(tree, key);
		}

		private Window window(Secondary index, Scan request) {
			return window(index, request, false, -1);
		}

		private Window window(Secondary index, Scan request, boolean exact, int nonNullColumn) {
			// An arbitrary Java comparator can group SQL-distinct keys or
			// reverse their order. Only declared SQL orders justify bounds.
			var order = index == null ? fixed.definition.sqlPrimary : index.sqlOrder;
			if (order.isEmpty()) return null;
			var values = request.equalities();
			int known = index == null ? primaryPrefixLength(values, Set.of()) : usablePrefix(index.spec, values);
			int length = known;
			while (length < order.size()) {
				int column = order.get(length).ordinal;
				if (!request.parameters().contains(column) && !usable(column, values)) break;
				length++;
			}
			int next = length;
			Boolean reverse = null;
			for (var sort : request.order()) {
				if (usable(sort.column(), values) || request.parameters().contains(sort.column())) continue;
				if (next == order.size()) return null;
				var field = order.get(next++);
				if (field.ordinal != sort.column() || (index != null && sort.nullsFirst() != sort.descending())) return null;
				boolean backwards = field.descending != sort.descending();
				if (reverse != null && reverse != backwards) return null;
				reverse = backwards;
			}
			var range = length < order.size() ? order.get(length) : null;
			boolean bounded = range != null && request.bounds().stream().anyMatch(b ->
					b.column() == range.ordinal && compatible(b.column(), b.value()));
			if (exact) {
				if (known != values.size() || !request.parameters().isEmpty()) return null;
				for (var bound : request.bounds()) {
					if (range == null || bound.column() != range.ordinal || bound.value() == null
							|| !compatible(bound.column(), bound.value())) return null;
				}
				if (nonNullColumn >= 0 && !values.containsKey(nonNullColumn)
						&& (range == null || nonNullColumn != range.ordinal)) return null;
			} else {
				if (!bounded && request.order().isEmpty()) return null;
				if (!bounded && reverse == null && length == 0) return null;
			}

			var key = index == null ? primaryPrefix(values, known) : prefix(index.spec, known, values);
			if ((index == null && key.contains(null)) || (nonNullColumn >= 0
					&& values.containsKey(nonNullColumn) && values.get(nonNullColumn) == null)) {
				return new Window(0, 0, false, 0, 0, 0);
			}
			// Each endpoint already includes the equality prefix. Only seek
			// the prefix itself on a side with no concrete range constraint.
			long start = -1, end = -1;
			double selectivity = Math.pow(0.15, length - known);
			int usedBounds = 0;
			if (bounded || (nonNullColumn >= 0 && !values.containsKey(nonNullColumn))) {
				for (var bound : request.bounds()) {
					if (bound.column() != range.ordinal || !compatible(bound.column(), bound.value())) continue;
					usedBounds++;
					if (known < length || bound.value() == null) {
						selectivity *= 0.5;
						continue;
					}
					var endpoint = key.append(bound.value());
					boolean lower = bound.lower() != range.descending;
					long position = seek(index, endpoint, lower != bound.inclusive());
					if (lower) start = Math.max(start, position);
					else if (end < 0 || position < end) end = position;
				}
				// Comparisons exclude null. Ascending SQL indexes sort it last.
				if (index != null && known == length) {
					if (range.descending && start < 0) start = seek(index, key.append(null), true);
					if (!range.descending && end < 0) end = seek(index, key.append(null), false);
				}
			}
			if (start < 0) start = seek(index, key, false);
			if (end < 0) end = seek(index, key, true);
			return new Window(start, Math.max(start, end), Boolean.TRUE.equals(reverse), selectivity, length, usedBounds);
		}

		@Override public List<AccessPath> accessPaths(Scan request) {
			var result = new ArrayList<AccessPath>();
			double depth = levels(getRowCount());
			var primary = window(null, request);
			if (primary != null) result.add(primary.path(primaryPath(), request, depth, 1));
			for (var index : indexes.values()) {
				var run = window(index, request);
				if (run != null) result.add(run.path(index.spec.name, request, depth, depth));
			}
			return result;
		}

		@Override public boolean tryScan(String name, Scan request, Predicate<AVector<ACell>> visitor) {
			var index = indexes.get(name);
			if (index == null && !name.equals(primaryPath())) return false;
			var run = window(index, request);
			if (run == null) return false;
			new TreeRange(index, run).visit(0, null, visitor);
			return true;
		}

		@Override public Range exactRange(Scan request, int nonNullColumn) {
			var run = window(null, request, true, nonNullColumn);
			if (run != null) return new TreeRange(null, run);
			for (var index : indexes.values()) {
				run = window(index, request, true, nonNullColumn);
				if (run != null) return new TreeRange(index, run);
			}
			return null;
		}

		@Override public OrderedRows orderedRows(List<Ordering> order, List<Integer> projection) {
			if (order.isEmpty()) {
				var all = new Window(0, countRows(), false, 1, 0, 0);
				return new TreeRange(null, all).ordered(primaryPath(), projection, 1);
			}
			var request = new Scan(Map.of(), Set.of(), List.of(), order, Long.MAX_VALUE);
			var run = window(null, request, true, -1);
			if (run != null) return new TreeRange(null, run).ordered(primaryPath(), projection, 1);
			// A secondary key and its primary suffix can cover even a full row.
			var all = projection == null ? java.util.stream.IntStream.range(0, fixed.definition.types.length)
					.boxed().toList() : projection;
			OrderedRows best = null;
			for (var index : indexes.values()) {
				run = window(index, request, true, -1);
				if (run == null) continue;
				var range = new TreeRange(index, run);
				if (range.coveringColumns(all) != null) return range.ordered(index.spec.name, all, 1);
				if (best == null) best = range.ordered(index.spec.name, projection, levels(run.end));
			}
			return best;
		}

		private final class TreeRange implements Range {
			private final Secondary index;
			private final Window run;

			TreeRange(Secondary index, Window run) {
				this.index = index;
				this.run = run;
			}

			@Override public long count() { return run.end - run.start; }

			OrderedRows ordered(String name, List<Integer> projection, double cost) {
				return new OrderedRows(new AccessPath(name, count(), count() * cost), () -> iterator(0, projection));
			}

			@Override public void visit(long offset, List<Integer> projection, Predicate<AVector<ACell>> visitor) {
				var rows = iterator(offset, projection);
				while (rows.hasNext()) if (!visitor.test(rows.next())) break;
			}

			private Iterator<AVector<ACell>> iterator(long offset, List<Integer> projection) {
				if (offset < 0) throw new IllegalArgumentException("Negative offset");
				if (offset >= count()) return java.util.Collections.emptyIterator();
				long start = run.reverse ? run.end - offset : run.start + offset;
				var columns = index == null ? null : coveringColumns(projection);
				var rows = columns == null ? primary() : null;
				var primaryEntries = index == null ? rows.listIterator(start) : null;
				var entries = index == null ? null : secondary(index.spec.name).listIterator(start);
				return new Iterator<>() {
					long remaining = count() - offset;
					@Override public boolean hasNext() { return remaining > 0; }
					@Override public AVector<ACell> next() {
						if (!hasNext()) throw new NoSuchElementException();
						remaining--;
						if (primaryEntries != null) {
							var row = (run.reverse ? primaryEntries.previous() : primaryEntries.next()).getValue();
							return project(row, projection);
						}
						var key = (run.reverse ? entries.previous() : entries.next()).getKey();
						ACell pk = key.get(key.count() - 1);
						if (columns == null) return project(rows.get(pk), projection);
						var cells = new ACell[columns.length];
						for (int j = 0; j < cells.length; j++) {
							int part = columns[j];
							cells[j] = part >= 0 ? key.get(part) : fixed.definition.keys.size() == 1
									? pk : ((AVector<?>) pk).get(-1 - part);
						}
						return Vectors.wrap(cells);
					}
				};
			}

			// Negative positions address components of the primary-key suffix.
			private int[] coveringColumns(List<Integer> projection) {
				if (projection == null) return null;
				var parts = new int[projection.size()];
				for (int i = 0; i < parts.length; i++) {
					int ordinal = projection.get(i);
					int pk = fixed.definition.keys.indexOf(ordinal);
					if (pk >= 0) {
						parts[i] = -1 - pk;
						continue;
					}
					var fields = index.spec.columns;
					int j = 0;
					while (j < fields.size() && fields.get(j).ordinal != ordinal) j++;
					if (j == fields.size()) return null;
					parts[i] = j;
				}
				return parts;
			}

			private static AVector<ACell> project(AVector<ACell> row, List<Integer> projection) {
				if (projection == null) return row;
				var cells = new ACell[projection.size()];
				for (int i = 0; i < cells.length; i++) cells[i] = row.get(projection.get(i));
				return Vectors.wrap(cells);
			}
		}
	}
}
