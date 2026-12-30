package convex.db.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.cvm.CVMEncoder;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Format;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.db.calcite.BTreeDatabaseView;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.BTreeTable.Column;
import convex.db.lattice.BTreeTable.Index;
import convex.lattice.MapComponent;
import convex.lattice.MergeConflictException;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;
import convex.test.db.TableViewChecks;

class BTreeTableTest {

	private enum Items implements TableView.Binding {
		INSTANCE;
		@Override public String[] columnNames() { return new String[] {"ID", "LABEL", "PRICE"}; }
		@Override public TableView.ColumnType[] columnTypes() {
			return new TableView.ColumnType[] {() -> "INTEGER", () -> "VARCHAR", () -> "INTEGER"};
		}
		@Override public List<Integer> primaryKey() { return List.of(0); }
	}

	private static final Comparator<ACell> IDS = (a, b) -> ((AInteger) a).compareTo((AInteger) b);
	private static final Comparator<AString> LABELS = Comparator.nullsLast(
			Comparator.comparing(AString::toString, String.CASE_INSENSITIVE_ORDER));

	private static final Index LABEL = new Index("label", new Column(1, LABELS));
	private static final Column PRICE = new Column(2, Comparator.nullsLast(IDS));
	private static final Index BY_PRICE = new Index("price", PRICE);
	private static final Index BOTH = new Index("both", new Column(1, LABELS), PRICE);

	private static BTreeTable table() {
		return new BTreeTable(new Root<>(), Items.INSTANCE, IDS, LABEL, BY_PRICE, BOTH);
	}

	private static List<AVector<ACell>> matches(BTreeTable.View view, String label) {
		var rows = new ArrayList<AVector<ACell>>();
		view.forEachMatch("label", Vectors.of(label), rows::add);
		return rows;
	}

	@Test void prepareAndRefreshAcrossWritesThenPublishWithTheDraft() throws Exception {
		var db = DatabaseComponent.create();
		var provider = BTreeTableProvider.INSTANCE;
		var types = new StandardType[]{StandardType.INTEGER, StandardType.VARCHAR, StandardType.INTEGER};
		db.createTable("T", Items.INSTANCE.columnNames(), types, List.of(2, 0));
		db.edit("T", provider, table -> {
			for (int i = 0; i < 96; i++) table.insert(Vectors.of(i, "v" + i, i % 2));
		});
		var initial = (BTreeTable.View) db.getTableView("T");
		var orders = List.of(new BTreeTable.Order(1, true));
		var build = initial.prepareIndex("label", true, orders);
		assertSame(build, build.catchUp(initial));
		assertEquals(96, build.tree().count());
		assertTrue(initial.indexNames().isEmpty());
		db.edit("T", provider, table -> {
			table.put(Vectors.of(2, "v3", 0));
			table.put(Vectors.of(3, "v2", 1));
			for (int i = 4; i < 87; i++) assertTrue(table.deleteByKey(Vectors.of(i % 2, i)));
			table.insert(Vectors.of(96, null, 0));
			table.insert(Vectors.of(97, null, 1));
		});
		var refreshed = build.catchUp((BTreeTable.View) db.getTableView("T"));
		assertEquals(15, refreshed.tree().count());
		var draft = db.fork();
		draft.edit("T", provider, table -> {
			table.put(Vectors.of(98, "v4", 0));
			table.createIndex("other", false, List.of(new BTreeTable.Order(0, false)));
			assertTrue(table.installIndex(refreshed));
			assertFalse(table.installIndex(build));
		});
		assertNull(db.indexOwner("label"));
		assertEquals("T", draft.indexOwner("label"));
		draft.sync();
		var state = RT.<AString, AVector<ACell>>ensureHashMap(CVMEncoder.INSTANCE.decodeMultiCell(Format.encodeMultiCell(db.value(), true)));
		var reopened = new DatabaseComponent(Cursors.root(state));
		var result = (BTreeTable.View) reopened.getTableView("T");
		assertEquals(Set.of("label", "other"), result.indexNames());
		assertEquals(16, result.secondary("label").count());
		assertNull(TableViewChecks.check(result));
		assertEquals(96, initial.countRows());
		assertTrue(initial.indexNames().isEmpty());
		reopened.createTable("T2", Items.INSTANCE.columnNames(), types, List.of(2, 0));
		assertThrows(IllegalArgumentException.class, () -> reopened.edit("T2", provider, t -> t.installIndex(build)));
		assertTrue(((BTreeTable.View) reopened.getTableView("T2")).indexNames().isEmpty());
	}

