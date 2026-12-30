package convex.db.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.calcite.jdbc.CalciteConnection;
import org.junit.jupiter.api.Test;

import convex.core.cvm.CVMEncoder;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Format;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.db.ConvexDB;
import convex.db.calcite.ConvexColumnType;
import convex.db.calcite.ConvexSchema;
import convex.db.calcite.ConvexType;
import convex.db.calcite.TableDdl;
import convex.db.lattice.BTreeTable;
import convex.db.lattice.BTreeTableProvider;
import convex.db.calcite.SqlDatabaseAdapter;
import convex.db.lattice.DatabaseComponent;
import convex.db.lattice.RowLWW;
import convex.db.lattice.TableView;
import convex.lattice.cursor.Cursors;

class CatalogueJdbcTest {
	private static final String CREATE = "CREATE TABLE items (label VARCHAR(32), itemid INTEGER, nodeid INTEGER, PRIMARY KEY (nodeid, itemid))";

	private static long count(Statement s) throws SQLException {
		try (var r = s.executeQuery("SELECT count(*) FROM items")) {
			assertTrue(r.next());
			return r.getLong(1);
		}
	}

	private static void error(Statement s, String state, String sql) {
		var failure = assertThrows(SQLException.class, () -> s.execute(sql), sql);
		assertEquals(state, failure.getSQLState(), failure.toString());
	}

	@Test void pinnedConnectionRetainsRowsIndexesAndSchemaAcrossCommits() throws Exception {
		var db = DatabaseComponent.create();
		try (var live = ConvexDriver.connect("SHOP", db); var s = live.createStatement()) {
			s.execute(CREATE);
			s.execute("CREATE INDEX by_label ON items (label)");
			s.execute("INSERT INTO items VALUES ('a', 11, 1), ('b', 22, 2), ('c', 33, 3)");
			var saved = db.snapshot();
			try (var pinned = ConvexDriver.connectSnapshot("SHOP", db); var read = pinned.createStatement();
					var page = pinned.prepareStatement("SELECT itemid,nodeid,label FROM items ORDER BY label LIMIT 1 OFFSET ?")) {
				assertTrue(pinned.isReadOnly());
				assertEquals(3, count(read));
				s.execute("DROP INDEX by_label");
				s.execute("DELETE FROM items WHERE nodeid = 2");
				assertEquals(2, count(s));
				assertEquals(3, count(read));
				page.setInt(1, 1);
				try (var r = page.executeQuery()) {
					assertTrue(r.next());
					assertEquals(22, r.getInt(1));
					assertEquals(2, r.getInt(2));
					assertEquals("b", r.getString(3));
					assertFalse(r.next());
				}
				assertThrows(SQLException.class, () -> read.executeUpdate("DELETE FROM items"));
				s.execute("DROP TABLE items");
				assertEquals(3, count(read));
			}
			try (var historical = ConvexDriver.connectSnapshot("SHOP", saved); var read = historical.createStatement()) {
				assertEquals(3, count(read));
			}
		}
	}

