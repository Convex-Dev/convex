package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.apache.calcite.runtime.Hook;
import org.apache.calcite.jdbc.CalciteConnection;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.BTreeTable;
import convex.db.lattice.DatabaseComponent;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.TableView;
import convex.lattice.cursor.Root;

class IndexPlanningTest {
	private enum Items implements TableView.Binding {
		INSTANCE;
		@Override public String[] columnNames() { return new String[] {"ID", "LABEL", "PRICE"}; }
		@Override public TableView.ColumnType[] columnTypes() {
			return new TableView.ColumnType[] {() -> "INTEGER", () -> "VARCHAR", () -> "INTEGER"};
		}
		@Override public List<Integer> primaryKey() { return List.of(0); }
	}

	private static String plan(Connection connection, String sql) throws Exception {
		try (var statement = connection.createStatement();
				var rows = statement.executeQuery("EXPLAIN PLAN FOR " + sql)) {
			assertTrue(rows.next());
			return rows.getString(1);
		}
	}

	/** Expose only the ordered API so every request for a row is observable. */
	private static final class Measured implements TableView.Scannable, DatabaseView {
		final BTreeTable table = BTreeTable.forSql(new Root<>(), Items.INSTANCE);
		int scans, visits, probes, orderedVisits;
		long offset;
		List<Integer> columns;
		@Override public String[] getTableNames() { return new String[] {"ITEMS"}; }
		@Override public TableView getTableView(String name) { return "ITEMS".equals(name) ? this : null; }
		@Override public Binding getBinding() { return Items.INSTANCE; }
		@Override public long getRowCount() { return table.view().getRowCount(); }
		@Override public void forEachRow(Consumer<AVector<ACell>> action) { scans++; table.view().forEachRow(action); }
		@Override public boolean anyRow(Predicate<AVector<ACell>> predicate) {
			return table.view().anyRow(row -> { probes++; return predicate.test(row); });
		}
		@Override public List<AccessPath> accessPaths(Scan request) { return table.view().accessPaths(request); }
		@Override public OrderedRows orderedRows(List<Ordering> order, List<Integer> projection) {
			var rows = table.view().orderedRows(order, projection);
			if (rows == null) return null;
			return new OrderedRows(rows.path(), () -> com.google.common.collect.Iterators.transform(rows.rows().iterator(),
					row -> { orderedVisits++; return row; }));
		}
		@Override public boolean tryScan(String name, Scan request, Predicate<AVector<ACell>> visitor) {
			return table.view().tryScan(name, request, row -> { visits++; return visitor.test(row); });
		}
		@Override public Range exactRange(Scan request, int nonNull) {
			var range = table.view().exactRange(request, nonNull);
			if (range == null) return null;
			return new Range() {
				@Override public long count() { return range.count(); }
				@Override public void visit(long skip, List<Integer> projection, Predicate<AVector<ACell>> visitor) {
					offset = skip;
					columns = projection;
					range.visit(skip, projection, row -> { visits++; return visitor.test(row); });
				}
			};
		}
	}

	@Test void orderedJoinConsumesOnlyTheRequestedPageAndLookahead() throws Exception {
		var db = new Measured();
		for (int i = 0; i < 1000; i++) db.table.insert(Vectors.of(i, "red", i));
		String sql = "SELECT a.id, b.id FROM items a JOIN items b ON a.id=b.id LIMIT 3";
		try (var c = ConvexDriver.connectView("SHOP", db); var s = c.createStatement()) {
			String explain = plan(c, sql);
			assertTrue(explain.contains("ConvexOrderedMergeJoin"), explain);
			assertEquals(0, db.orderedVisits);
			try (var rows = s.executeQuery(sql)) {
				for (int i = 0; i < 3; i++) {
					assertTrue(rows.next());
					assertEquals(rows.getLong(1), rows.getLong(2));
				}
				assertFalse(rows.next());
			}
			assertEquals(0, db.scans);
			assertTrue(db.orderedVisits >= 6 && db.orderedVisits <= 8, "Read " + db.orderedVisits + " rows");
		}
	}