	@Test void failedIndexInstallationPreservesEarlierWorkAndCanBeRetried() {
		var table = BTreeTable.forSql(new Root<>(), Items.INSTANCE);
		var build = table.view().prepareIndex("unique", true, List.of(new BTreeTable.Order(1, false)));
		var draft = table.fork();
		draft.insert(Vectors.of(1, "same", 2));
		draft.insert(Vectors.of(2, "same", 3));
		var before = draft.value();
		assertThrows(DuplicateKeyException.class, () -> draft.installIndex(build));
		assertSame(before, draft.value());
		assertThrows(IllegalArgumentException.class, () -> table().installIndex(build));
		draft.put(Vectors.of(1, "other", 2));
		assertTrue(draft.installIndex(build));
		draft.sync();
		assertThrows(DuplicateKeyException.class, () -> table.insert(Vectors.of(3, "same", 1)));
		assertEquals(2, table.view().secondary("unique").count());
	}

	@Test void sqlRangesMatchSortedRowsAcrossBoundsDirectionsAndIndexChanges() {
		var table = table();
		for (int i = 0; i < 256; i++) table.insert(Vectors.of(i, "red", i % 13 == 0 ? null : i % 31));
		var mounted = new BTreeDatabaseView(Map.of("ITEMS", table));
		var original = mounted.forQuery();
		var before = original.getTableView("ITEMS");
		for (boolean descending : List.of(false, true)) {
			assertTrue(table.createIndex("ordered", false, List.of(new BTreeTable.Order(2, descending))));
			var view = table.view();
			assertTrue(table.dropIndex("ordered"));
			assertSame(before, original.getTableView("ITEMS"));
			for (boolean reverse : List.of(false, true)) {
				var order = List.of(new TableView.Ordering(2, reverse, reverse));
				for (boolean lower : List.of(false, true)) {
					for (boolean inclusive : List.of(false, true)) {
						var bound = new TableView.Bound(2, lower, inclusive, CVMLong.create(19));
						var request = new TableView.Scan(Map.of(), Set.of(), List.of(bound), order, Long.MAX_VALUE);
						var prices = new ArrayList<Long>();
						view.forEachRow(row -> {
							if (row.get(2) == null) return;
							long value = ((AInteger) row.get(2)).longValue();
							if (value == 19 ? inclusive : lower == (value > 19)) prices.add(value);
						});
						prices.sort(reverse ? Comparator.reverseOrder() : Comparator.naturalOrder());
						var paths = view.accessPaths(request);
						assertEquals(1, paths.size()); // custom comparators offer no SQL order
						assertEquals(prices.size(), paths.getFirst().rows());
						var actual = new ArrayList<Long>();
						assertTrue(view.tryScan("ordered", request, row -> actual.add(((AInteger) row.get(2)).longValue())));
						assertEquals(prices, actual);
						var exact = view.exactRange(request, -1);
						assertEquals(prices.size(), exact.count());
						for (int skip : List.of(0, 17, prices.size(), prices.size() + 1)) {
							actual.clear();
							exact.visit(skip, List.of(2), row -> actual.add(((AInteger) row.get(0)).longValue()));
							assertEquals(prices.stream().skip(skip).toList(), actual);
						}
						assertNull(table.view().exactRange(request, -1));
						assertFalse(table.view().tryScan("ordered", request, row -> fail("Dropped index")));
					}
				}
			}
		}
	}

