package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.apache.calcite.jdbc.CalciteConnection;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.db.ConvexDB;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.RowLWW;
import convex.db.lattice.TableView;

/** A provider with its own catalogue and composite primary key. */
class IndexDdlTest {
	private static final class Provider implements DatabaseView, TableView.Indexed, TableView.Binding, IndexDdl {
		String index;
		List<Column> keys;
		int calls, probes, scans;
		private final AVector<ACell> row = Vectors.of(1, 2, "NL", "42");

		@Override public String[] getTableNames() { return new String[] {"LE"}; }
		@Override public TableView getTableView(String name) { return "LE".equals(name) ? this : null; }
		@Override public Binding getBinding() { return this; }
		@Override public String[] columnNames() { return new String[] {"NODEID", "ITEMID", "RA", "Reg No"}; }
		@Override public ColumnType[] columnTypes() {
			return new ColumnType[] {() -> "INTEGER", () -> "INTEGER", () -> "VARCHAR", () -> "VARCHAR"};
		}
		@Override public List<Integer> primaryKey() { return List.of(0, 1); }
		@Override public void forEachRow(Consumer<AVector<ACell>> action) {
			scans++;
			action.accept(row);
		}

		@Override public boolean tryCandidates(Map<Integer, ACell> equalities, Consumer<AVector<ACell>> action) {
			if (index == null || !equalities.containsKey(2)) return false;
			probes++;
			if (Strings.create("NL").equals(equalities.get(2))) action.accept(row);
			return true;
		}

		@Override public void createIndex(String table, Binding binding, String name, List<Column> columns,
				boolean unique, boolean ifNotExists) throws SQLException {
			calls++;
			assertSame(this, binding);
			assertEquals("LE", table);
			if (unique) throw new SQLFeatureNotSupportedException("No unique indexes here", "0A000");
			assertTrue(ifNotExists);
			index = name;
			keys = columns;
		}

		@Override public void dropIndex(String name, boolean ifExists) throws SQLException {
			calls++;
			assertTrue(ifExists);
			if (!name.equals(index)) throw new SQLException("Not authorised", "42501");
			index = null;
		}
	}

	@Test void mountResolvesNamesAndPreservesProviderDecisions() throws Exception {
		var provider = new Provider();
		try (var c = ConvexDriver.connectView("APP", provider, null, provider);
				var s = c.createStatement();
				var query = c.prepareStatement("SELECT itemid FROM le WHERE ra = 'NL'")) {
			assertFalse(s.execute("/* indexed */ CREATE INDEX IF NOT EXISTS \"by Ra\" ON app.le (ra ASC, \"Reg No\" DESC)"));
			assertEquals("by Ra", provider.index);
			assertEquals(List.of(new IndexDdl.Column("RA", false), new IndexDdl.Column("Reg No", true)), provider.keys);
			assertEquals("0A000", assertThrows(SQLException.class, () -> s.execute("CREATE UNIQUE INDEX u ON le (ra)")).getSQLState());
			assertEquals("42501", assertThrows(SQLException.class, () -> s.execute("DROP INDEX IF EXISTS nope")).getSQLState());
			assertEquals("25006", assertThrows(SQLException.class, () -> s.execute("DELETE FROM le")).getSQLState());
			try (var r = query.executeQuery()) { assertTrue(r.next()); assertEquals(2, r.getLong(1)); }
			s.execute("DROP INDEX IF EXISTS app.\"by Ra\"");
			assertNull(provider.index);
			assertEquals(4, provider.calls);
			try (var r = query.executeQuery()) { assertTrue(r.next()); assertEquals(2, r.getLong(1)); }
			s.execute("CREATE INDEX IF NOT EXISTS again ON le (ra, \"Reg No\")");
			try (var r = query.executeQuery()) { assertTrue(r.next()); assertEquals(2, r.getLong(1)); }
			assertEquals(2, provider.probes);
			assertEquals(1, provider.scans);
		}
	}

	@Test void rowWritesDoNotGrantIndexDdl() throws Exception {
		var provider = new Provider();
		try (var c = ConvexDriver.connectView("APP", provider, (name, binding, changes) -> 0);
				var s = c.createStatement()) {
			assertEquals("25006", assertThrows(SQLException.class, () -> s.execute("CREATE INDEX i ON le (ra)")).getSQLState());
		}
		assertEquals(0, provider.calls);
	}

	@Test void indexChangesCannotEscapeAStandardTransaction() throws Exception {
		var provider = new Provider();
		var db = ConvexDB.create(RowLWW::merge).database("MAIN");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			c.unwrap(CalciteConnection.class).getRootSchema().add("APP", new ConvexSchema(provider, null, provider, "APP"));
			s.execute("CREATE TABLE ordinary (id INTEGER)");
			assertEquals("0A000", assertThrows(SQLException.class, () -> s.execute("CREATE INDEX i ON ordinary (id)")).getSQLState());
			c.setAutoCommit(false);
			assertEquals("25000", assertThrows(SQLException.class, () ->
					s.execute("CREATE INDEX IF NOT EXISTS i ON app.le (ra)")).getSQLState());
			c.rollback();
			assertEquals(0, provider.calls);
		}
	}

	@Test void invalidInputNeverReachesProvider() throws Exception {
		var provider = new Provider();
		try (var c = ConvexDriver.connectView("APP", provider, null, provider); var s = c.createStatement()) {
			for (String sql : List.of("CREATE INDEX i ON le ()", "CREATE INDEX i ON le (lower(ra))",
					"CREATE INDEX i ON le (ra) WHERE ra IS NULL", "CREATE INDEX i ON le (ra); DROP TABLE le")) {
				assertEquals("42601", assertThrows(SQLException.class, () -> s.execute(sql)).getSQLState(), sql);
			}
			assertEquals("42703", assertThrows(SQLException.class, () -> s.execute("CREATE INDEX i ON le (x)")).getSQLState());
			assertEquals("42701", assertThrows(SQLException.class, () -> s.execute("CREATE INDEX i ON le (ra, RA)")).getSQLState());
			assertEquals("42P01", assertThrows(SQLException.class, () -> s.execute("CREATE INDEX i ON missing (x)")).getSQLState());
		}
		assertEquals(0, provider.calls);
	}
}
