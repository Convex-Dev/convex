package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.api.Test;

import convex.db.ConvexDB;
import convex.db.calcite.rules.ConvexRules;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.DatabaseComponent;
import convex.db.lattice.RowLWW;

/**
 * Integer columns compared with decimals and doubles. Calcite presents a BIGINT
 * column as DECIMAL, but its cells are integers while a DECIMAL column holds
 * doubles, so the result must not depend on the access path or the join chosen.
 */
class MixedNumericTest {
	private static final long EXACT = 1L << 53;

	private interface Check { void run() throws Exception; }

	private Connection c;

	/** Run against both table formats, whose key lookups differ. */
	private void onEachFormat(Check check) throws Exception {
		try (var rows = ConvexDriver.connect(ConvexDB.create(RowLWW::merge).database("SHOP"))) { run(rows, check); }
		try (var trees = ConvexDriver.connect("SHOP", DatabaseComponent.create())) { run(trees, check); }
	}

	private void run(Connection connection, Check check) throws Exception {
		c = connection;
		try (var s = c.createStatement()) {
			s.execute("CREATE TABLE plain (k BIGINT PRIMARY KEY, v BIGINT)");
			s.execute("CREATE TABLE driver (id INTEGER PRIMARY KEY, whole DECIMAL(19,0), amt DECIMAL(10,2), d DOUBLE)");
			s.execute("INSERT INTO driver VALUES (1,5,5,5), (2,7,7,7), (3,9,8.6,8.6), (4,NULL,NULL,NULL)");
			try (var p = c.prepareStatement("INSERT INTO plain VALUES (?,?)")) {
				for (long i = 0; i < 100; i++) add(p, i);
				for (long i = EXACT - 1; i <= EXACT + 1; i++) add(p, i);
				p.executeBatch();
			}
		}
		check.run();
	}

	private static void add(PreparedStatement p, long i) throws Exception {
		p.setLong(1, i);
		p.setLong(2, i);
		p.addBatch();
	}

	private static List<String> rows(ResultSet r) throws Exception {
		try (r) {
			var result = new ArrayList<String>();
			while (r.next()) result.add(r.getString(1));
			result.sort(null);
			return result;
		}
	}

	private List<String> query(String sql) throws Exception {
		try (var s = c.createStatement()) { return rows(s.executeQuery(sql)); }
	}

	private String plan(String sql) throws Exception {
		return String.join("\n", query("EXPLAIN PLAN FOR " + sql));
	}

	private void checkAllPlans(List<String> expected, String sql) throws Exception {
		assertEquals(expected, query(sql), () -> sql);
		var removals = new ArrayList<List<RelOptRule>>();
		removals.add(ConvexRules.INDEX_JOINS);
		var noHash = new ArrayList<>(ConvexRules.INDEX_JOINS);
		noHash.add(ConvexRules.HASH_JOIN);
		removals.add(noHash);
		// Leave only Calcite's own join, which compares Java values.
		var calcite = new ArrayList<>(noHash);
		calcite.addAll(List.of(ConvexRules.JOIN, ConvexRules.MERGE_JOIN));
		removals.add(calcite);
		for (var rules : removals) {
			try (var hook = Hook.CONVERTED.addThread((RelNode rel) -> rules.forEach(rel.getCluster().getPlanner()::removeRule))) {
				assertEquals(expected, query(sql), () -> sql + " without " + rules);
			}
		}
	}

	@Test void joinsAgreeForEveryKeyTypeAndPlan() throws Exception { onEachFormat(this::checkJoins); }

	private void checkJoins() throws Exception {
		for (String column : List.of("k", "v")) {
			// The whole column holds 9 in row 3, and the others 8.6.
			for (String key : List.of("whole", "amt", "d")) {
				boolean third = key.equals("whole");
				var matched = third ? List.of("1", "2", "3") : List.of("1", "2");
				var unmatched = third ? List.of("4") : List.of("3", "4");
				String on = " ON d." + key + " = t." + column;
				checkAllPlans(matched, "SELECT d.id FROM driver d JOIN plain t" + on);
				checkAllPlans(unmatched, "SELECT d.id FROM driver d LEFT JOIN plain t" + on + " WHERE t.k IS NULL");
				checkAllPlans(matched, "SELECT d.id FROM driver d WHERE d." + key + " IN (SELECT " + column + " FROM plain)");
				checkAllPlans(matched, "SELECT d.id FROM driver d WHERE EXISTS (SELECT 1 FROM plain t WHERE t." + column + " = d." + key + ")");
				checkAllPlans(unmatched, "SELECT d.id FROM driver d WHERE NOT EXISTS (SELECT 1 FROM plain t WHERE t." + column + " = d." + key + ")");
			}
		}
		assertTrue(plan("SELECT d.id FROM driver d JOIN plain t ON d.whole = t.k").contains("ConvexIndexJoin"));
	}