	@Test void coveringProjectionNeverProbesThePrimaryTree() {
		var comparisons = new java.util.concurrent.atomic.AtomicInteger();
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, (a, b) -> {
			comparisons.incrementAndGet();
			return IDS.compare(a, b);
		});
		for (int i = 0; i < 100; i++) table.insert(Vectors.of(i, "red", 100 - i));
		table.createIndex("prices", false, List.of(new BTreeTable.Order(2, false)));
		var request = new TableView.Scan(Map.of(), Set.of(), List.of(),
				List.of(new TableView.Ordering(2, false, false)), 1);
		var range = table.view().exactRange(request, -1);
		comparisons.set(0);
		var rows = new ArrayList<AVector<ACell>>();
		range.visit(97, List.of(2, 0, 2), rows::add);
		assertEquals(List.of(Vectors.of(98, 2, 98), Vectors.of(99, 1, 99), Vectors.of(100, 0, 100)), rows);
		assertEquals(0, comparisons.get());
		rows.clear();
		range.visit(97, List.of(1, 0), row -> { rows.add(row); return false; });
		assertEquals(List.of(Vectors.of("red", 2)), rows);
		assertTrue(comparisons.get() > 0);
	}

	@Test void duplicatesMoveAndDeleteInOneSnapshot() {
		var table = table();
		assertEquals(0, table.view().getRowCount());
		assertFalse(table.deleteByKey(CVMLong.ONE));
		assertNull(table.value());
		var first = Vectors.of(1, "Red", 4);
		var second = Vectors.of(2, "RED", 7);
		table.insert(second);
		assertNull(table.put(first));
		var before = table.view();
		assertEquals(List.of(first, second), matches(before, "red"));
		assertEquals(first, before.selectByKey(CVMLong.ONE));
		assertEquals(first, table.put(Vectors.of(1, "Red", 5)));
		assertSame(before.secondary("label").getData(), table.view().secondary("label").getData());
		assertNotSame(before.secondary("price").getData(), table.view().secondary("price").getData());
		assertNotSame(before.secondary("both").getData(), table.view().secondary("both").getData());
		var changed = Vectors.of(1, "blue", 6);
		table.put(changed);
		assertEquals(List.of(second), matches(table.view(), "red"));
		assertEquals(List.of(changed), matches(table.view(), "BLUE"));
		assertTrue(table.deleteByKey(CVMLong.TWO));
		assertFalse(table.deleteByKey(CVMLong.TWO));
		assertTrue(matches(table.view(), "red").isEmpty());
		assertEquals(List.of(first, second), matches(before, "red"));
		assertEquals(1, table.view().getRowCount());
		assertEquals(changed, table.view().primary().listIterator(1).previous().getValue());
	}

	@Test void rejectedEditsPublishNeitherRoot() {
		Comparator<ACell> rejecting = (a, b) -> {
			if (Strings.create("bad").equals(a) || Strings.create("bad").equals(b)) {
				throw new IllegalArgumentException("Unsupported label");
			}
			return a.toString().compareTo(b.toString());
		};
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, IDS, BY_PRICE, new Index("label", new Column(1, rejecting)));
		var row = Vectors.of(1, "old", 4);
		table.insert(row);
		var original = table.value();
		assertThrows(DuplicateKeyException.class, () -> table.insert(Vectors.of(1, "other", 5)));
		assertThrows(InvalidRowException.class, () -> table.put(Vectors.of(1, "short")));
		assertThrows(InvalidRowException.class, () -> table.put(Vectors.of(null, "nil", 0)));
		assertThrows(IllegalArgumentException.class, () -> table.put(Vectors.of(1, "bad", 0)));
		assertThrows(DuplicateKeyException.class, () -> table.execute(draft -> {
			draft.insert(Vectors.of(2, "ok", 5));
			draft.insert(row);
		}));
		assertSame(original, table.value());
		assertEquals(List.of(row), matches(table.view(), "old"));
		assertThrows(ReadOnlyCursorException.class, () -> table.snapshot().deleteByKey(CVMLong.ONE));
	}

	@Test void comparatorAliasesCannotReplaceADifferentPrimaryKey() {
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, (a, b) -> 0, LABEL);
		table.insert(Vectors.of(1, "one", 0));
		assertNull(table.view().selectByKey(CVMLong.TWO));
		assertFalse(table.deleteByKey(CVMLong.TWO));
		assertThrows(DuplicateKeyException.class, () -> table.put(Vectors.of(2, "two", 0)));
		assertEquals(1, table.view().getRowCount());
	}

	@Test void tableIsTheCommitBoundary() {
		var table = table();
		table.insert(Vectors.of(1, "one", 0));
		var fork = table.fork();
		fork.put(Vectors.of(1, "two", 0));
		assertTrue(matches(table.view(), "two").isEmpty());
		fork.sync();
		assertEquals(1, matches(table.view(), "two").size());
		fork.insert(Vectors.of(2, "three", 0));
		table.deleteByKey(CVMLong.ONE);
		assertThrows(MergeConflictException.class, fork::sync);
		assertEquals(0, table.view().getRowCount());
		assertEquals(0, table.view().secondary("label").count());
	}

	@Test void missingChildIsCreatedOnlyOnAChangedCommit() {
		var parent = new MapComponent<AString, ACell>(Cursors.root(Maps.of("sibling", 42))) {
			BTreeTable items() { return table().rebind(entry(Strings.create("items"))); }
		};
		var original = parent.get();
		var table = parent.items();
		assertEquals(0, table.view().getRowCount());
		assertFalse(table.deleteByKey(CVMLong.ONE));
		assertSame(original, parent.get());
		var first = Vectors.of(1, "a", 7);
		var second = Vectors.of(2, "A", 8);
		table.exclusive().execute(draft -> {
			draft.insert(first);
			draft.insert(second);
			assertEquals(List.of(first, second), matches(draft.view(), "a"));
			assertSame(original, parent.get());
		});
		assertEquals(CVMLong.create(42), parent.get(Strings.create("sibling")));
		assertEquals(List.of(first, second), matches(table.view(), "a"));
	}

	@Test void mixedEditsAgreeWithScanAfterReopening() throws Exception {
		var table = table();
		var expected = new TreeMap<Integer, AVector<ACell>>();
		var random = new Random(74);
		String[] labels = {"one", "two", "three", null};
		for (int i = 0; i < 1800; i++) {
			int id = random.nextInt(650);
			if (random.nextInt(4) == 0) {
				assertEquals(expected.remove(id) != null, table.deleteByKey(CVMLong.create(id)));
			} else {
				var row = Vectors.of(id, labels[random.nextInt(labels.length)], i);
				assertEquals(expected.put(id, row), table.put(row));
			}
		}
		var encoded = Format.encodeMultiCell(table.value(), true);
		AVector<ACell> decoded = RT.ensureVector(CVMEncoder.INSTANCE.decodeMultiCell(encoded));
		var view = table.rebind(Cursors.root(decoded)).view();
		view.primary().validate();
		assertEquals(expected.size(), view.getRowCount());
		for (var name : List.of("label", "price", "both")) {
			view.secondary(name).validate();
			assertEquals(expected.size(), view.secondary(name).count());
		}
		for (var row : expected.values()) {
			assertNotNull(view.secondary("price").getEntry(Vectors.create(row.get(2), row.get(0))));
			assertNotNull(view.secondary("both").getEntry(Vectors.create(row.get(1), row.get(2), row.get(0))));
		}
		var scanned = new ArrayList<AVector<ACell>>();
		view.forEachRow(scanned::add);
		assertIterableEquals(expected.values(), scanned);
		for (String label : labels) {
			var rows = expected.values().stream()
					.filter(row -> label == null ? row.get(1) == null : Strings.create(label).equals(row.get(1)))
					.toList();
			assertEquals(rows, matches(view, label));
		}
	}

	@Test void jdbcReadsNewSnapshotsOfTheSameTable() throws Exception {
		var table = table();
		table.insert(Vectors.of(1, "one", 20));
		var database = new DatabaseView() {
			@Override public String[] getTableNames() { return new String[] {"ITEMS"}; }
			@Override public TableView getTableView(String name) {
				return "ITEMS".equals(name) ? table.view() : null;
			}
		};
		try (var connection = ConvexDriver.connectView("CUSTOM", database);
				var byId = connection.prepareStatement("SELECT label FROM items WHERE id = ?");
				var scan = connection.createStatement()) {
			byId.setLong(1, 1);
			try (var result = byId.executeQuery()) {
				assertTrue(result.next());
				assertEquals("one", result.getString(1));
				assertFalse(result.next());
			}
			table.put(Vectors.of(1, "two", 30));
			table.insert(Vectors.of(2, "two", 40));
			try (var result = byId.executeQuery()) {
				assertTrue(result.next());
				assertEquals("two", result.getString(1));
			}
			try (var result = scan.executeQuery("SELECT id FROM items WHERE label = 'two' ORDER BY id")) {
				assertTrue(result.next());
				assertEquals(1, result.getLong(1));
				assertTrue(result.next());
				assertEquals(2, result.getLong(1));
				assertFalse(result.next());
			}
		}
	}

	@Test void optionalIndexesAndInvalidDefinitions() {
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, IDS);
		table.insert(Vectors.of(1, "a", 7));
		assertFalse(table.view().tryCandidates(Map.of(1, Strings.create("a")), row -> fail()));
		assertThrows(IllegalArgumentException.class, () -> table.view().secondary("unknown"));
		assertThrows(IllegalArgumentException.class, () -> new BTreeTable(new Root<>(), Items.INSTANCE, IDS, LABEL, LABEL));
		assertThrows(IllegalArgumentException.class, () -> new Index("repeat", PRICE, PRICE));
		assertThrows(IllegalArgumentException.class, () -> new Index("empty"));
		assertThrows(IllegalArgumentException.class, () ->
				new BTreeTable(new Root<>(), Items.INSTANCE, IDS, new Index("missing", new Column(3, IDS))));
	}

	@Test void reopenByNameAndRefuseIncompleteIndexSets() {
		var table = table();
		var row = Vectors.of(1, "a", 7);
		table.insert(row);
		var root = Cursors.root(table.value());
		var reordered = new BTreeTable(root, Items.INSTANCE, IDS, BOTH, LABEL, BY_PRICE);
		assertEquals(List.of(row), matches(reordered.view(), "a"));
		var missing = new BTreeTable(root, Items.INSTANCE, IDS, LABEL);
		assertThrows(IllegalStateException.class, () -> missing.deleteByKey(CVMLong.ONE));
		assertSame(table.value(), root.get());
		// The single-index prototype stored an unnamed vector in the second slot.
		var old = table.rebind(Cursors.root(Vectors.create(table.value().get(0), Vectors.empty())));
		assertEquals(row, old.view().primary().get(CVMLong.ONE));
		assertThrows(IllegalStateException.class, () -> matches(old.view(), "a"));
		assertThrows(IllegalStateException.class, () -> old.put(row));
	}

	@Test void sqlUsesLongestPrefixAndRechecksComparatorMatches() throws Exception {
		var probes = new AtomicInteger();
		Comparator<ACell> counted = (a, b) -> {
			probes.incrementAndGet();
			return IDS.compare(a, b);
		};
		var both = new Index("both", new Column(1, LABELS), new Column(2, counted));
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, IDS, LABEL, BY_PRICE, both);
		table.insert(Vectors.of(1, "Red", 7));
		table.insert(Vectors.of(2, "RED", 7));
		table.insert(Vectors.of(3, "Red", 8));
		table.insert(Vectors.of(4, null, 7));
		var database = new BTreeDatabaseView(Map.of("ITEMS", table));
		try (var connection = ConvexDriver.connectView("APP", database);
				var query = connection.prepareStatement("SELECT id FROM items WHERE price = ? AND label = ?");
				var statement = connection.createStatement()) {
			for (int price : List.of(7, 8)) {
				probes.set(0);
				query.setLong(1, price);
				query.setString(2, "Red");
				try (var rows = query.executeQuery()) {
					assertTrue(rows.next());
					assertEquals(price == 7 ? 1 : 3, rows.getLong(1));
					assertFalse(rows.next());
				}
				assertTrue(probes.get() > 0, "Expected a probe on the second component");
			}
			for (var predicate : List.of("label IS NULL", "7 = price AND id > 2", "id = 4 OR price > 9")) {
				try (var rows = statement.executeQuery("SELECT id FROM items WHERE " + predicate)) {
					assertTrue(rows.next());
					assertEquals(4, rows.getLong(1));
					assertFalse(rows.next());
				}
			}
		}
	}

	@Test void jdbcStatementsMaintainEveryRootAndEnforceUniqueKeysAtomically() throws Exception {
		var unique = new Index("unique_pair", true, BOTH.columns());
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, IDS, LABEL, BY_PRICE, unique);
		var database = new BTreeDatabaseView(Map.of("ITEMS", table));
		try (var connection = ConvexDriver.connectView("APP", database, database);
				var statement = connection.createStatement()) {
			assertEquals(4, statement.executeUpdate("INSERT INTO items VALUES "
					+ "(1,'red',7), (2,'red',8), (3,NULL,8), (4,NULL,8)"));
			var saved = table.value();
			for (String sql : List.of("INSERT INTO items VALUES (5,'new',0), (6,'RED',8)",
					"UPDATE items SET price = 9 WHERE label = 'red'",
					"UPDATE items SET id = 1 WHERE id = 2",
					"INSERT INTO items VALUES (NULL,'bad',42)")) {
				assertEquals("23000", assertThrows(SQLException.class, () -> statement.executeUpdate(sql)).getSQLState(), sql);
				assertSame(saved, table.value());
			}
			assertEquals(1, statement.executeUpdate("UPDATE items SET id = 10, label = 'green' WHERE price = 7"));
			assertEquals(List.of(Vectors.of(10, "green", 7)), matches(table.view(), "green"));
			assertNull(table.view().selectByKey(CVMLong.ONE));
			assertEquals(2, statement.executeUpdate("DELETE FROM items WHERE label IS NULL"));
			assertEquals(1, statement.executeUpdate("DELETE FROM items WHERE label = 'red' AND price = 8"));
			assertEquals(1, table.view().getRowCount());
			for (String name : List.of("label", "price", "unique_pair")) {
				var index = table.view().secondary(name);
				assertEquals(1, index.count());
				var key = index.entryAt(0).getKey();
				assertEquals(CVMLong.create(10), key.get(key.count() - 1));
			}
		}
	}

	@Test void indexDdlBackfillsAndReopensWithoutChangingTheBinding() throws Exception {
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, IDS);
		var database = new BTreeDatabaseView(Map.of("ITEMS", table));
		for (int i = 0; i < 100; i++) table.insert(Vectors.of(i, "red", i));
		var before = table.view();
		try (var c = ConvexDriver.connectView("SHOP", database, database, database);
				var s = c.createStatement();
				var query = c.prepareStatement("SELECT id FROM items WHERE label = 'red' AND price = 42")) {
			var saved = table.value();
			assertEquals("23000", assertThrows(SQLException.class, () ->
					s.execute("CREATE UNIQUE INDEX bad ON items (label)")).getSQLState());
			assertSame(saved, table.value());
			for (String sql : List.of("CREATE UNIQUE INDEX \"by Pair\" ON shop.items (label, price DESC)",
					"DROP INDEX shop.\"by Pair\"", "CREATE UNIQUE INDEX \"by Pair\" ON items (label, price DESC)")) {
				s.execute(sql);
				try (var r = query.executeQuery()) {
					assertTrue(r.next());
					assertEquals(42, r.getLong(1));
					assertFalse(r.next());
				}
			}
			assertTrue(before.indexNames().isEmpty());
			var index = table.view().secondary("by Pair");
			assertEquals(100, index.count());
			assertEquals(Vectors.of("red", 99, 99), index.entryAt(0).getKey());
			assertSame(before.primary().getData(), table.view().primary().getData());
			saved = table.value();
			s.execute("CREATE INDEX IF NOT EXISTS \"by Pair\" ON items (id)");
			assertSame(saved, table.value());
			assertEquals("42P07", assertThrows(SQLException.class, () ->
					s.execute("CREATE INDEX \"by Pair\" ON items (price)")).getSQLState());
			assertEquals(1, s.executeUpdate("UPDATE items SET label = 'blue' WHERE price = 42"));
			assertNotNull(table.view().secondary("by Pair").getEntry(Vectors.of("blue", 42, 42)));
		}
		var bytes = Format.encodeMultiCell(table.value(), true);
		AVector<ACell> decoded = RT.ensureVector(CVMEncoder.INSTANCE.decodeMultiCell(bytes));
		var reopened = new BTreeTable(Cursors.root(decoded), Items.INSTANCE, IDS);
		var second = new BTreeDatabaseView(Map.of("ITEMS", reopened));
		var snapshot = reopened.view();
		snapshot.secondary("by Pair").validate();
		try (var c = ConvexDriver.connectView("SHOP", second, second, second); var s = c.createStatement()) {
			assertEquals("23000", assertThrows(SQLException.class, () ->
					s.executeUpdate("INSERT INTO items VALUES (200, 'blue', 42)")).getSQLState());
			s.execute("DROP INDEX \"by Pair\"");
			assertTrue(reopened.view().indexNames().isEmpty());
			assertEquals(100, snapshot.secondary("by Pair").count());
			s.execute("DROP INDEX IF EXISTS \"by Pair\"");
			assertEquals("42704", assertThrows(SQLException.class, () -> s.execute("DROP INDEX \"by Pair\"")).getSQLState());
			assertEquals(1, s.executeUpdate("INSERT INTO items VALUES (200, 'blue', 42)"));
		}
	}

	@Test void indexDdlStaysInTheDraftAndChecksSchemaNames() throws Exception {
		var live = new BTreeTable(new Root<>(), Items.INSTANCE, IDS, LABEL);
		var draft = live.fork();
		var other = new BTreeTable(new Root<>(), Items.INSTANCE, IDS);
		var database = new BTreeDatabaseView(Map.of("ITEMS", draft, "EXTRAS", other));
		try (var c = ConvexDriver.connectView("SHOP", database, null, database); var s = c.createStatement()) {
			s.execute("CREATE INDEX price_idx ON items (price)");
			assertFalse(live.view().indexNames().contains("PRICE_IDX"));
			assertTrue(draft.view().indexNames().contains("PRICE_IDX"));
			assertEquals("42P07", assertThrows(SQLException.class, () ->
					s.execute("CREATE INDEX price_idx ON extras (price)")).getSQLState());
			assertEquals("0A000", assertThrows(SQLException.class, () -> s.execute("DROP INDEX \"label\"")).getSQLState());
		}
		draft.sync();
		assertTrue(live.view().indexNames().contains("PRICE_IDX"));
	}
}
