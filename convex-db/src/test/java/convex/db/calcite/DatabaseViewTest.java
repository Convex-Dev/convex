package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.apache.calcite.jdbc.CalciteConnection;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.db.ConvexDB;
import convex.db.calcite.pgcatalog.PgAttributeTable;
import convex.db.calcite.pgcatalog.PgClassTable;
import convex.db.calcite.pgcatalog.PgTablesTable;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.RowLWW;
import convex.db.lattice.TableView;
import convex.lattice.ALatticeComponent;
import convex.lattice.cursor.Cursors;

/** A second lattice component with no SQLDatabase, table entries, row index or global registration. */
class DatabaseViewTest {

	private record Definition(List<Integer> primaryKey, int revision) implements TableView.Binding {
		@Override public String[] columnNames() { return new String[] {"ID", "LABEL"}; }
		@Override public ConvexColumnType[] columnTypes() {
			return new ConvexColumnType[] {ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.of(ConvexType.VARCHAR)};
		}
	}

	private static class Labels extends ALatticeComponent<AVector<AVector<ACell>>> implements DatabaseView {
		Definition definition = new Definition(List.of(0), 1);
		int scans, lookups;
		long estimate = -1;
		boolean fastCount;

		Labels() {
			super(Cursors.root(Vectors.empty()));
			add(1, "one");
			add(2, "two");
		}

		void add(long id, String label) {
			cursor().updateAndGet(rows -> rows.conj(Vectors.of(id, label)));
		}

		@Override public String[] getTableNames() { return new String[] {"LABELS"}; }

		@Override public TableView getTableView(String name) {
			if (!"LABELS".equals(name)) return null;
			var rows = value();
			var binding = definition;
			boolean counted = fastCount;
			return new TableView.Keyed() {
				@Override public Binding getBinding() { return binding; }
				@Override public long getRowCount() { return estimate; }
				@Override public long countRows() { return counted ? rows.count() : TableView.Keyed.super.countRows(); }
				@Override public void forEachRow(Consumer<AVector<ACell>> action) {
					scans++;
					rows.forEach(action);
				}
				@Override public AVector<ACell> selectByKey(ACell key) {
					lookups++;
					for (var row : rows) if (key.equals(row.get(0))) return row;
					return null;
				}
			};
		}
	}

	@Test void countUsesTheExecutingSnapshotAndNeverThePlanEstimate() throws Exception {
		var labels = new Labels();
		labels.estimate = 1000;
		labels.fastCount = true;
		try (var c = ConvexDriver.connectView("CUSTOM", labels);
				var count = c.prepareStatement("SELECT COUNT(*) FROM labels"); var s = c.createStatement()) {
			try (var r = count.executeQuery()) {
				assertTrue(r.next());
				assertEquals(2, r.getLong(1));
				assertFalse(r.next());
			}
			labels.add(3, null);
			try (var r = count.executeQuery()) {
				assertTrue(r.next());
				assertEquals(3, r.getLong(1));
			}
			assertEquals(0, labels.scans);
			for (String sql : List.of("SELECT COUNT(*) FROM labels WHERE id < 3",
					"SELECT COUNT(label) FROM labels", "SELECT COUNT(*) FILTER (WHERE id > 1) FROM labels")) {
				try (var r = s.executeQuery(sql)) {
					assertTrue(r.next());
					assertEquals(2, r.getLong(1), sql);
				}
			}
			int scans = labels.scans;
			labels.fastCount = false;
			try (var r = count.executeQuery()) {
				assertTrue(r.next());
				assertEquals(3, r.getLong(1));
			}
			assertEquals(scans + 1, labels.scans);
			labels.definition = new Definition(List.of(0), 2);
			assertThrows(SQLException.class, count::executeQuery);
		}
	}

	@Test void directAndPreparedReadsUseTheSameComponent() throws Exception {
		var labels = new Labels();
		var snapshot = labels.getTableView("LABELS");
		assertNull(labels.getTableView("MISSING"));
		try (var c = ConvexDriver.connectView("CUSTOM", labels);
				var byKey = c.prepareStatement("SELECT label FROM labels WHERE id = ?");
				var scan = c.prepareStatement("SELECT label FROM labels ORDER BY id")) {
			assertTrue(c.isReadOnly());
			byKey.setLong(1, 2);
			try (var r = byKey.executeQuery()) {
				assertTrue(r.next());
				assertEquals("two", r.getString(1));
				assertFalse(r.next());
			}
			assertEquals(1, labels.lookups);
			assertEquals(0, labels.scans);
			labels.add(3, "three");
			assertNull(((TableView.Keyed) snapshot).selectByKey(CVMLong.create(3)));
			try (var r = scan.executeQuery()) {
				List<String> result = new ArrayList<>();
				while (r.next()) result.add(r.getString(1));
				assertEquals(List.of("one", "two", "three"), result);
			}
			assertEquals(1, labels.scans);
			labels.definition = new Definition(List.of(0), 2);
			assertThrows(SQLException.class, scan::executeQuery);
			assertThrows(SQLException.class, byKey::executeQuery);
			assertEquals(1, labels.scans);
			assertEquals(2, labels.lookups);
		}
	}

