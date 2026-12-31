package convex.db.lattice;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AOrderedTree;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.OrderedTrees;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBool;
import convex.db.lattice.BTreeTable.Index;
import convex.db.lattice.BTreeTable.Order;

/** Shared access paths over immutable secondary roots. Only B-tree tables
 * supply an ordered primary tree. Row resolution always uses this snapshot. */
abstract class IndexedTableView implements TableView.Keyed, TableView.Indexed, TableView.Scannable {
	final Map<String, SecondaryIndex> indexes;
	private final List<Integer> keys;
	private final ColumnType[] types;
	private final List<Order> sqlPrimary;

	IndexedTableView(List<Integer> keys, ColumnType[] types, List<Order> sqlPrimary, Map<String, SecondaryIndex> indexes) {
		this.indexes = indexes;
		this.keys = keys;
		this.types = types;
		this.sqlPrimary = sqlPrimary;
	}

	AOrderedTree<ACell, AVector<ACell>> primary() { return null; }
	abstract AOrderedTree<AVector<ACell>, ACell> secondary(String name);
	// Never pay for an index refresh just to estimate the cost of an alternative.
	boolean ready() { return true; }
	TableView.Keyed source() { return this; }
	Function<ACell, AVector<ACell>> lookup() { return this::selectByKey; }

	@Override public List<IndexInfo> indexes() {
		var result = new ArrayList<IndexInfo>();
		result.add(new IndexInfo(null, true, true, getBinding().primaryKey().stream()
				.map(i -> new IndexColumn(i, sqlPrimary.isEmpty() ? Direction.UNSPECIFIED : Direction.ASC)).toList()));
		for (var index : indexes.values()) {
			var columns = new ArrayList<IndexColumn>();
			for (var column : index.spec.columns()) {
				var direction = index.sqlOrder.isEmpty() ? Direction.UNSPECIFIED
						: index.sqlOrder.get(columns.size()).descending() ? Direction.DESC : Direction.ASC;
				columns.add(new IndexColumn(column.ordinal(), direction));
			}
			result.add(new IndexInfo(index.spec.name(), index.spec.unique(), false, columns));
		}
		return List.copyOf(result);
	}

	// Mixed numeric comparisons and dynamic types can have different SQL
	// equality and index orders. Stop the usable prefix at such a column.
	private boolean usable(int column, Map<Integer, ACell> equalities) {
		if (!equalities.containsKey(column)) return false;
		return compatible(column, equalities.get(column));
	}

	private boolean compatible(int column, ACell value) {
		if (value == null) return true;
		return switch (types[column].typeName()) {
			case "INTEGER", "BIGINT", "DATE", "TIMESTAMP" -> value instanceof AInteger;
			case "CHAR", "VARCHAR" -> value instanceof AString;
			case "BLOB", "VARBINARY" -> value instanceof ABlob;
			case "BOOLEAN" -> value instanceof CVMBool;
			default -> false;
		};
	}

