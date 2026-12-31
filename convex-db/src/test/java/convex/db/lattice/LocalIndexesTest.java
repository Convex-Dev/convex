package convex.db.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.CVMEncoder;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Format;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.db.calcite.ConvexType;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.BTreeTable.Order;
import convex.lattice.cursor.Root;
import convex.test.db.TableViewChecks;

class LocalIndexesTest {
	private final Root<AHashMap<AString, AVector<ACell>>> cache = new Root<>();
	private final LocalIndexes indexes = new LocalIndexes(cache);
	private final SQLDatabase original = SQLDatabase.create("test", AKeyPair.generate(), RowLWW::merge);
	private final SQLDatabase db = original.withLocalIndexes(indexes);
	private final SQLSchema tables = db.tables();
	private static final List<Order> BY_GROUP = List.of(new Order(1, false), new Order(2, true));

	LocalIndexesTest() {
		tables.createTable("ITEMS", new String[] {"ID", "LABEL", "PRICE"},
				new ConvexType[] {ConvexType.INTEGER, ConvexType.VARCHAR, ConvexType.INTEGER});
	}

	private static List<Long> ids(SQLDatabase db, String label) {
		var view = (TableView.Scannable) db.tables().getTableView("ITEMS");
		var range = view.exactRange(new TableView.Scan(Map.of(1, Strings.create(label)), Set.of(), List.of(),
				List.of(new TableView.Ordering(2, true, true)), Long.MAX_VALUE), -1);
		assertNotNull(range);
		var ids = new ArrayList<Long>();
		range.visit(0, List.of(0), row -> ids.add(((CVMLong) row.get(0)).longValue()));
		return ids;
	}

	@Test void repeatedSparseChangesMatchFreshPackedIndexes() {
		var random = new Random(1729);
		var price = List.of(new Order(2, false));
		var order = List.of(new TableView.Ordering(2, false, false));
		for (int i = 0; i < 160; i++) tables.insert("ITEMS", i, "a", i % 13);
		indexes.createIndex(tables, "ITEMS", "BY_GROUP", BY_GROUP);
		indexes.createIndex(tables, "ITEMS", "PRICE", price);
		for (int round = 0; round < 20; round++) {
			for (int i = 0; i < 9; i++) {
				int id = random.nextInt(190);
				if (random.nextInt(4) == 0) tables.deleteByKey("ITEMS", CVMLong.create(id));
				else tables.insert("ITEMS", id, random.nextBoolean() ? "a" : "b",
						random.nextBoolean() ? random.nextInt(13) : null);
			}
			var fresh = new LocalIndexes(new Root<>());
			fresh.createIndex(tables, "ITEMS", "BY_GROUP", BY_GROUP);
			fresh.createIndex(tables, "ITEMS", "PRICE", price);
			var expected = original.withLocalIndexes(fresh);
			assertEquals(ids(expected, "a"), ids(db, "a"));
			assertEquals(ids(expected, "b"), ids(db, "b"));
			var actual = (TableView.Scannable) tables.getTableView("ITEMS");
			var rebuilt = (TableView.Scannable) expected.tables().getTableView("ITEMS");
			assertIterableEquals(rebuilt.orderedRows(order, null).rows(), actual.orderedRows(order, null).rows());
		}
	}

	@Test void snapshotsForksMergesAndReopen() throws Exception {
		tables.insert("ITEMS", -1, "a", 10);
		tables.insert("ITEMS", 2, "a", 10);
		tables.insert("ITEMS", 3, "b", null);
		tables.insert("ITEMS", 4, null, 40);
		var state = db.value();
		assertTrue(indexes.createIndex(tables, "ITEMS", "BY_GROUP", BY_GROUP));
		assertFalse(indexes.createIndex(tables, "ITEMS", "BY_GROUP", BY_GROUP));
		assertTrue(indexes.createIndex(tables, "ITEMS", "BY_ID", List.of(new Order(0, false))));
		assertSame(state, db.value());
		assertFalse(original.tables().getTableView("ITEMS") instanceof TableView.Indexed);
		var past = db.snapshot();
		assertEquals(List.of(-1L, 2L), ids(past, "a"));
		var basis = cache.get();
		var draft = db.fork();
		draft.tables().insert("ITEMS", -1, "b", 123);
		assertEquals(List.of(2L), ids(draft, "a"));
		assertSame(basis, cache.get());
		var peer = original.fork();
		peer.tables().insert("ITEMS", 9, "a", 50);
		tables.deleteByKey("ITEMS", CVMLong.create(2));
		db.merge(peer.value());
		assertEquals(List.of(9L, -1L), ids(db, "a"));
		assertNotSame(basis, cache.get());
		var latest = cache.get();
		assertEquals(List.of(-1L, 2L), ids(past, "a"));
		assertEquals(List.of(2L), ids(draft, "a"));
		assertSame(latest, cache.get());
		assertNull(TableViewChecks.checkDatabase(tables));
		var byId = (TableView.Scannable) tables.getTableView("ITEMS");
		var rows = byId.orderedRows(List.of(new TableView.Ordering(0, false, false)), List.of(0));
		assertEquals(Vectors.of(-1), rows.rows().iterator().next());

		AHashMap<AString, AVector<ACell>> restored = RT.ensureHashMap(
				CVMEncoder.INSTANCE.decodeMultiCell(Format.encodeMultiCell(latest, true)));
		var reopened = original.withLocalIndexes(new LocalIndexes(Root.create(restored)));
		tables.insert("ITEMS", 9, "b", 0);
		assertEquals(List.of(-1L), ids(reopened, "a"));
		assertNull(TableViewChecks.checkDatabase(reopened.tables()));
	}