	@Test void aKeyPrefixDoesNotIdentifyOneRow() throws Exception {
		var labels = new Labels();
		labels.definition = new Definition(List.of(0, 1), 1);
		labels.add(1, "uno");
		try (var c = ConvexDriver.connectView("CUSTOM", labels); var s = c.createStatement();
				var r = s.executeQuery("SELECT label FROM labels WHERE id = 1 ORDER BY label")) {
			assertTrue(r.next());
			assertEquals("one", r.getString(1));
			assertTrue(r.next());
			assertEquals("uno", r.getString(1));
			assertFalse(r.next());
			assertEquals(0, labels.lookups);
		}
	}

	@Test void joinWithStandardTablesAndRejectWritesToCustomSchema() throws Exception {
		var db = ConvexDB.create(RowLWW::merge).database("MAIN");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE orders (id INTEGER, amount INTEGER)");
			s.execute("INSERT INTO orders VALUES (2, 42)");
			var root = c.unwrap(CalciteConnection.class).getRootSchema();
			root.add("CUSTOM", new ConvexSchema(new Labels(), "CUSTOM"));
			try (var r = s.executeQuery("SELECT l.label, o.amount FROM orders o JOIN custom.labels l ON o.id = l.id")) {
				assertTrue(r.next());
				assertEquals("two", r.getString(1));
				assertEquals(42, r.getInt(2));
				assertFalse(r.next());
			}
			for (String sql : List.of("DELETE FROM custom.labels", "INSERT INTO custom.labels VALUES (3, 'three')",
					"CREATE TABLE custom.x (id INTEGER)", "DROP TABLE custom.labels")) {
				assertEquals("25006", assertThrows(SQLException.class, () -> s.execute(sql)).getSQLState(), sql);
			}
		}
	}

	@Test void restoringTheMainSchemaLeavesOtherMountsAlone() throws Exception {
		var db = ConvexDB.create(RowLWW::merge).database("MAIN");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			var root = c.unwrap(CalciteConnection.class).getRootSchema();
			root.add("CUSTOM", new ConvexSchema(new Labels(), "CUSTOM"));
			c.setReadOnly(true);
			c.setSchema("CUSTOM");
			c.setReadOnly(false);
			c.setSchema("MAIN");
			s.execute("CREATE TABLE orders (id INTEGER)");
			c.setAutoCommit(false);
			s.execute("INSERT INTO orders VALUES (1)");
			c.setSchema("CUSTOM");
			c.setAutoCommit(true);
			assertEquals(1, db.tables().getRowCount("ORDERS"));
			try (var r = s.executeQuery("SELECT COUNT(*) FROM custom.labels")) {
				assertTrue(r.next());
				assertEquals(2, r.getInt(1));
			}
		}
	}

	@Test void commitAndRollbackKeepTheOriginalDatabaseAfterSchemaSwitches() throws Exception {
		var databases = ConvexDB.create(RowLWW::merge);
		var db = databases.database("MAIN");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			var root = c.unwrap(CalciteConnection.class).getRootSchema();
			root.add("CUSTOM", new ConvexSchema(new Labels(), "CUSTOM"));
			var second = databases.database("DB2");
			second.tables().createTable("EXTRAS", new String[] {"ID"});
			root.add("DB2", new ConvexSchema(second, "DB2"));
			s.execute("CREATE TABLE t (id INTEGER)");
			c.setSchema("MISSING");
			assertEquals("0A000", assertThrows(SQLException.class, () -> c.setAutoCommit(false)).getSQLState());
			assertTrue(c.getAutoCommit());
			assertFalse(c.getMetaData().supportsTransactions());
			c.setSchema("MAIN");
			c.setAutoCommit(false);
			s.executeUpdate("INSERT INTO main.t VALUES (1)");
			c.setSchema("CUSTOM");
			c.commit();
			assertEquals("CUSTOM", c.getSchema());
			assertEquals(1, db.tables().getRowCount("T"));
			assertEquals("25000", assertThrows(SQLException.class, () ->
				s.executeUpdate("INSERT INTO db2.extras VALUES (9)")).getSQLState());
			assertEquals("25000", assertThrows(SQLException.class, () ->
				s.execute("CREATE TABLE db2.outside_tx (id INTEGER)")).getSQLState());
			assertTrue(second.tables().selectAll("EXTRAS").isEmpty());
			assertFalse(second.tables().tableExists("OUTSIDE_TX"));
			for (String name : List.of("CUSTOM", "DB2", "MISSING")) {
				c.setSchema(name);
				assertTrue(c.getMetaData().supportsTransactions());
				s.executeUpdate("INSERT INTO main.t VALUES (2)");
				assertEquals(1, db.tables().getRowCount("T"));
				c.rollback();
				assertEquals(name, c.getSchema());
			}
			c.setAutoCommit(true);
			assertFalse(c.getMetaData().supportsTransactions());
			assertEquals(1, db.tables().getRowCount("T"));
		}
	}

	@Test void optionalLookupCanBeOmittedEvenWithAKey() throws Exception {
		var labels = new Labels() {
			@Override public TableView getTableView(String name) {
				TableView keyed = super.getTableView(name);
				if (keyed == null) return null;
				return new TableView() {
					@Override public Binding getBinding() { return keyed.getBinding(); }
					@Override public void forEachRow(Consumer<AVector<ACell>> action) { keyed.forEachRow(action); }
				};
			}
		};
		try (var c = ConvexDriver.connectView("CUSTOM", labels); var s = c.createStatement();
				var r = s.executeQuery("SELECT label FROM labels WHERE id = 2")) {
			assertTrue(r.next());
			assertEquals("two", r.getString(1));
			assertFalse(r.next());
			assertEquals(1, labels.scans);
			assertEquals(0, labels.lookups);
		}
	}

	@Test void catalogUsesTheLogicalDefinitionWithoutScanning() throws Exception {
		var labels = new Labels();
		var schema = new ConvexSchema(labels, "CUSTOM");
		assertEquals("LABELS", new PgTablesTable(schema).scan(null).single()[1]);
		var relations = new PgClassTable(schema);
		var relation = relations.scan(null).single();
		assertEquals("LABELS", relation[1]);
		assertEquals(relation[0], relations.scan(null).single()[0]);
		labels.definition = new Definition(List.of(1), 2);
		var attributes = new PgAttributeTable(schema).scan(null).toList();
		assertEquals(List.of("ID", "LABEL"), attributes.stream().map(row -> row[1]).toList());
		assertEquals(relation[0], attributes.get(0)[0]);
		assertEquals(List.of(false, true), attributes.stream().map(row -> row[5]).toList());
		labels.definition = new Definition(List.of(0, 1), 3);
		try (var c = ConvexDriver.connectView("CUSTOM", labels);
				var keys = c.getMetaData().getPrimaryKeys(null, "CUSTOM", "LABELS");
				var sql = c.createStatement();
				var columns = sql.executeQuery("SELECT column_name FROM information_schema.indexes ORDER BY ordinal_position")) {
			for (String name : List.of("ID", "LABEL")) {
				assertTrue(keys.next());
				assertEquals(name, keys.getString("COLUMN_NAME"));
				assertTrue(columns.next());
				assertEquals(name, columns.getString(1));
			}
			assertFalse(keys.next());
			assertFalse(columns.next());
		}
		assertEquals(List.of(true, true), new PgAttributeTable(schema).scan(null).toList().stream().map(row -> row[5]).toList());
		labels.definition = new Definition(List.of(), 4);
		assertEquals(List.of(false, false), new PgAttributeTable(schema).scan(null).toList().stream().map(row -> row[5]).toList());
		assertEquals(0, labels.scans);
		assertEquals(0, labels.lookups);
	}

	@Test void aViewDoesNotGrantTransactionsOrWrites() throws Exception {
		try (var c = ConvexDriver.connectView("CUSTOM", new Labels()); var s = c.createStatement()) {
			assertEquals("25006", assertThrows(SQLException.class, () -> s.execute("DELETE FROM labels")).getSQLState());
			assertEquals("25006", assertThrows(SQLException.class, () -> c.setReadOnly(false)).getSQLState());
			assertEquals("0A000", assertThrows(SQLException.class, () -> c.setAutoCommit(false)).getSQLState());
		}
	}
}
