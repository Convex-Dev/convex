package convex.test.db;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.StandardType;
import convex.db.lattice.TableView;
import convex.db.lattice.TableView.Bound;
import convex.db.lattice.TableView.Ordering;
import convex.db.lattice.TableView.Scan;

/**
 * Read-only smoke checks for small provider fixtures. Returns the first violation
 * or null. Exceptions from the provider propagate. The full scan is the reference
 * unless the caller supplies independently expected visible rows.
 */
public final class TableViewChecks {
	private final TableView table;
	private final List<AVector<ACell>> rows = new ArrayList<>();
	private final TableView.ColumnType[] types;

	private TableViewChecks(TableView table) {
		this.table = table;
		types = table.getBinding().columnTypes();
		table.forEachRow(rows::add);
	}

	/** Check each advertised table within one query scope. */
	public static String checkDatabase(DatabaseView database) {
		var snapshot = database.forQuery();
		var names = new HashSet<String>();
		for (String name : snapshot.getTableNames()) {
			if (!names.add(name)) return "Duplicate table " + name;
			var table = snapshot.getTableView(name);
			if (table == null) return "Missing table " + name;
			String problem = check(table);
			if (problem != null) return name + ": " + problem;
		}
		return null;
	}

	/** Check every supported read path against one snapshot's full scan. */
	public static String check(TableView table) {
		return check(table, null, List.of());
	}

	/** Also verify the visible multiset and probe absent or hidden primary keys. */
	public static String check(TableView table, List<AVector<ACell>> expected, List<? extends ACell> absentKeys) {
		try {
			new TableViewChecks(table).verify(expected, absentKeys);
			return null;
		} catch (Violation e) {
			return e.getMessage();
		}
	}

	private static final class Violation extends RuntimeException {
		private static final long serialVersionUID = 1L;
		Violation(String message) { super(message); }
	}

	private static void require(boolean valid, String message) {
		if (!valid) throw new Violation(message);
	}

	private static Map<AVector<ACell>, Integer> bag(Iterable<AVector<ACell>> rows) {
		var result = new HashMap<AVector<ACell>, Integer>();
		for (var row : rows) result.merge(row, 1, Integer::sum);
		return result;
	}

	private static AVector<ACell> project(AVector<ACell> row, List<Integer> columns) {
		return Vectors.create(columns.stream().map(i -> row.get(i)).toArray(ACell[]::new));
	}

	private void verify(List<AVector<ACell>> expected, List<? extends ACell> absentKeys) {
		var binding = table.getBinding();
		require(binding.columnNames().length == types.length, "Column name/type count mismatch");
		if (expected != null) require(bag(expected).equals(bag(rows)), "Unexpected rows in full scan");
		require(table.countRows() == rows.size(), "countRows disagrees with full scan");
		require(table.anyRow(r -> true) == !rows.isEmpty() && !table.anyRow(r -> false), "Incorrect anyRow");
		var keys = binding.primaryKey();
		checkColumns(keys);
		var seen = new HashSet<ACell>();
		for (var row : rows) {
			require(row != null && row.count() == types.length, "Invalid row width");
			for (int i = 0; i < types.length; i++) {
				require(row.get(i) != null || binding.nullable(i) && !keys.contains(i), "Null in required column " + i);
			}
			if (keys.isEmpty()) continue;
			ACell key = keys.size() == 1 ? row.get(keys.get(0)) : project(row, keys);
			require(seen.add(key), "Duplicate primary key");
			if (table instanceof TableView.Keyed keyed) require(row.equals(keyed.selectByKey(key)), "Incorrect primary lookup");
		}
		if (table instanceof TableView.Keyed keyed) {
			for (var key : absentKeys) require(keyed.selectByKey(key) == null, "Absent key returned a row");
		}
		var names = new HashSet<String>();
		var prefixes = new HashSet<List<Integer>>();
		boolean primary = false;
		for (var index : table.indexes()) {
			var columns = index.columns().stream().map(TableView.IndexColumn::ordinal).toList();
			require(!columns.isEmpty(), "Empty index");
			checkColumns(columns);
			if (index.name() != null) require(names.add(index.name()), "Duplicate index name");
			if (index.primary()) {
				require(!primary && index.unique() && columns.equals(keys), "Invalid primary index");
				primary = true;
			}
			if (index.unique()) {
				var distinct = new HashSet<AVector<ACell>>();
				for (var row : rows) {
					if (columns.stream().allMatch(i -> row.get(i) != null)) {
						require(distinct.add(project(row, columns)), "Duplicate unique key in " + index.name());
					}
				}
			}
			for (int n = 1; n <= columns.size(); n++) prefixes.add(columns.subList(0, n));
		}
		for (int i = 0; i < types.length; i++) prefixes.add(List.of(i));
		if (table instanceof TableView.Scannable scan) {
			ordered(scan, List.of());
			scan(scan, new Scan(Map.of(), Set.of(), List.of(), List.of(), 1), rows, -1);
		}
		for (var columns : prefixes) probe(columns);
		var repeat = new ArrayList<AVector<ACell>>();
		table.forEachRow(repeat::add);
		require(bag(rows).equals(bag(repeat)), "Full scan changed");
	}

	private void checkColumns(List<Integer> columns) {
		require(new HashSet<>(columns).size() == columns.size(), "Repeated key column");
		for (int i : columns) require(i >= 0 && i < types.length, "Invalid key column " + i);
	}