	@Test void joinOnAnAggregateFindsTheIntegerKey() throws Exception {
		onEachFormat(() -> checkAllPlans(List.of("1", "2", "3"), "SELECT s.id FROM (SELECT id, SUM(whole) AS x FROM driver GROUP BY id) s JOIN plain t ON s.x = t.k"));
	}

	@Test void filtersMatchADoubleParameterByValue() throws Exception {
		onEachFormat(() -> { for (String column : List.of("k", "v")) checkDoubleParameter(column); });
	}

	private void checkDoubleParameter(String column) throws Exception {
		try (var p = c.prepareStatement("SELECT k FROM plain WHERE " + column + " = ?");
				var exists = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM plain WHERE " + column + " = ?)")) {
			for (double d : new double[] {5.0, -0.0, 5.5, -5.0, 200.0, Double.NaN, Double.POSITIVE_INFINITY, 1e300}) {
				boolean found = d == 5.0 || d == 0;
				p.setDouble(1, d);
				assertEquals(found ? List.of(Long.toString((long) d)) : List.of(), rows(p.executeQuery()), () -> column + " = " + d);
				exists.setDouble(1, d);
				try (var r = exists.executeQuery()) {
					assertTrue(r.next());
					assertEquals(found, r.getBoolean(1), () -> column + " = " + d);
				}
			}
			// Above 2^53 one double equals several integers, so no single key will do.
			p.setDouble(1, EXACT);
			assertEquals(List.of(Long.toString(EXACT), Long.toString(EXACT + 1)), rows(p.executeQuery()));
		}
	}

	@Test void nullSafeAndResidualConditionsAgree() throws Exception {
		onEachFormat(() -> {
			try (var s = c.createStatement()) { s.execute("INSERT INTO plain (k) VALUES (1000)"); }
			for (String key : List.of("whole", "amt")) {
				String on = " ON d." + key + " IS NOT DISTINCT FROM t.v";
				var matched = key.equals("whole") ? List.of("1", "2", "3", "4") : List.of("1", "2", "4");
				checkAllPlans(matched, "SELECT d.id FROM driver d JOIN plain t" + on);
				checkAllPlans(List.of("2"), "SELECT d.id FROM driver d JOIN plain t ON d." + key + " = t.v AND t.k > d.id + 4 AND t.k < 8");
				checkAllPlans(key.equals("whole") ? List.of() : List.of("3"),
						"SELECT d.id FROM driver d FULL JOIN plain t" + on + " WHERE t.k IS NULL");
			}
		});
	}

	@Test void joinOnALargeDoubleFindsEveryEqualInteger() throws Exception {
		onEachFormat(() -> {
			try (var p = c.prepareStatement("INSERT INTO driver (id, whole) VALUES (5, ?)")) {
				p.setDouble(1, EXACT);
				p.executeUpdate();
			}
			String sql = "SELECT t.k FROM driver d JOIN plain t ON d.whole = t.k WHERE d.id = 5";
			assertTrue(plan(sql).contains("ConvexIndexJoin"));
			assertEquals(List.of(Long.toString(EXACT), Long.toString(EXACT + 1)), query(sql));
		});
	}

	@Test void combiningAnIntegerWithADecimalKeepsTheFraction() throws Exception { onEachFormat(this::checkFractions); }

	private void checkFractions() throws Exception {
		for (String column : List.of("k", "v")) {
			assertEquals(List.of(), query("SELECT k FROM plain WHERE " + column + " = 5.5"));
			assertEquals(List.of("5"), query("SELECT k FROM plain WHERE " + column + " = 5.0"));
		}
		assertEquals(List.of("8.6"), query("SELECT CASE WHEN id=3 THEN amt ELSE t.k END FROM driver d, plain t WHERE d.id=3 AND t.k=5")
				.stream().map(x -> new java.math.BigDecimal(x).stripTrailingZeros().toPlainString()).toList());
	}
}