	@Test void refreshOnlyOnUseAndNeverOverwriteChangedDefinitions() {
		tables.insert("ITEMS", 1, "x", 1);
		indexes.createIndex(tables, "ITEMS", "BY_GROUP", BY_GROUP);
		var previous = cache.get();
		tables.insert("ITEMS", 2, "y", 2);
		var view = (TableView.Indexed) tables.getTableView("ITEMS");
		assertFalse(view.accessPaths(Map.of(1, Strings.create("y")), Set.of()).isEmpty());
		var scan = (TableView.Scannable) view;
		var order = List.of(new TableView.Ordering(1, false, false));
		assertNotNull(scan.orderedRows(order, null));
		assertFalse(scan.accessPaths(new TableView.Scan(Map.of(), Set.of(), List.of(), order, 1)).isEmpty());
		var matches = new ArrayList<AVector<ACell>>();
		assertTrue(view.tryCandidates(Map.of(0, CVMLong.create(2)), matches::add));
		assertEquals(List.of(Vectors.of(2, "y", 2)), matches);
		assertSame(previous, cache.get());
		assertTrue(indexes.dropIndex("ITEMS", "BY_GROUP"));
		assertFalse(indexes.dropIndex("ITEMS", "BY_GROUP"));
		matches.clear();
		assertTrue(view.tryCandidates(Map.of(1, Strings.create("y")), matches::add));
		assertEquals(List.of(Vectors.of(2, "y", 2)), matches);
		assertTrue(cache.get().isEmpty());
		assertFalse(tables.getTableView("ITEMS") instanceof TableView.Indexed);
	}

	@Test void incompatibleBindingIgnoresOldDefinitions() {
		indexes.createIndex(tables, "ITEMS", "BY_GROUP", BY_GROUP);
		tables.dropTable("ITEMS");
		assertNull(tables.getTableView("ITEMS"));
		tables.createTable("ITEMS", new String[] {"ID", "SCORE"},
				new ConvexType[] {ConvexType.INTEGER, ConvexType.INTEGER});
		assertFalse(tables.getTableView("ITEMS") instanceof TableView.Indexed);
		assertTrue(indexes.createIndex(tables, "ITEMS", "BY_GROUP", List.of(new Order(1, true))));
		for (int i = 0; i < 40; i++) tables.insert("ITEMS", i, i % 7);
		assertNull(TableViewChecks.checkDatabase(tables));
	}

	@Test void preparedReadOnlyQueryTracksChangesDropAndRecreate() throws Exception {
		for (int i = 0; i < 256; i++) tables.insert("ITEMS", i, "tag" + (i % 64), i);
		var replica = original.readOnly().withLocalIndexes(indexes);
		assertTrue(indexes.createIndex(replica.tables(), "ITEMS", "BY_GROUP", BY_GROUP));
		String sql = "select id from items where label = ? and price > 65 order by price desc";
		try (var c = ConvexDriver.connect(replica); var s = c.createStatement(); var q = c.prepareStatement(sql)) {
			try (var plan = s.executeQuery("EXPLAIN PLAN FOR " + sql.replace("?", "'tag1'"))) {
				assertTrue(plan.next());
				assertTrue(plan.getString(1).contains("BY_GROUP"), plan.getString(1));
			}
			assertEquals("25006", assertThrows(SQLException.class, () -> s.execute("delete from items")).getSQLState());
			q.setString(1, "tag1");
			for (int i = 0; i < 4; i++) {
				if (i == 1) tables.insert("ITEMS", 193, "other", 193);
				if (i == 2) indexes.dropIndex("ITEMS", "BY_GROUP");
				if (i == 3) indexes.createIndex(tables, "ITEMS", "BY_GROUP", BY_GROUP);
				try (var result = q.executeQuery()) {
					var found = new ArrayList<Long>();
					while (result.next()) found.add(result.getLong(1));
					assertEquals(i == 0 ? List.of(193L, 129L) : List.of(129L), found);
				}
			}
		}
	}
}
