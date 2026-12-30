package convex.db.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.api.Test;

import convex.db.calcite.ConvexSchema;
import convex.db.calcite.SqlDatabaseAdapter;
import convex.db.lattice.DatabaseComponent;

class PointQueryTest {
	private static final String SELECT = "SELECT label FROM items WHERE id = ";

	private static String label(Statement s, int id) throws SQLException {
		try (var r = s.executeQuery(SELECT + id)) {
			assertTrue(r.next());
			String value = r.getString("LABEL");
			assertFalse(r.next());
			return value;
		}
	}

	@Test void directSingleAndCompositeProbesKeepCalciteMetadataAndParameters() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			s.execute("CREATE TABLE items (label VARCHAR(16), id INTEGER PRIMARY KEY)");
			s.execute("INSERT INTO items VALUES ('red', 1), (NULL, 2), ('blue', 3)");
			s.execute("CREATE TABLE parts (label VARCHAR, itemid INTEGER, nodeid INTEGER, PRIMARY KEY(nodeid,itemid))");
			s.execute("INSERT INTO parts VALUES ('one', 4, 1), ('two', 4, 2), ('three', 4, 3)");
			var programs = new AtomicInteger();
			try (var hook = Hook.PROGRAM.addThread((Object ignored) -> { programs.incrementAndGet(); })) {
				try (var p = c.prepareStatement(SELECT + "?")) {
					assertEquals(1, p.getParameterMetaData().getParameterCount());
					assertEquals(Types.VARCHAR, p.getMetaData().getColumnType(1));
					p.setInt(1, 2);
					try (var r = p.executeQuery()) {
						assertTrue(r.next());
						assertNull(r.getString(1));
					}
					p.setNull(1, Types.BIGINT);
					try (var r = p.executeQuery()) { assertFalse(r.next()); }
				}
				try (var p = c.prepareStatement("SELECT label AS colour, nodeid FROM parts WHERE itemid = ? AND nodeid = ?")) {
					p.setInt(1, 4);
					p.setInt(2, 2);
					try (var r = p.executeQuery()) {
						assertTrue(r.next());
						assertEquals("two", r.getString("COLOUR"));
						assertEquals(2, r.getLong(2));
						assertFalse(r.next());
					}
				}
				assertEquals(0, programs.get(), "No cost-based search for an unambiguous key probe");
				try (var r = s.executeQuery("SELECT label FROM parts WHERE itemid = 4 ORDER BY nodeid")) {
					assertTrue(r.next());
					assertEquals("one", r.getString(1));
				}
				assertTrue(programs.get() > 0, "Leave sorting and partial keys to Calcite");
			}
		}
	}

	@Test void adHocQueriesReusePlansButReadCurrentRowsAndRebindAfterDdl() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			s.execute("CREATE TABLE items (label VARCHAR(16), id INTEGER PRIMARY KEY)");
			s.execute("INSERT INTO items VALUES ('red', 1), ('green', 2), ('blue', 3)");
			var prepared = new ArrayList<String>();
			try (var hook = Hook.PARSE_TREE.addThread((Object[] event) -> { prepared.add((String) event[0]); })) {
				assertEquals("red", label(s, 1));
				assertEquals("green", label(s, 2));
				assertEquals(java.util.List.of(SELECT + "?"), prepared);
				s.executeUpdate("UPDATE items SET label = 'lime' WHERE id = 2");
				s.execute("CREATE INDEX by_label ON items(label)");
				prepared.clear();
				assertEquals("lime", label(s, 2));
				assertTrue(prepared.isEmpty());
				try (var r = s.executeQuery(SELECT + "99999")) { assertFalse(r.next()); }
				assertEquals("blue", label(s, 3));
				s.execute("DROP TABLE items");
				s.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, label INTEGER)");
				s.executeUpdate("INSERT INTO items VALUES (1, 100), (2, 200)");
				prepared.clear();
				try (var r = s.executeQuery(SELECT + "1")) {
					assertEquals(Types.BIGINT, r.getMetaData().getColumnType(1));
					assertTrue(r.next());
					assertEquals(100, r.getLong(1));
				}
				assertEquals(java.util.List.of(SELECT + "1"), prepared);
				assertEquals("200", label(s, 2));
				s.execute("DROP TABLE items");
				assertEquals("42P01", assertThrows(SQLException.class, () -> s.executeQuery(SELECT + "1")).getSQLState());
			}
		}
	}

	@Test void currentTransactionAndSchemaOwnTheLookup() throws Exception {
		var db = DatabaseComponent.create();
		var other = new SqlDatabaseAdapter(DatabaseComponent.create());
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			c.unwrap(CalciteConnection.class).getRootSchema().add("ALT", new ConvexSchema(other, other, other, other, "ALT"));
			s.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, label VARCHAR)");
			s.execute("CREATE TABLE alt.items (id INTEGER PRIMARY KEY, label VARCHAR)");
			s.execute("INSERT INTO items VALUES (1, 'shop')");
			s.execute("INSERT INTO alt.items VALUES (1, 'other')");
			assertEquals("shop", label(s, 1));
			c.setSchema("ALT");
			assertEquals("other", label(s, 1));
			c.setSchema("SHOP");
			c.setAutoCommit(false);
			assertEquals("shop", label(s, 1));
			s.executeUpdate("UPDATE items SET label = 'draft' WHERE id = 1");
			assertEquals("draft", label(s, 1));
			c.rollback();
			assertEquals("shop", label(s, 1));
			c.setAutoCommit(true);
			c.setReadOnly(true);
			assertEquals("shop", label(s, 1));
			assertEquals("25006", assertThrows(SQLException.class, () -> s.execute("DELETE FROM items WHERE id = 1")).getSQLState());
		}
	}
}