	private void probe(List<Integer> columns) {
		int last = columns.get(columns.size() - 1);
		var compare = comparator(last);
		var probes = new HashSet<Map<Integer, ACell>>();
		for (var row : rows) {
			var eq = new HashMap<Integer, ACell>();
			for (int i : columns) eq.put(i, row.get(i));
			probes.add(eq);
		}
		probes.add(Collections.singletonMap(last, null));
		for (var eq : probes) {
			var matches = rows.stream().filter(row -> matches(row, eq)).toList();
			if (table instanceof TableView.Indexed indexed) {
				var result = new ArrayList<AVector<ACell>>();
				candidates("tryCandidates", indexed.tryCandidates(eq, result::add), result, matches);
				for (var path : indexed.accessPaths(eq, Set.of())) {
					result.clear();
					candidates(path.name(), indexed.tryCandidates(path.name(), eq, result::add), result, matches);
				}
			}
			if (table instanceof TableView.Scannable scan) {
				scan(scan, new Scan(eq, Set.of(), List.of(), List.of(), 1), matches, -1);
			}
		}
		if (!(table instanceof TableView.Scannable scan) || compare == null) return;
		for (boolean reverse : List.of(false, true)) {
			var order = List.of(new Ordering(last, reverse, reverse));
			ordered(scan, order);
			scan(scan, new Scan(Map.of(), Set.of(), List.of(), order, 1), rows, last);
			for (var row : rows) {
				var value = row.get(last);
				if (value == null) continue;
				var prefix = new HashMap<Integer, ACell>();
				for (int i : columns) if (i != last) prefix.put(i, row.get(i));
				var bound = new Bound(last, !reverse, !reverse, value);
				var matches = rows.stream().filter(r -> matches(r, prefix) && r.get(last) != null
						&& (compare.compare(r.get(last), value) >= 0) != reverse).toList();
				scan(scan, new Scan(prefix, Set.of(), List.of(bound), order, 1), matches, last);
				break;
			}
		}
	}

	private static boolean matches(AVector<ACell> row, Map<Integer, ACell> eq) {
		return eq.entrySet().stream().allMatch(e -> Objects.equals(row.get(e.getKey()), e.getValue()));
	}

	private void candidates(String name, boolean used, List<AVector<ACell>> result, List<AVector<ACell>> matches) {
		if (!used) {
			require(result.isEmpty(), name + " emitted rows before declining");
			return;
		}
		var actual = bag(result);
		var visible = bag(rows);
		actual.forEach((r, n) -> require(n <= visible.getOrDefault(r, 0), name + " returned hidden or repeated rows"));
		bag(matches).forEach((r, n) -> require(n <= actual.getOrDefault(r, 0), name + " missed matching rows"));
	}

	private void scan(TableView.Scannable table, Scan request, List<AVector<ACell>> matches, int column) {
		for (var path : table.accessPaths(request)) {
			var result = new ArrayList<AVector<ACell>>();
			boolean used = table.tryScan(path.name(), request, result::add);
			candidates(path.name(), used, result, matches);
			checkOrder(request.order(), result);
			result.clear();
			boolean stopped = table.tryScan(path.name(), request, r -> { result.add(r); return false; });
			require(result.size() <= (stopped ? 1 : 0), path.name() + " ignored stop or emitted before declining");
		}
		exact(table.exactRange(request, -1), request.order(), matches);
		if (column >= 0) exact(table.exactRange(request, column), request.order(),
				matches.stream().filter(row -> row.get(column) != null).toList());
	}

	private void exact(TableView.Range range, List<Ordering> order, List<AVector<ACell>> matches) {
		if (range == null) return;
		require(range.count() == matches.size(), "Incorrect range count");
		var result = new ArrayList<AVector<ACell>>();
		range.visit(0, null, result::add);
		require(bag(result).equals(bag(matches)), "Incorrect exact range");
		checkOrder(order, result);
		int offset = result.size() / 2;
		var projection = projection();
		var page = new ArrayList<AVector<ACell>>();
		range.visit(offset, projection, r -> { page.add(r); return false; });
		require(page.equals(result.stream().skip(offset).limit(1).map(r -> project(r, projection)).toList()),
				"Incorrect offset, projection or early stop");
		range.visit(result.size(), null, r -> { throw new Violation("Read past end of range"); });
	}

	private List<Integer> projection() {
		return types.length == 0 ? List.of() : List.of(types.length - 1, 0, 0);
	}

	private void ordered(TableView.Scannable table, List<Ordering> order) {
		var stream = table.orderedRows(order, null);
		if (stream != null) {
			for (int attempt = 0; attempt < 2; attempt++) {
				var result = new ArrayList<AVector<ACell>>();
				stream.rows().forEach(result::add);
				require(bag(rows).equals(bag(result)), "Incorrect ordered join input");
				checkOrder(order, result);
			}
		}
		var projection = projection();
		var projected = table.orderedRows(order, projection);
		if (projected != null) require(bag(projected.rows()).equals(bag(rows.stream()
				.map(row -> project(row, projection)).toList())), "Incorrect projected join input");
	}

	// Probe only orders with a known comparison. No provider dependency.
	private Comparator<ACell> comparator(int column) {
		return StandardType.orderFor(types[column].typeName());
	}

	private void checkOrder(List<Ordering> order, List<AVector<ACell>> result) {
		if (order.isEmpty()) return;
		var key = order.get(0);
		var compare = comparator(key.column());
		if (key.descending()) compare = compare.reversed();
		compare = key.nullsFirst() ? Comparator.nullsFirst(compare) : Comparator.nullsLast(compare);
		for (int i = 1; i < result.size(); i++) {
			require(compare.compare(result.get(i - 1).get(key.column()), result.get(i).get(key.column())) <= 0,
					"Incorrect order on column " + key.column());
		}
	}
}