	private static AVector<ACell> prefix(Index spec, int length, Map<Integer, ACell> values) {
		ACell[] parts = new ACell[length];
		for (int i = 0; i < length; i++) parts[i] = values.get(spec.columns().get(i).ordinal());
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

	int primaryPrefixLength(Map<Integer, ACell> values, Set<Integer> parameters) {
		int length = 0;
		for (int column : keys) {
			if (!usable(column, values) && !parameters.contains(column)) break;
			length++;
		}
		return length;
	}

	private AVector<ACell> primaryPrefix(Map<Integer, ACell> values, int length) {
		ACell[] parts = new ACell[length];
		for (int i = 0; i < length; i++) parts[i] = values.get(keys.get(i));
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
		if (pk == keys.size()) {
			return List.of(new AccessPath(primaryPath(), 1, depth));
		}
		var paths = new ArrayList<AccessPath>();
		if (pk > 0 && !sqlPrimary.isEmpty()) {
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
			for (var column : spec.columns()) {
				if (usable(column.ordinal(), literals)) {
					if (length == known) known++;
					if (literals.get(column.ordinal()) == null) nonNull = false;
				} else if (!parameters.contains(column.ordinal())) break;
				length++;
			}
			if (length == 0) continue;
			boolean point = spec.unique() && nonNull && length == spec.columns().size();
			double rows = count;
			if (point) {
				rows = 1;
			} else {
				if (!ready()) known = 0;
				if (known > 0) {
					var tree = secondary(spec.name());
					var key = prefix(spec, known, literals);
					rows = OrderedTrees.seekAfterPrefix(tree, key) - OrderedTrees.seekPrefix(tree, key);
				}
				// Calcite's default equality selectivity for the unknown suffix.
				if (length > known) rows *= Math.pow(0.15, length - known);
			}
			paths.add(new AccessPath(spec.name(), rows, depth * ((point ? 1 : 2) + rows)));
		}
		return paths;
	}

	@Override public boolean tryCandidates(Map<Integer, ACell> equalities, Consumer<AVector<ACell>> action) {
		return tryCandidates(null, equalities, action);
	}

	@Override public boolean tryCandidates(String name, Map<Integer, ACell> equalities, Consumer<AVector<ACell>> action) {
		int pk = primaryPrefixLength(equalities, Set.of());
		if (pk == keys.size()) {
			var key = pk == 1 ? equalities.get(keys.getFirst()) : primaryPrefix(equalities, pk);
			var row = selectByKey(key);
			if (row != null) action.accept(row);
			return true;
		}
		if (pk > 0 && !sqlPrimary.isEmpty() && (name == null || name.equals(primaryPath()))) {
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
		var index = secondary(best.name());
		var rows = lookup();
		if (best.unique() && length == best.columns().size() && !key.contains(null)) {
			var first = OrderedTrees.firstEntryWithPrefix(index, key);
			if (first != null) action.accept(rows.apply(first.getKey().get(length)));
			return true;
		}
		long start = OrderedTrees.seekPrefix(index, key);
		long end = OrderedTrees.seekAfterPrefix(index, key);
		// A bound parameter may cover most of the table. A sequential scan
		// then saves a primary lookup for each matching secondary entry.
		long count = getRowCount();
		if (levels(count) * (end - start) > count) return false;
		index.forEach(start, end, (k, ignored) -> action.accept(rows.apply(k.get(k.count() - 1))));
		return true;
	}

	private int usablePrefix(Index index, Map<Integer, ACell> equalities) {
		int length = 0;
		for (var column : index.columns()) {
			if (!usable(column.ordinal(), equalities)) break;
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
	private long seek(SecondaryIndex index, AVector<ACell> key, boolean after) {
		if (index == null && keys.size() == 1) {
			var tree = primary();
			if (key.isEmpty()) return after ? tree.count() : 0;
			long position = tree.seek(key.get(0));
			if (after && position < tree.count() && tree.comparator().compare(tree.entryAt(position).getKey(), key.get(0)) == 0) position++;
			return position;
		}
		AOrderedTree<AVector<ACell>, ?> tree = index == null ? compositePrimary() : secondary(index.spec.name());
		return after ? OrderedTrees.seekAfterPrefix(tree, key) : OrderedTrees.seekPrefix(tree, key);
	}

	private Window window(SecondaryIndex index, Scan request) {
		return window(index, request, false, -1, false);
	}

	private Window window(SecondaryIndex index, Scan request, boolean exact, int nonNullColumn, boolean estimate) {
		// An arbitrary Java comparator can group SQL-distinct keys or
		// reverse their order. Only declared SQL orders justify bounds.
		var order = index == null ? sqlPrimary : index.sqlOrder;
		if (order.isEmpty()) return null;
		var values = request.equalities();
		int known = index == null ? primaryPrefixLength(values, Set.of()) : usablePrefix(index.spec, values);
		int length = known;
		while (length < order.size()) {
			int column = order.get(length).ordinal();
			if (!request.parameters().contains(column) && !usable(column, values)) break;
			length++;
		}
		int next = length;
		Boolean reverse = null;
		for (var sort : request.order()) {
			if (usable(sort.column(), values) || request.parameters().contains(sort.column())) continue;
			if (next == order.size()) return null;
			var field = order.get(next++);
			if (field.ordinal() != sort.column() || (index != null && sort.nullsFirst() != sort.descending())) return null;
			boolean backwards = field.descending() != sort.descending();
			if (reverse != null && reverse != backwards) return null;
			reverse = backwards;
		}
		var range = length < order.size() ? order.get(length) : null;
		boolean bounded = range != null && request.bounds().stream().anyMatch(b ->
				b.column() == range.ordinal() && compatible(b.column(), b.value()));
		if (exact) {
			if (known != values.size() || !request.parameters().isEmpty()) return null;
			for (var bound : request.bounds()) {
				if (range == null || bound.column() != range.ordinal() || bound.value() == null
						|| !compatible(bound.column(), bound.value())) return null;
			}
			if (nonNullColumn >= 0 && !values.containsKey(nonNullColumn)
					&& (range == null || nonNullColumn != range.ordinal())) return null;
		} else {
			if (!bounded && request.order().isEmpty()) return null;
			if (!bounded && reverse == null && length == 0) return null;
		}

		if (estimate && index != null && !ready()) {
			double fraction = Math.pow(0.15, length) * (bounded ? 0.5 : 1);
			return new Window(0, getRowCount(), Boolean.TRUE.equals(reverse), fraction, length, bounded ? 1 : 0);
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
				if (bound.column() != range.ordinal() || !compatible(bound.column(), bound.value())) continue;
				usedBounds++;
				if (known < length || bound.value() == null) {
					selectivity *= 0.5;
					continue;
				}
				var endpoint = key.append(bound.value());
				boolean lower = bound.lower() != range.descending();
				long position = seek(index, endpoint, lower != bound.inclusive());
				if (lower) start = Math.max(start, position);
				else if (end < 0 || position < end) end = position;
			}
			// Comparisons exclude null. Ascending SQL indexes sort it last.
			if (index != null && known == length) {
				if (range.descending() && start < 0) start = seek(index, key.append(null), true);
				if (!range.descending() && end < 0) end = seek(index, key.append(null), false);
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
			var run = window(index, request, false, -1, true);
			if (run != null) result.add(run.path(index.spec.name(), request, depth, depth));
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
		var run = window(null, request, true, nonNullColumn, false);
		if (run != null) return new TreeRange(null, run);
		for (var index : indexes.values()) {
			run = window(index, request, true, nonNullColumn, false);
			if (run != null) return new TreeRange(index, run);
		}
		return null;
	}

	@Override public OrderedRows orderedRows(List<Ordering> order, List<Integer> projection) {
		if (order.isEmpty()) {
			var tree = primary();
			if (tree == null) return null;
			var all = new Window(0, tree.count(), false, 1, 0, 0);
			return new TreeRange(null, all).ordered(primaryPath(), projection, 1);
		}
		var request = new Scan(Map.of(), Set.of(), List.of(), order, Long.MAX_VALUE);
		var run = window(null, request, true, -1, true);
		if (run != null) return new TreeRange(null, run).ordered(primaryPath(), projection, 1);
		// A secondary key and its primary suffix can cover even a full row.
		var all = projection == null ? java.util.stream.IntStream.range(0, types.length)
				.boxed().toList() : projection;
		OrderedRows best = null;
		for (var index : indexes.values()) {
			run = window(index, request, true, -1, true);
			if (run == null) continue;
			var range = new TreeRange(index, run);
			if (range.coveringColumns(all) != null) return range.ordered(index.spec.name(), all, 1);
			if (best == null) best = range.ordered(index.spec.name(), projection, levels(run.end));
		}
		return best;
	}

	private final class TreeRange implements Range {
		private final SecondaryIndex index;
		private final Window run;

		TreeRange(SecondaryIndex index, Window run) {
			this.index = index;
			this.run = run;
		}

		@Override public long count() { return run.end - run.start; }

		OrderedRows ordered(String name, List<Integer> projection, double cost) {
			var path = new AccessPath(name, count(), count() * cost);
			return new OrderedRows(path, () -> iterator(0, projection, true));
		}

		@Override public void visit(long offset, List<Integer> projection, Predicate<AVector<ACell>> visitor) {
			var rows = iterator(offset, projection, false);
			while (rows.hasNext()) if (!visitor.test(rows.next())) break;
		}

		private Iterator<AVector<ACell>> iterator(long offset, List<Integer> projection, boolean full) {
			if (offset < 0) throw new IllegalArgumentException("Negative offset");
			// For a whole ordered scan, planning may only have had an estimate.
			var tree = index == null ? null : secondary(index.spec.name());
			long end = full && tree != null ? tree.count() : run.end;
			long size = end - run.start;
			if (offset >= size) return java.util.Collections.emptyIterator();
			long start = run.reverse ? end - offset : run.start + offset;
			var columns = index == null ? null : coveringColumns(projection);
			var rows = index != null && columns == null ? lookup() : null;
			var primaryEntries = index == null ? primary().listIterator(start) : null;
			var entries = tree == null ? null : tree.listIterator(start);
			return new Iterator<>() {
				long remaining = size - offset;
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
					if (columns == null) return project(rows.apply(pk), projection);
					var cells = new ACell[columns.length];
					for (int j = 0; j < cells.length; j++) {
						int part = columns[j];
						cells[j] = part >= 0 ? key.get(part) : keys.size() == 1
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
				int pk = keys.indexOf(ordinal);
				if (pk >= 0) {
					parts[i] = -1 - pk;
					continue;
				}
				var fields = index.spec.columns();
				int j = 0;
				while (j < fields.size() && fields.get(j).ordinal() != ordinal) j++;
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