	@Test void exactCountsEndpointsExistenceAndRankedPagesAvoidScanning() throws Exception {
		var db = new Measured();
		for (int i = 0; i < 1000; i++) db.table.insert(Vectors.of(i, "red", i));
		db.table.insert(Vectors.of(1000, "red", null));
		db.table.insert(Vectors.of(1001, "blue", null));
		db.table.createIndex("prices", false, List.of(new BTreeTable.Order(1, false), new BTreeTable.Order(2, true)));
		try (var c = ConvexDriver.connectView("SHOP", db); var s = c.createStatement();
				var count = c.prepareStatement("SELECT COUNT(*) FROM items WHERE label = ? AND price >= ? AND price < ?");
				var exists = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM items WHERE label = ? AND price >= ?)")) {
			count.setString(1, "red");
			count.setInt(2, 40);
			count.setInt(3, 940);
			prices(count.executeQuery(), 900);
			exists.setString(1, "red");
			for (int low : List.of(100, 1000)) {
				exists.setInt(2, low);
				try (var r = exists.executeQuery()) {
					assertTrue(r.next());
					assertEquals(low == 100, r.getBoolean(1));
				}
			}
			assertEquals(0, db.probes + db.visits + db.scans);
			String summary = "SELECT MIN(price), MAX(price), COUNT(*) FROM items WHERE label = ";
			try (var r = s.executeQuery(summary + "'red'")) {
				assertTrue(r.next());
				assertEquals(0, r.getInt(1));
				assertEquals(999, r.getInt(2));
				assertEquals(1001, r.getLong(3));
			}
			for (String label : List.of("blue", "missing")) {
				try (var r = s.executeQuery(summary + "'" + label + "'")) {
					assertTrue(r.next());
					assertNull(r.getObject(1));
					assertNull(r.getObject(2));
					assertEquals(label.equals("blue") ? 1 : 0, r.getLong(3));
				}
			}
			assertEquals(2, db.visits);
			prices(s.executeQuery("SELECT price,id FROM items WHERE label='red' ORDER BY price LIMIT 2 OFFSET 997"), 997, 998);
			assertEquals(997, db.offset);
			assertEquals(List.of(2, 0), db.columns);
			assertEquals(4, db.visits);
			assertEquals(0, db.scans);
			try (var r = s.executeQuery("SELECT NOT EXISTS (SELECT 1 FROM items WHERE price IS NOT NULL)")) {
				assertTrue(r.next());
				assertFalse(r.getBoolean(1));
			}
			assertEquals(1, db.probes);
			prices(s.executeQuery("SELECT COUNT(*) FROM items WHERE label='red' AND id <> 5"), 1000);
			prices(s.executeQuery("SELECT COUNT(*) FROM items WHERE label='red' AND price IS NULL"), 1);
			prices(s.executeQuery("SELECT COUNT(*) FROM (SELECT id FROM items ORDER BY id LIMIT 3 OFFSET 999)"), 3);
			prices(s.executeQuery("SELECT id FROM items WHERE EXISTS (SELECT 1 FROM items WHERE label='blue') "
					+ "ORDER BY id DESC LIMIT 1"), 1001);
			prices(s.executeQuery("SELECT id FROM items WHERE NOT EXISTS (SELECT 1 FROM items WHERE label='red')"));
			try (var same = c.prepareStatement("SELECT COUNT(*) FROM items WHERE label=? AND label=?")) {
				same.setString(1, "red");
				same.setString(2, "blue");
				prices(same.executeQuery(), 0);
			}
			int scans = db.scans;
			db.table.dropIndex("prices");
			prices(count.executeQuery(), 900);
			assertTrue(db.scans > scans);
			count.setNull(2, java.sql.Types.INTEGER);
			prices(count.executeQuery(), 0);
		}
	}

	@Test void preparedExistsRechecksCompositeCandidatesAndFallsBackOnlyOnDecline() throws Exception {
		class Composite implements DatabaseView, TableView.Indexed, TableView.Binding {
			final List<AVector<ACell>> rows = List.of(Vectors.of(1, 1, 90), Vectors.of(1, 2, 10), Vectors.of(1, 3, 30));
			int probes, scans;
			boolean available = true;
			@Override public String[] getTableNames() { return new String[]{"ITEMS"}; }
			@Override public TableView getTableView(String name) { return "ITEMS".equals(name) ? this : null; }
			@Override public Binding getBinding() { return this; }
			@Override public String[] columnNames() { return new String[]{"A", "B", "PRICE"}; }
			@Override public ColumnType[] columnTypes() { return new ColumnType[]{() -> "INTEGER", () -> "INTEGER", () -> "INTEGER"}; }
			@Override public List<Integer> primaryKey() { return List.of(0, 1); }
			@Override public long getRowCount() { return rows.size(); }
			@Override public void forEachRow(Consumer<AVector<ACell>> action) { rows.forEach(action); }
			@Override public boolean anyRow(Predicate<AVector<ACell>> match) {
				scans++;
				return rows.stream().anyMatch(match);
			}
			@Override public boolean tryCandidates(Map<Integer, ACell> keys, Consumer<AVector<ACell>> action) {
				probes++;
				assertEquals(Set.of(0, 1), keys.keySet());
				if (!available) return false;
				// Deliberately coarse. The first row passes the price test but has the wrong key.
				for (var row : rows) if (row.get(0).equals(keys.get(0))) action.accept(row);
				return true;
			}
		}
		var db = new Composite();
		try (var c = ConvexDriver.connectView("SHOP", db)) {
			for (boolean negate : List.of(false, true)) {
				String sql = "SELECT " + (negate ? "NOT " : "") + "EXISTS (SELECT 1 FROM items WHERE a=? AND b=? AND price>?)";
				try (var p = c.prepareStatement(sql)) {
					int before = db.probes;
					int scans = db.scans;
					db.available = true;
					p.setInt(1, 1);
					p.setInt(2, 2);
					p.setInt(3, 5);
					assertExists(p, !negate);
					p.setInt(3, 20);
					assertExists(p, negate);
					p.setInt(1, 9);
					assertExists(p, negate);
					p.setNull(1, java.sql.Types.INTEGER);
					assertExists(p, negate);
					assertEquals(before + 3, db.probes);
					assertEquals(scans, db.scans);
					db.available = false;
					p.setInt(1, 1);
					p.setInt(2, 3);
					assertExists(p, !negate);
					assertEquals(before + 4, db.probes);
					assertEquals(scans + 1, db.scans);
				}
			}
		}
	}

	private static void assertExists(java.sql.PreparedStatement query, boolean expected) throws Exception {
		try (var result = query.executeQuery()) {
			assertTrue(result.next());
			assertEquals(expected, result.getObject(1));
			assertFalse(result.next());
		}
	}

	private static class Provider implements TableView.Indexed, DatabaseView {
		String selected;
		int scans;
		boolean available = true;
		boolean parameter;
		double cost = 3;

		@Override public String[] getTableNames() { return new String[] {"ITEMS"}; }
		@Override public TableView getTableView(String name) { return "ITEMS".equals(name) ? this : null; }
		@Override public Binding getBinding() { return Items.INSTANCE; }
		@Override public long getRowCount() { return 1000; }
		@Override public List<AccessPath> accessPaths(Map<Integer, ACell> literals, Set<Integer> parameters) {
			parameter = parameters.contains(1);
			if (!available || !(parameter || literals.containsKey(1))) return List.of();
			return List.of(new AccessPath("expensive", 2, 10000), new AccessPath("label_path", 2, cost));
		}
		@Override public boolean tryCandidates(Map<Integer, ACell> values, Consumer<AVector<ACell>> action) {
			return false;
		}
		@Override public boolean tryCandidates(String path, Map<Integer, ACell> values, Consumer<AVector<ACell>> action) {
			selected = path;
			if (!available) return false;
			visit(action);
			return true;
		}
		@Override public void forEachRow(Consumer<AVector<ACell>> action) {
			scans++;
			visit(action);
		}
		private void visit(Consumer<AVector<ACell>> action) {
			action.accept(Vectors.of(1, "red", 9));
			action.accept(Vectors.of(2, "RED", 12));
		}
	}

	private static final class OrderedProvider extends Provider implements TableView.Scannable {
		int openings, plans, attempts, visits;
		boolean refuse;
		boolean fail;

		@Override public DatabaseView forQuery() {
			openings++;
			return this;
		}

		@Override public List<AccessPath> accessPaths(Scan request) {
			if (!request.order().equals(List.of(new Ordering(2, true, true)))) return List.of();
			plans++;
			return available ? List.of(new AccessPath("price", 1, 1)) : List.of();
		}

		@Override public boolean tryScan(String path, Scan request, Predicate<AVector<ACell>> visitor) {
			assertEquals("price", path);
			attempts++;
			if (fail) throw new IllegalStateException("Provider failed");
			if (!available || refuse) return false;
			visits++;
			if (visitor.test(Vectors.of(2, "RED", 12))) {
				visits++;
				visitor.test(Vectors.of(1, "red", 9));
			}
			return true;
		}
	}

	@Test void joinRechecksCoarseCandidatesAndCanLoseItsIndex() throws Exception {
		var provider = new Provider() {
			int probes, snapshots;
			@Override public DatabaseView forQuery() { snapshots++; return this; }
			@Override public boolean tryCandidates(String path, Map<Integer, ACell> values, Consumer<AVector<ACell>> action) {
				probes++;
				assertTrue(values.containsKey(1));
				return super.tryCandidates(path, values, action);
			}
		};
		try (var c = ConvexDriver.connect("SHOP", DatabaseComponent.create()); var s = c.createStatement()) {
			c.unwrap(CalciteConnection.class).getRootSchema().add("STOCK", new ConvexSchema(provider, "STOCK"));
			s.execute("CREATE TABLE orders (oid INTEGER PRIMARY KEY, colour VARCHAR(20), cutoff INTEGER)");
			s.execute("INSERT INTO orders VALUES (1,'red',8),(2,'red',9),(3,'RED',11),(4,NULL,0),(5,'blue',0)");
			String sql = "SELECT i.price FROM orders o LEFT JOIN stock.items i "
					+ "ON o.colour=i.label AND o.cutoff<i.price ORDER BY o.oid";
			String explain = plan(c, sql);
			assertTrue(explain.contains("ConvexIndexJoin") && explain.contains("label_path"), explain);
			try (var join = c.prepareStatement(sql)) {
				prices(join.executeQuery(), 9, null, 12, null, null);
				assertEquals(4, provider.probes);
				assertEquals(0, provider.scans);
				assertEquals("label_path", provider.selected);
				int before = provider.snapshots;
				provider.available = false;
				prices(join.executeQuery(), 9, null, 12, null, null);
				assertEquals(before + 1, provider.snapshots);
				assertEquals(1, provider.scans);
			}
		}
	}

	@Test void indexedJoinOnCompositePrimaryAndNonUniqueSecondaryKeys() throws Exception {
		try (var c = ConvexDriver.connect("SHOP", DatabaseComponent.create()); var s = c.createStatement()) {
			s.execute("CREATE TABLE orders (oid INTEGER PRIMARY KEY, tenant INTEGER, itemid INTEGER)");
			s.execute("INSERT INTO orders VALUES (1,1,2),(2,1,2),(3,1,900),(4,1,NULL)");
			s.execute("CREATE TABLE items (price INTEGER, tenant INTEGER, id INTEGER, category INTEGER, PRIMARY KEY (tenant,id))");
			for (int i = 0; i < 100; i++) {
				s.execute("INSERT INTO items VALUES (" + (10+i) + ",1," + i + "," + (i/2) + ")");
			}
			s.execute("INSERT INTO items VALUES (999,2,2,NULL)");
			s.execute("CREATE INDEX cat ON items(category)");
			String nullSafe = "SELECT i.price FROM orders o JOIN items i "
					+ "ON o.itemid IS NOT DISTINCT FROM i.category WHERE o.oid=4";
			prices(s.executeQuery(nullSafe), 999);
			String broad = plan(c, "SELECT a.id,b.id FROM items a JOIN items b ON a.category=b.category");
			assertFalse(broad.contains("ConvexIndexJoin"), broad);
			String on = " ON o.itemid=i.id AND o.tenant=i.tenant";
			for (String from : List.of("orders o LEFT JOIN items i", "items i RIGHT JOIN orders o")) {
				String query = "SELECT i.price FROM " + from + on + " ORDER BY o.oid";
				String explain = plan(c, query);
				assertTrue(explain.contains("ConvexIndexJoin") && explain.contains("PRIMARY"), explain);
				prices(s.executeQuery(query), 12, 12, null, null);
			}
			String query = "SELECT i.price FROM orders o JOIN items i ON o.itemid=i.category WHERE o.oid=? ORDER BY i.price";
			String explain = plan(c, query);
			assertTrue(explain.contains("ConvexIndexJoin") && explain.contains("access=[CAT]"), explain);
			try (var join = c.prepareStatement(query)) {
				join.setInt(1, 1);
				prices(join.executeQuery(), 14, 15);
				join.setInt(1, 4);
				prices(join.executeQuery());
				s.execute("DROP INDEX cat");
				join.setInt(1, 2);
				prices(join.executeQuery(), 14, 15);
			}
			prices(s.executeQuery("SELECT o.oid FROM orders o WHERE EXISTS "
					+ "(SELECT 1 FROM items i WHERE i.id=o.itemid AND i.tenant=o.tenant) ORDER BY o.oid"), 1, 2);
			String missing = "SELECT o.oid FROM orders o WHERE NOT EXISTS "
					+ "(SELECT 1 FROM items i WHERE i.id=o.itemid AND i.tenant=o.tenant) ORDER BY o.oid";
			String anti = plan(c, missing);
			assertTrue(anti.contains("ConvexIndexJoin") && anti.contains("access=[PRIMARY]") && anti.contains("joinType=[ANTI]"), anti);
			prices(s.executeQuery(missing), 3, 4);
		}
	}

	@Test void replanOnceOnSameReadScopeAndReuseReplacement() throws Exception {
		var provider = new OrderedProvider();
		try (var c = ConvexDriver.connectView("SHOP", provider);
				var query = c.prepareStatement("SELECT price FROM items WHERE price < ? ORDER BY price DESC LIMIT 1")) {
			int initial = provider.plans;
			assertTrue(initial > 0);
			query.setInt(1, 13);
			prices(query.executeQuery(), 12);
			assertEquals(1, provider.visits);
			assertEquals(initial, provider.plans);
			provider.available = false;
			query.setInt(1, 10);
			prices(query.executeQuery(), 9);
			assertEquals(2, provider.openings);
			assertEquals(2, provider.attempts);
			assertEquals(1, provider.scans);
			assertEquals(initial * 2, provider.plans);
			query.setInt(1, 15);
			prices(query.executeQuery(), 12);
			assertEquals(3, provider.openings);
			assertEquals(2, provider.attempts);
			assertEquals(2, provider.scans);
			assertEquals(initial * 2, provider.plans);
		}
	}

	@Test void boundNullAndProviderErrorsDoNotTriggerReplanning() throws Exception {
		var provider = new OrderedProvider();
		try (var c = ConvexDriver.connectView("SHOP", provider);
				var query = c.prepareStatement("SELECT price FROM items WHERE price < ? ORDER BY price DESC LIMIT 1")) {
			int initial = provider.plans;
			query.setNull(1, java.sql.Types.INTEGER);
			prices(query.executeQuery());
			assertEquals(0, provider.attempts);
			query.setInt(1, 10);
			prices(query.executeQuery(), 9);
			assertEquals(2, provider.visits);
			provider.fail = true;
			var error = assertThrows(java.sql.SQLException.class, query::executeQuery);
			assertTrue(error.getMessage().contains("Provider failed"), error.getMessage());
			assertEquals(2, provider.attempts);
			assertEquals(initial, provider.plans);
		}
	}

	@Test void secondRefusalSortsLocallyWithoutRestarting() throws Exception {
		var provider = new OrderedProvider();
		provider.refuse = true;
		try (var c = ConvexDriver.connectView("SHOP", provider);
				var query = c.prepareStatement("SELECT price FROM items ORDER BY price DESC LIMIT 1")) {
			prices(query.executeQuery(), 12);
			assertEquals(1, provider.openings);
			assertEquals(2, provider.attempts);
			assertEquals(1, provider.scans);
		}
	}

	@Test void directProviderEstimateNeverTruncatesResultsOrBypassesRecheck() throws Exception {
		var provider = new Provider() {
			@Override public List<AccessPath> accessPaths(Map<Integer, ACell> literals, Set<Integer> parameters) {
				return List.of(new AccessPath("probe", 1, 3));
			}
			@Override public boolean tryCandidates(String path, Map<Integer, ACell> values, Consumer<AVector<ACell>> action) {
				if (!super.tryCandidates(path, values, action)) return false;
				action.accept(Vectors.of(3, "red", 15));
				return true;
			}
			@Override public void forEachRow(Consumer<AVector<ACell>> action) {
				super.forEachRow(action);
				action.accept(Vectors.of(3, "red", 15));
			}
		};
		try (var c = ConvexDriver.connectView("SHOP", provider);
				var hook = Hook.PROGRAM.addThread((Object ignored) -> { fail("Expected a direct probe"); });
				var p = c.prepareStatement("SELECT price FROM items WHERE label = ?")) {
			p.setString(1, "red");
			prices(p.executeQuery(), 9, 15);
			assertEquals("probe", provider.selected);
			provider.available = false;
			prices(p.executeQuery(), 9, 15);
			assertEquals(1, provider.scans);
		}
	}

	@Test void calciteFunctionDoesNotPreventAPrimaryKeyProbe() throws Exception {
		class Keyed implements TableView.Keyed, DatabaseView {
			int scans, probes;
			final AVector<ACell> row = Vectors.of(5, "red", 9);
			@Override public String[] getTableNames() { return new String[]{"ITEMS"}; }
			@Override public TableView getTableView(String name) { return "ITEMS".equals(name) ? this : null; }
			@Override public Binding getBinding() { return Items.INSTANCE; }
			@Override public long getRowCount() { return 1000; }
			@Override public AVector<ACell> selectByKey(ACell key) {
				probes++;
				return row.get(0).equals(key) ? row : null;
			}
			@Override public void forEachRow(Consumer<AVector<ACell>> action) {
				scans++;
				action.accept(row);
				action.accept(Vectors.of(6, "blue", 12));
			}
		}
		var db = new Keyed();
		try (var c = ConvexDriver.connectView("SHOP", db); var s = c.createStatement();
				var query = c.prepareStatement("SELECT price FROM items WHERE CHAR_LENGTH(label) = ? AND id = ? AND price > 0")) {
			prices(s.executeQuery("SELECT price FROM items WHERE id = 5 AND CHAR_LENGTH(label) = 3"), 9);
			query.setInt(2, 5);
			query.setInt(1, 3);
			prices(query.executeQuery(), 9);
			query.setInt(1, 4);
			prices(query.executeQuery());
			query.setNull(1, java.sql.Types.INTEGER);
			prices(query.executeQuery());
			assertEquals(0, db.scans);
			assertEquals(4, db.probes);
			prices(s.executeQuery("SELECT price FROM items WHERE id = 5 OR CHAR_LENGTH(label) = 4 ORDER BY id"), 9, 12);
		}
	}

	@Test void calciteFiltersAnIndexedRangeBeforeLimitingThePage() throws Exception {
		var db = new Measured();
		for (int i = 0; i < 1000; i++) db.table.insert(Vectors.of(i, i % 2 == 0 ? "blue" : "red", i));
		db.table.createIndex("prices", false, List.of(new BTreeTable.Order(2, false)));
		try (var c = ConvexDriver.connectView("SHOP", db); var s = c.createStatement()) {
			String sql = "SELECT price FROM items WHERE price >= 40 AND price < 46 "
					+ "AND CHAR_LENGTH(label) = 3 ORDER BY price LIMIT 2";
			prices(s.executeQuery(sql), 41, 43);
			assertEquals(0, db.scans);
			assertEquals(6, db.visits);
		}
	}

	@Test void calciteResidualSurvivesSecondaryIndexWithdrawal() throws Exception {
		var provider = new Provider();
		try (var c = ConvexDriver.connectView("SHOP", provider);
				var query = c.prepareStatement("SELECT price FROM items WHERE label = ? AND CHAR_LENGTH(label) = ?")) {
			query.setString(1, "red");
			query.setInt(2, 3);
			prices(query.executeQuery(), 9);
			assertEquals("label_path", provider.selected);
			assertEquals(0, provider.scans);
			provider.available = false;
			query.setInt(2, 4);
			prices(query.executeQuery());
			assertEquals(1, provider.scans);
		}
	}

	@Test void calciteChoosesBetweenTwoProbesAndAScan() throws Exception {
		var provider = new Provider();
		try (var c = ConvexDriver.connectView("SHOP", provider)) {
			String sql = "SELECT id FROM items WHERE label = 'red'";
			String chosen = plan(c, sql);
			assertTrue(chosen.contains("ConvexIndexScan") && chosen.contains("label_path"), chosen);
			assertFalse(chosen.contains("expensive"), chosen);
			assertEquals(0, provider.scans);
			assertNull(provider.selected);
			provider.cost = 9000;
			String scan = plan(c, sql);
			assertTrue(scan.contains("ConvexTableScan") && !scan.contains("ConvexIndexScan"), scan);
		}
	}

	@Test void preparedProbeRechecksPredicateAndFallsBackWhenWithdrawn() throws Exception {
		var provider = new Provider();
		try (var c = ConvexDriver.connectView("SHOP", provider);
				var query = c.prepareStatement("SELECT id FROM items WHERE label = ? AND price > 5")) {
			assertTrue(provider.parameter);
			for (boolean available : List.of(true, false, true)) {
				provider.available = available;
				query.setString(1, available ? "red" : "RED");
				try (var result = query.executeQuery()) {
					assertTrue(result.next());
					assertEquals(available ? 1 : 2, result.getLong(1));
					assertFalse(result.next());
				}
				assertEquals("label_path", provider.selected);
			}
			assertEquals(1, provider.scans);
		}
	}

	@Test void btreeUsesLiteralCardinalityAndAvoidsBroadProbes() throws Exception {
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, (a, b) -> ((AInteger) a).compareTo((AInteger) b));
		for (int i = 0; i < 512; i++) table.insert(Vectors.of(i, i < 510 ? "red" : "blue", i));
		var database = new BTreeDatabaseView(Map.of("ITEMS", table));
		try (var c = ConvexDriver.connectView("SHOP", database, database, database); var s = c.createStatement()) {
			s.execute("CREATE INDEX by_label ON items (label)");
			s.execute("CREATE INDEX by_price ON items (price)");
			String rare = plan(c, "SELECT id FROM items WHERE label = 'blue'");
			assertTrue(rare.contains("BY_LABEL") && rare.contains("candidates=[2"), rare);
			String common = plan(c, "SELECT id FROM items WHERE label = 'red'");
			assertTrue(common.contains("ConvexTableScan"), common);
			String selective = plan(c, "SELECT id FROM items WHERE label = 'red' AND price = 12");
			assertTrue(selective.contains("BY_PRICE"), selective);
			String primary = plan(c, "SELECT label FROM items WHERE id = 3");
			assertTrue(primary.contains("PRIMARY"), primary);
			try (var result = s.executeQuery("SELECT count(*) FROM items WHERE label = 'red'")) {
				assertTrue(result.next());
				assertEquals(510, result.getLong(1));
			}
		}
	}

	private static void prices(java.sql.ResultSet rows, Integer... expected) throws Exception {
		try (rows) {
			for (Integer price : expected) {
				assertTrue(rows.next(), "Missing " + price);
				if (price == null) assertNull(rows.getObject(1));
				else assertEquals(price.intValue(), rows.getInt(1));
			}
			assertFalse(rows.next());
		}
	}

	@Test void rangeOnSecondColumnOrdersInEitherDirectionAndPagesAfterFiltering() throws Exception {
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, (a, b) -> ((AInteger) a).compareTo((AInteger) b));
		for (int i = 0; i < 512; i++) table.insert(Vectors.of(i, i < 200 ? "red" : "blue", i % 200));
		table.insert(Vectors.of(512, "red", null));
		table.insert(Vectors.of(513, "red", 40));
		var db = new BTreeDatabaseView(Map.of("ITEMS", table));
		try (var c = ConvexDriver.connectView("SHOP", db, db, db); var s = c.createStatement()) {
			s.execute("CREATE INDEX by_label_price ON items (label, price DESC)");
			String red = "SELECT price, id FROM items WHERE label = 'red' ";
			String range = red + "AND price >= 40 AND price < 47 ";
			String page = range + "AND id <> 45 ORDER BY price DESC LIMIT 3 OFFSET 1";
			String explain = plan(c, page);
			assertTrue(explain.contains("ConvexRangeScan") && explain.contains("BY_LABEL_PRICE")
					&& !explain.contains("Sort") && explain.contains("fetch=[3]"), explain);
			prices(s.executeQuery(page), 44, 43, 42);
			prices(s.executeQuery(range + "ORDER BY price"), 40, 40, 41, 42, 43, 44, 45, 46);
			prices(s.executeQuery(red + "AND 40 < price AND price <= 43 ORDER BY price DESC"), 43, 42, 41);
			prices(s.executeQuery(red + "ORDER BY price DESC NULLS FIRST LIMIT 2"), null, 199);
			prices(s.executeQuery(red + "ORDER BY price DESC NULLS LAST LIMIT 2"), 199, 198);
			String bounded = plan(c, red + "AND price BETWEEN 40 AND 43");
			assertTrue(bounded.contains("ConvexRangeScan") && bounded.contains("candidates=[5"), bounded);
			prices(s.executeQuery(red + "AND price BETWEEN 40 AND 43 ORDER BY price"), 40, 40, 41, 42, 43);
			prices(s.executeQuery(red + "AND price < 10 AND price >= 11 ORDER BY price"));
			String ordered = "SELECT price FROM items ORDER BY label DESC, price ASC LIMIT 2";
			String reverse = plan(c, ordered);
			assertTrue(reverse.contains("ConvexRangeScan") && !reverse.contains("Sort"), reverse);
			prices(s.executeQuery(ordered), 0, 1);
			String incompatible = plan(c, "SELECT price FROM items ORDER BY label ASC, price ASC LIMIT 2");
			assertFalse(incompatible.contains("ConvexRangeScan"), incompatible);
			String sorted = plan(c, range + "ORDER BY price");
			assertTrue(sorted.contains("ConvexRangeScan") && !sorted.contains("Sort"), sorted);
			try (var pageQuery = c.prepareStatement(range + "ORDER BY price LIMIT ? OFFSET ?")) {
				pageQuery.setInt(1, 2);
				pageQuery.setInt(2, 2);
				prices(pageQuery.executeQuery(), 41, 42);
				pageQuery.setInt(2, 20);
				prices(pageQuery.executeQuery());
			}
			try (var p = c.prepareStatement("SELECT price FROM items WHERE label = ? AND price < ? ORDER BY price DESC LIMIT 2")) {
				p.setString(1, "red");
				p.setInt(2, 80);
				prices(p.executeQuery(), 79, 78);
				p.setNull(1, java.sql.Types.VARCHAR);
				prices(p.executeQuery());
				p.setString(1, "red");
				s.execute("DROP INDEX by_label_price");
				p.setInt(2, 50);
				prices(p.executeQuery(), 49, 48);
				p.setInt(2, 30);
				prices(p.executeQuery(), 29, 28);
			}
		}
	}

	@Test void nullableUniqueProbeVisitsAllNullsAndRechecksBoundNull() throws Exception {
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, (a, b) -> ((AInteger) a).compareTo((AInteger) b));
		for (int i = 0; i < 100; i++) table.insert(Vectors.of(i, i < 3 ? null : "item" + i, i));
		var database = new BTreeDatabaseView(Map.of("ITEMS", table));
		try (var c = ConvexDriver.connectView("SHOP", database, null, database); var s = c.createStatement()) {
			s.execute("CREATE UNIQUE INDEX names ON items (label)");
			String sql = "SELECT id FROM items WHERE label IS NULL";
			String explanation = plan(c, sql);
			assertTrue(explanation.contains("NAMES") && explanation.contains("candidates=[3"), explanation);
			try (var rows = s.executeQuery(sql)) {
				int count = 0;
				while (rows.next()) count++;
				assertEquals(3, count);
			}
			try (var p = c.prepareStatement("SELECT id FROM items WHERE label = ?")) {
				p.setNull(1, java.sql.Types.VARCHAR);
				try (var r = p.executeQuery()) { assertFalse(r.next()); }
				p.setString(1, "item75");
				try (var r = p.executeQuery()) {
					assertTrue(r.next());
					assertEquals(75, r.getInt(1));
					assertFalse(r.next());
				}
			}
		}
	}
}