	@Test void compositeKeysMoveAndReopenWithSecondaryEntries() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			s.execute(CREATE);
			s.execute("CREATE TABLE IF NOT EXISTS items (othercol INTEGER)");
			assertEquals(List.of(2, 1), db.getTableView("ITEMS").getBinding().primaryKey());
			s.executeUpdate("INSERT INTO items VALUES ('same', 1, 10), ('same', 1, 20), ('third', 2, 10)");
			s.execute("CREATE INDEX by_label ON items (label)");
			error(s, "23000", "INSERT INTO items VALUES ('duplicate', 1, 10)");
			error(s, "23000", "INSERT INTO items VALUES ('incomplete', NULL, 10)");
			error(s, "23000", "UPDATE items SET nodeid = 10 WHERE nodeid = 20");
			error(s, "23000", "UPDATE items SET itemid = itemid - 1 WHERE nodeid = 10");
			assertEquals(3, count(s));
			assertEquals(1, s.executeUpdate("UPDATE items SET nodeid = 30 WHERE nodeid = 20"));
			assertEquals(1, s.executeUpdate("DELETE FROM items WHERE nodeid = 10 AND itemid = 1"));
			assertEquals(2, count(s));
		}
		AHashMap<AString, AVector<ACell>> state = RT.ensureHashMap(CVMEncoder.INSTANCE.decodeMultiCell(
				Format.encodeMultiCell(db.value(), true)));
		var reopened = new DatabaseComponent(Cursors.root(state));
		var view = (BTreeTable.View) reopened.getTableView("ITEMS");
		assertEquals(List.of(2, 1), view.getBinding().primaryKey());
		assertEquals(Vectors.of("same", 1, 30), view.selectByKey(Vectors.of(30, 1)));
		assertNull(view.selectByKey(Vectors.of(20, 1)));
		assertEquals(2, view.secondary("BY_LABEL").count());
		assertNotNull(view.secondary("BY_LABEL").getEntry(Vectors.of("same", Vectors.of(30, 1))));
		try (var c = ConvexDriver.connect("SHOP", reopened); var s = c.createStatement()) {
			s.execute("DROP TABLE items");
			s.execute("DROP TABLE IF EXISTS items");
			assertNull(reopened.getTableView("ITEMS"));
			s.execute(CREATE);
			s.execute("CREATE INDEX by_label ON items (itemid)");
			assertEquals(0, count(s));
		}
	}

	@Test void primaryPrefixAndRangeFeedCalcite() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			s.execute(CREATE);
			db.edit("ITEMS", BTreeTableProvider.INSTANCE, t -> {
				for (int i = 0; i < 512; i++) t.insert(Vectors.of("a", i % 32, i / 32));
			});
			var view = (BTreeTable.View) db.getTableView("ITEMS");
			var prefix = view.accessPaths(Map.of(2, CVMLong.ONE), Set.of()).getFirst();
			assertEquals("PRIMARY", prefix.name());
			assertEquals(32, prefix.rows());
			var visited = new java.util.ArrayList<AVector<ACell>>();
			assertTrue(view.tryCandidates(Map.of(2, CVMLong.ONE), visited::add));
			assertEquals(32, visited.size());
			assertEquals(Vectors.of("a", 0, 1), visited.getFirst());
			String sql = "SELECT itemid FROM items WHERE nodeid = 1 AND itemid >= 10 AND itemid < 20 ORDER BY itemid DESC LIMIT 3";
			try (var r = s.executeQuery("EXPLAIN PLAN FOR " + sql)) {
				assertTrue(r.next());
				var plan = r.getString(1);
				assertTrue(plan.contains("ConvexRangeScan") && plan.contains("PRIMARY") && !plan.contains("Sort"), plan);
			}
			try (var r = s.executeQuery(sql)) {
				for (int i = 19; i >= 17; i--) { assertTrue(r.next()); assertEquals(i, r.getInt(1)); }
				assertFalse(r.next());
			}
			try (var p = c.prepareStatement("SELECT label FROM items WHERE itemid = ? AND nodeid = ?")) {
				p.setInt(1, 11);
				p.setInt(2, 2);
				try (var r = p.executeQuery()) {
					assertTrue(r.next());
					assertEquals("a", r.getString(1));
					assertFalse(r.next());
				}
			}
		}
	}

	@Test void pageCostsCountKeysRejectedByResidualPredicates() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			s.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, bucket INTEGER)");
			db.edit("ITEMS", BTreeTableProvider.INSTANCE, table -> {
				for (int i = 0; i < 2048; i++) table.insert(Vectors.of(i, i % 100));
			});
			s.execute("CREATE INDEX by_bucket ON items (bucket, id)");
			String query = "SELECT id FROM items WHERE bucket = 42 AND id >= 330 ORDER BY id LIMIT 10 OFFSET 2";
			try (var r = s.executeQuery("EXPLAIN PLAN FOR " + query)) {
				assertTrue(r.next());
				var plan = r.getString(1);
				assertTrue(plan.contains("access=[BY_BUCKET]") && !plan.contains("Sort"), plan);
			}
			var view = (TableView.Scannable) db.getTableView("ITEMS");
			var order = List.of(new TableView.Ordering(0, false, false));
			var bounds = List.of(new TableView.Bound(0, true, true, null));
			var paths = view.accessPaths(new TableView.Scan(Map.of(), Set.of(1), bounds, order, 12));
			var primary = paths.stream().filter(p -> p.name().equals("PRIMARY")).findFirst().orElseThrow();
			var secondary = paths.stream().filter(p -> p.name().equals("BY_BUCKET")).findFirst().orElseThrow();
			assertEquals(12, secondary.rows());
			assertTrue(primary.rows() > secondary.rows() && primary.cost() > secondary.cost(), paths.toString());
			try (var p = c.prepareStatement(query.replace("42", "?").replace("330", "?"))) {
				p.setInt(1, 42);
				p.setInt(2, 330);
				try (var r = p.executeQuery()) {
					for (int i = 0; i < 10; i++) {
						assertTrue(r.next());
						assertEquals(542 + 100 * i, r.getInt(1));
					}
					assertFalse(r.next());
				}
			}
		}
	}

	@Test void inlineKeyQuotedIdentifiersAndInvalidDeclarations() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			s.execute("CREATE TABLE IF NOT EXISTS shop.items (label VARCHAR, \"MyId\" INTEGER PRIMARY KEY)");
			assertEquals(List.of(1), db.getTableView("ITEMS").getBinding().primaryKey());
			s.executeUpdate("INSERT INTO items VALUES (NULL, 2), ('a', 3), ('a', 4)");
			error(s, "23000", "INSERT INTO items VALUES ('other', 2)");
			error(s, "42P07", CREATE);
			error(s, "42701", "CREATE TABLE t (a INTEGER, a INTEGER)");
			error(s, "42701", "CREATE TABLE t (a INTEGER, PRIMARY KEY(a,a))");
			error(s, "42703", "CREATE TABLE t (a INTEGER, PRIMARY KEY(b))");
			error(s, "42P16", "CREATE TABLE t (a INTEGER PRIMARY KEY, b INTEGER PRIMARY KEY)");
			error(s, "0A000", "CREATE TABLE t (a INTEGER, UNIQUE(a))");
			error(s, "0A000", "CREATE TABLE t (a DOUBLE PRIMARY KEY)");
			error(s, "0A000", "CREATE TABLE t (a INTEGER, b INTEGER NOT NULL)");
			error(s, "3F000", "CREATE TABLE missing.t (id INTEGER)");
			assertNull(db.getTableView("T"));
			try (var r = s.executeQuery("SELECT \"MyId\" FROM items WHERE \"MyId\" > 2 AND \"MyId\" <= 4 ORDER BY \"MyId\"")) {
				assertTrue(r.next()); assertEquals(3, r.getLong(1));
				assertTrue(r.next()); assertEquals(4, r.getLong(1));
				assertFalse(r.next());
			}
			assertEquals(1, s.executeUpdate("UPDATE items SET \"MyId\" = 5 WHERE \"MyId\" = 2"));
			assertEquals(1, s.executeUpdate("DELETE FROM items WHERE \"MyId\" = 5"));
			assertEquals(2, count(s));
		}
	}

	@Test void standardTablesKeepTheirFirstColumnKey() throws Exception {
		var db = ConvexDB.create(RowLWW::merge).database("SHOP");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			error(s, "0A000", CREATE);
			error(s, "0A000", "CREATE TABLE items (label VARCHAR, id INTEGER PRIMARY KEY)");
			s.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, label VARCHAR)");
			s.executeUpdate("INSERT INTO items VALUES (1, 'red')");
			assertEquals(1, count(s));
		}
	}

	@Test void firstVersionCatalogueRemainsReadableAndEditable() {
		var old = BTreeTableProvider.definition(new String[]{"ID"}, new ConvexColumnType[]{ConvexColumnType.of(ConvexType.INTEGER)});
		AHashMap<AString, AVector<ACell>> catalogue = Maps.of("ITEMS", Vectors.of("btree-v1", old, null));
		var db = new DatabaseComponent(Cursors.root(catalogue));
		db.edit("ITEMS", BTreeTableProvider.INSTANCE, table -> table.insert(Vectors.of(42)));
		var view = (TableView.Keyed) db.getTableView("ITEMS");
		assertEquals(Vectors.of(42), view.selectByKey(CVMLong.create(42)));
		assertEquals(Strings.create("btree-v1"), db.value().get(Strings.create("ITEMS")).get(0));
	}

	@Test void independentTableGrantSeesLogicalDefinitions() throws Exception {
		var db = DatabaseComponent.create();
		TableDdl grant = new TableDdl() {
			@Override public void createTable(String name, List<Column> columns, List<Integer> keys, boolean conditional) throws SQLException {
				assertEquals("Mixed", name);
				assertEquals(List.of("A", "b"), columns.stream().map(Column::name).toList());
				assertEquals(9, columns.getFirst().type().precision());
				assertEquals(List.of(1, 0), keys);
				assertTrue(conditional);
				throw new SQLException("Denied", "42501");
			}
			@Override public void dropTable(String name, TableView.Binding binding, boolean conditional) { fail(); }
		};
		try (var c = ConvexDriver.connectView("SHOP", db, null, null, grant); var s = c.createStatement()) {
			error(s, "42501", "CREATE TABLE IF NOT EXISTS \"Mixed\" (a VARCHAR(9), \"b\" INTEGER, PRIMARY KEY(\"b\",a))");
			assertFalse(c.getMetaData().supportsTransactions());
		}
	}

	@Test void transactionsRespectGrantsAndEnclosingForks() throws Exception {
		var db = DatabaseComponent.create();
		var outer = new SqlDatabaseAdapter(db.fork());
		try (var c = ConvexDriver.connectView("SHOP", outer, null, null, outer); var s = c.createStatement()) {
			c.setAutoCommit(false);
			s.execute(CREATE);
			error(s, "25006", "INSERT INTO items VALUES ('no grant', 1, 2)");
			error(s, "25006", "CREATE INDEX idx ON items (label)");
			c.commit();
			assertNotNull(outer.getTableView("ITEMS"));
			assertNull(db.getTableView("ITEMS"));
		}
		outer.sync();
		var sql = new SqlDatabaseAdapter(db);
		try (var c = ConvexDriver.connectView("SHOP", sql, sql, sql); var s = c.createStatement()) {
			var other = new SqlDatabaseAdapter(DatabaseComponent.create());
			c.unwrap(CalciteConnection.class).getRootSchema().add("ALT", new ConvexSchema(other, other, other, other, "ALT"));
			c.setAutoCommit(false);
			error(s, "25006", "DROP TABLE items");
			error(s, "25000", "CREATE TABLE alt.t (id INTEGER)");
			assertNull(other.getTableView("T"));
			c.rollback();
			c.setAutoCommit(true);
			c.setReadOnly(true);
			c.setAutoCommit(false);
			error(s, "25006", "DELETE FROM items");
			c.commit();
			c.setAutoCommit(true);
			c.setReadOnly(false);
			s.executeUpdate("INSERT INTO items VALUES ('ok', 1, 1)");
		}
		try (var c = ConvexDriver.connectView("SHOP", db); var s = c.createStatement()) {
			assertThrows(SQLException.class, () -> c.setReadOnly(false));
			c.setAutoCommit(false);
			assertEquals(1, count(s));
			db.edit("ITEMS", BTreeTableProvider.INSTANCE, t -> t.insert(Vectors.of("other", 2, 1)));
			assertEquals(1, count(s));
			c.rollback();
			assertEquals(2, count(s));
		}
	}

	@Test void readOnlySiblingCannotAcquireWriteGrantsOnFork() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			s.execute(CREATE);
			var fixed = new SqlDatabaseAdapter(db.snapshot());
			c.unwrap(CalciteConnection.class).getRootSchema().add("ARCHIVE",
					new ConvexSchema(fixed, fixed, fixed, fixed, "ARCHIVE"));
			c.setSchema("ARCHIVE");
			c.setAutoCommit(false);
			error(s, "25006", "DROP TABLE items");
			error(s, "25006", "INSERT INTO items VALUES ('denied', 1, 1)");
			c.commit();
			assertEquals(0, count(s));
		}
	}

	@Test void preparedReadFollowsTheCurrentDraft() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			s.execute(CREATE);
			try (var p = c.prepareStatement("SELECT label FROM items WHERE nodeid = ? AND itemid = ?")) {
				p.setInt(1, 2);
				p.setInt(2, 1);
				try (var r = p.executeQuery()) { assertFalse(r.next()); }
				c.setAutoCommit(false);
				s.executeUpdate("INSERT INTO items VALUES ('draft', 1, 2)");
				try (var r = p.executeQuery()) {
					assertTrue(r.next());
					assertEquals("draft", r.getString(1));
				}
				c.rollback();
				try (var r = p.executeQuery()) { assertFalse(r.next()); }
				s.executeUpdate("INSERT INTO items VALUES ('published', 1, 2)");
				c.commit();
				try (var r = p.executeQuery()) {
					assertTrue(r.next());
					assertEquals("published", r.getString(1));
				}
			}
		}
	}

	@Test void manualTransactionsIncludeCatalogueAndPreparedStatements() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement();
				var other = ConvexDriver.connect("SHOP", db); var visible = other.createStatement()) {
			assertTrue(c.getMetaData().supportsTransactions());
			assertEquals(Connection.TRANSACTION_REPEATABLE_READ, c.getTransactionIsolation());
			c.setAutoCommit(false);
			s.execute(CREATE);
			assertNull(db.getTableView("ITEMS"));
			c.rollback();
			s.execute(CREATE);
			s.execute("CREATE INDEX by_label ON items (label)");
			s.executeUpdate("INSERT INTO items VALUES ('first', 1, 2)");
			assertEquals(1, count(s));
			assertNull(db.getTableView("ITEMS"));
			c.commit();
			assertEquals(1, count(visible));
			try (var p = c.prepareStatement("INSERT INTO items VALUES (?, 2, 2)")) {
				p.setString(1, "second");
				p.executeUpdate();
				assertEquals(2, count(s));
				assertEquals(1, count(visible));
				s.execute("DROP INDEX by_label");
				s.execute("DROP TABLE items");
				c.rollback();
				assertEquals(1, count(s));
				assertEquals(Set.of("BY_LABEL"), ((BTreeTable.View) db.getTableView("ITEMS")).indexNames());
				p.executeUpdate();
				c.setAutoCommit(true);
				assertEquals(2, count(visible));
			}
			c.setAutoCommit(false);
			visible.executeUpdate("INSERT INTO items VALUES ('other', 3, 2)");
			assertEquals(2, count(s));
			s.executeUpdate("INSERT INTO items VALUES ('conflicting', 4, 2)");
			assertEquals("40001", assertThrows(SQLException.class, c::commit).getSQLState());
			c.rollback();
			assertEquals(3, count(s));
			assertEquals(3, count(visible));
			s.execute("DROP TABLE items");
		}
		assertNotNull(db.getTableView("ITEMS"));
	}
}
