package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.BTreeTable;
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

	private static final class Provider implements TableView.Indexed, DatabaseView {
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
