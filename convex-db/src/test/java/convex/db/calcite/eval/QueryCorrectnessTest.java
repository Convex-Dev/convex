package convex.db.calcite.eval;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.api.Test;

import convex.db.ConvexDB;
import convex.db.calcite.ConvexColumnType;
import convex.db.calcite.ConvexType;
import convex.db.calcite.rules.ConvexRules;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.DatabaseComponent;
import convex.db.lattice.RowLWW;

/** Exercises the same SQL values through projection, filter, grouping and Enumerable plans. */
class QueryCorrectnessTest {
	@Test
	void textComparisonsAndExtrema() throws Exception {
		try (Connection c = ConvexDB.create(RowLWW::merge).getConnection("text"); Statement s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, v VARCHAR)");
			s.execute("INSERT INTO t VALUES (1, 'b'), (2, 'a'), (3, 'd'), (4, NULL)");
			assertEquals(List.of("[1]", "[3]"), rows(s, "SELECT id FROM t WHERE v > 'a' ORDER BY id"));
			assertEquals(List.of("[2]"), rows(s, "SELECT id FROM t WHERE NOT (v > 'a') ORDER BY id"));
			assertEquals(List.of("[a, d]"), rows(s, "SELECT MIN(v), MAX(v) FROM t"));
			try (PreparedStatement p = c.prepareStatement("SELECT id FROM t WHERE v >= ? ORDER BY id")) {
				p.setString(1, "b");
				assertEquals(List.of("[1]", "[3]"), rows(p.executeQuery()));
			}
			s.execute("INSERT INTO t VALUES (5, 'c')");
			assertEquals(List.of("[a, d]"), rows(s, "SELECT MIN(v), MAX(v) FROM t"));
			assertEquals(List.of("[1]", "[5]"), rows(s, "SELECT id FROM t WHERE v BETWEEN 'b' AND 'c' ORDER BY id"));
			assertEquals(List.of(), rows(s, "SELECT id FROM t WHERE NOT (v = 'b') AND v IS NULL"));
		}
	}

	@Test
	void timestampLiteralsAndRanges() throws Exception {
		try (Connection c = ConvexDB.create(RowLWW::merge).getConnection("timestamps"); Statement s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, ts TIMESTAMP(0))");
			s.execute("INSERT INTO t VALUES (1, TIMESTAMP '2025-06-01 00:00:00'),"
					+ "(2, TIMESTAMP '2025-06-02 00:00:00'), (3, TIMESTAMP '2025-04-01 00:00:00'),"
					+ "(4, TIMESTAMP '2025-08-01 00:00:00'), (5, NULL)");
			assertEquals(List.of("[1]"), rows(s, "SELECT id FROM t WHERE ts = TIMESTAMP '2025-06-01 00:00:00'"));
			assertEquals(List.of("[1]", "[2]"), rows(s, "SELECT id FROM t WHERE ts BETWEEN TIMESTAMP '2025-05-01 00:00:00'"
					+ " AND TIMESTAMP '2025-07-01 00:00:00' ORDER BY id"));
			assertEquals(List.of("[2]", "[4]"), rows(s, "SELECT id FROM t WHERE ts > TIMESTAMP '2025-06-01 00:00:00' ORDER BY id"));
			try (PreparedStatement p = c.prepareStatement("SELECT id FROM t WHERE ts >= ? ORDER BY id")) {
				p.setTimestamp(1, java.sql.Timestamp.valueOf("2025-06-01 00:00:00"));
				assertEquals(List.of("[1]", "[2]", "[4]"), rows(p.executeQuery()));
			}
		}
	}

	@Test
	void integerDivisionAcrossExpressions() throws Exception {
		try (Connection c = ConvexDB.create(RowLWW::merge).getConnection("division"); Statement s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, n INTEGER)");
			s.execute("INSERT INTO t VALUES (1, 7), (2, 8), (3, 9), (4, 10), (5, -7), (6, NULL)");
			assertEquals(List.of("[1]"), rows(s, "SELECT id FROM t WHERE n / 2 = 3"));
			assertEquals(List.of("[2]", "[3]"), rows(s, "SELECT id FROM t WHERE n / 2 = 4 ORDER BY id"));
			assertEquals(List.of("[5]"), rows(s, "SELECT id FROM t WHERE n / 2 = -3"));
			assertEquals(List.of("[-3, 1]", "[3, 1]", "[4, 2]", "[5, 1]"),
					rows(s, "SELECT n / 2, COUNT(*) FROM t WHERE n IS NOT NULL GROUP BY n / 2 ORDER BY 1"));
			assertEquals(List.of("[1]"), rows(s, "SELECT id FROM t WHERE n / 2.0 = 3.5"));
			assertEquals(List.of("[6]"), rows(s, "SELECT id FROM t WHERE n / 2 IS NULL"));
		}
	}

	@Test
	void enumerableSumAndAverageKeepWidening() throws Exception {
		// Force the alternate aggregate implementation, independent of cost estimates.
		try (Hook.Closeable hook = Hook.PLANNER.addThread((RelOptPlanner planner) -> planner.removeRule(ConvexRules.AGGREGATE));
			 Connection c = ConvexDB.create(RowLWW::merge).getConnection("aggregate"); Statement s = c.createStatement()) {
			s.execute("CREATE TABLE d (id INTEGER, v VARCHAR)");
			s.execute("INSERT INTO d VALUES (1, 'one'), (2, 'two'), (3, 'three')");
			s.execute("CREATE TABLE f (id INTEGER, did INTEGER, amt INTEGER)");
			try (PreparedStatement p = c.prepareStatement("INSERT INTO f VALUES (?, ?, ?)")) {
				for (int i = 1; i <= 300; i++) {
					p.setInt(1, i); p.setInt(2, i % 3 + 1); p.setLong(3, Long.MAX_VALUE);
					p.executeUpdate();
				}
			}
			String sql = "SELECT d.id, SUM(f.amt), AVG(f.amt) FROM f JOIN d ON f.did = d.id GROUP BY d.id ORDER BY d.id";
			assertTrue(rows(s, "EXPLAIN PLAN FOR " + sql).toString().contains("EnumerableAggregate"));
			try (ResultSet r = s.executeQuery(sql)) {
				for (int i = 1; i <= 3; i++) {
					assertTrue(r.next());
					assertEquals(i, r.getInt(1));
					assertEquals(new BigDecimal(Long.MAX_VALUE).multiply(BigDecimal.valueOf(100)).stripTrailingZeros(), r.getBigDecimal(2).stripTrailingZeros());
					// Exact AVG across plans is separate column-codec work (#793); this
					// alternate plan must execute, with an exact widened SUM.
					assertEquals((double) Long.MAX_VALUE, r.getDouble(3));
				}
				assertFalse(r.next());
			}
			assertEquals(List.of("[null, null]"), rows(s, "SELECT SUM(amt), AVG(amt) FROM f WHERE id < 0"));
		}
	}

	@Test
	void dateLiteralsMatchLegacyUntypedColumns() throws Exception {
		// Older DDL recorded DATE as ANY (#793). Construct that stored schema directly:
		// new DATE declarations are refused, but the old epoch-day values must still read.
		var db = ConvexDB.create(RowLWW::merge);
		db.database("dates").tables().createTable("T", new String[] {"ID", "D"},
				new ConvexColumnType[] {ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.of(ConvexType.ANY)});
		try (Connection c = db.getConnection("dates"); Statement s = c.createStatement()) {
			s.execute("INSERT INTO t VALUES (1, DATE '2025-06-01'), (2, DATE '2025-06-02'), (3, DATE '2025-06-03')");
			assertEquals(List.of("[1]"), rows(s, "SELECT id FROM t WHERE d = DATE '2025-06-01'"));
			assertEquals(List.of("[2]", "[3]"), rows(s, "SELECT id FROM t WHERE d >= DATE '2025-06-02' ORDER BY id"));
			assertEquals(List.of("[1]", "[2]"), rows(s, "SELECT id FROM t WHERE d BETWEEN DATE '2025-06-01' AND DATE '2025-06-02' ORDER BY id"));
		}
	}

	private interface Check { void run(Statement s) throws Exception; }

	/** Runs a check on the same rows in both table formats. */
	private static void onEachFormat(Check check) throws Exception {
		for (boolean tree : new boolean[] {false, true}) {
			try (Connection c = tree ? ConvexDriver.connect("functions", DatabaseComponent.create())
						: ConvexDriver.connect(ConvexDB.create(RowLWW::merge).database("functions"));
				 Statement s = c.createStatement()) {
				s.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, name VARCHAR, g VARCHAR, n INTEGER, d DOUBLE, flag BOOLEAN, ts TIMESTAMP, b VARBINARY)");
				s.execute("INSERT INTO t VALUES (1, 'abc', 'x', 10, 1.55, TRUE, TIMESTAMP '2020-01-02 03:04:05', x'0102'),"
						+ "(2, NULL, 'x', 10, 2.5, FALSE, NULL, NULL), (3, 'a+b', 'a%', 20, -1.5, NULL, NULL, x'0202'),"
						+ "(4, '  pad ', NULL, NULL, NULL, TRUE, NULL, NULL), (5, '50%', 'y', 5, 0, TRUE, NULL, NULL),"
						+ "(6, 'true', 'z', 7, 7, FALSE, NULL, NULL), (7, 'false', 'z', 8, 8, FALSE, NULL, NULL),"
						+ "(8, 'a(b', 'y', 9, 1, NULL, NULL, NULL), (9, 'a\nb', 'y', -3, 1, NULL, NULL, NULL)");
				check.run(s);
			}
		}
	}

	private static void checkFilter(Statement s, String predicate, Integer... ids) throws Exception {
		var expected = Arrays.stream(ids).map(id -> "[" + id + "]").toList();
		assertEquals(expected, rows(s, "SELECT id FROM t WHERE " + predicate + " ORDER BY id"), predicate);
	}

	@Test
	void likeInFilters() throws Exception {
		onEachFormat(s -> {
			checkFilter(s, "name LIKE 'a%'", 1, 3, 8, 9);
			checkFilter(s, "name NOT LIKE 'a%'", 4, 5, 6, 7);
			checkFilter(s, "(name LIKE 'a%') IS NULL", 2);
			checkFilter(s, "id < 9 AND name LIKE 'a_b'", 3, 8);
			// Characters that mean something in a regular expression
			checkFilter(s, "name LIKE 'a+%'", 3);
			checkFilter(s, "name LIKE 'a(%'", 8);
			checkFilter(s, "name LIKE '%!%' ESCAPE '!'", 5);
			checkFilter(s, "id = 5 AND name LIKE '5%'", 5);
		});
	}

	@Test
	void textFunctionsInFilters() throws Exception {
		onEachFormat(s -> {
			checkFilter(s, "SUBSTRING(name FROM 2) = 'bc'", 1);
			checkFilter(s, "SUBSTRING(name FROM 0 FOR 3) = 'ab'", 1);
			checkFilter(s, "SUBSTRING(name FROM 9 FOR 2) = ''", 1, 3, 4, 5, 6, 7, 8, 9);
			checkFilter(s, "SUBSTRING('abc' FROM n) IS NULL", 4);
			checkFilter(s, "SUBSTRING(b FROM 2) = x'02'", 1, 3);
			checkFilter(s, "REPLACE(name, 'a', g) = 'xbc'", 1);
			checkFilter(s, "REPLACE(g, g, name) IS NULL", 2, 4);
			checkFilter(s, "TRIM(name) = 'pad'", 4);
			checkFilter(s, "name || g = 'abcx'", 1);
			checkFilter(s, "POSITION('b' IN name) = 2", 1);
			checkFilter(s, "CHAR_LENGTH(name) = 4", 6);
			checkFilter(s, "INITCAP(name) = 'Abc'", 1);
		});
	}

	@Test
	void castsInFilters() throws Exception {
		onEachFormat(s -> {
			checkFilter(s, "CASE WHEN id IN (6, 7) THEN CAST(name AS BOOLEAN) END", 6);
			checkFilter(s, "CAST(name AS VARCHAR(2)) = 'ab'", 1);
			checkFilter(s, "CAST(name AS CHAR(5)) = 'abc  '", 1);
			checkFilter(s, "CAST(n AS VARCHAR) = '10'", 1, 2);
			checkFilter(s, "CAST(flag AS VARCHAR) = 'TRUE'", 1, 4, 5);
			checkFilter(s, "CAST(ts AS VARCHAR) = '2020-01-02 03:04:05'", 1);
			checkFilter(s, "CAST(d AS DECIMAL(5, 0)) = 2.5");
			checkFilter(s, "CAST(n AS DECIMAL(12, 2)) = 10", 1, 2);
		});
	}

	@Test
	void arithmeticInFilters() throws Exception {
		onEachFormat(s -> {
			checkFilter(s, "n * id = 60", 3);
			checkFilter(s, "n - id < 0", 9);
			checkFilter(s, "(n - id) IS NULL", 4);
			checkFilter(s, "FLOOR(d) = 1", 1, 8, 9);
			checkFilter(s, "CEIL(d) = 2", 1);
			checkFilter(s, "EXTRACT(YEAR FROM ts) = 2020", 1);
			for (String division : List.of("MOD(n, id - 1)", "n / (id - 1)")) {
				var e = assertThrows(SQLException.class, () -> rows(s, "SELECT id FROM t WHERE " + division + " = 0"), division);
				assertEquals("22012", e.getSQLState(), division);
			}
		});
	}

	@Test
	void distinctAggregates() throws Exception {
		onEachFormat(s -> {
			assertEquals(List.of("[35, 3, 5]"), rows(s, "SELECT SUM(DISTINCT n), COUNT(DISTINCT n), MIN(DISTINCT n) FROM t WHERE id < 6"));
			assertEquals(List.of("[35, 56]"), rows(s, "SELECT SUM(DISTINCT n) FILTER (WHERE id < 6), SUM(DISTINCT n) FROM t"));
			assertEquals(List.of("[a%, 20, 20]", "[x, 10, 20]", "[y, 11, 11]", "[z, 15, 15]"),
					rows(s, "SELECT g, SUM(DISTINCT n), SUM(n) FROM t WHERE g IS NOT NULL GROUP BY g ORDER BY g"));
			assertEquals(List.of("[7, 8]"), rows(s, "SELECT COUNT(DISTINCT g, n), COUNT(g, n) FROM t"));
			try (ResultSet r = s.executeQuery("SELECT AVG(DISTINCT n) FROM t WHERE id < 6")) {
				assertTrue(r.next());
				assertEquals(35 / 3.0, r.getDouble(1), 1e-9);
			}
		});
	}

	@Test
	void groupingSets() throws Exception {
		onEachFormat(s -> {
			String from = " FROM t WHERE id IN (1, 2, 5) GROUP BY ";
			assertEquals(List.of("[x, 0, 20]", "[y, 0, 5]", "[null, 1, 25]"),
					rows(s, "SELECT g, GROUPING(g), SUM(n)" + from + "ROLLUP(g) ORDER BY 2, 1"));
			assertEquals(List.of("[null, null, 3]", "[null, 5, 1]", "[null, 10, 2]", "[x, null, 2]", "[x, 10, 2]", "[y, null, 1]", "[y, 5, 1]"),
					rows(s, "SELECT g, n, COUNT(*)" + from + "CUBE(g, n) ORDER BY g NULLS FIRST, n NULLS FIRST"));
			assertEquals(List.of("[null, 5, 1]", "[null, 10, 2]", "[x, null, 2]", "[y, null, 1]"),
					rows(s, "SELECT g, n, COUNT(*)" + from + "GROUPING SETS ((g), (n)) ORDER BY g NULLS FIRST, n NULLS FIRST"));
		});
	}

	private static List<String> rows(Statement s, String sql) throws Exception {
		return rows(s.executeQuery(sql));
	}

	private static List<String> rows(ResultSet result) throws Exception {
		try (result) {
			List<String> all = new ArrayList<>();
			while (result.next()) {
				List<Object> row = new ArrayList<>();
				for (int i = 1; i <= result.getMetaData().getColumnCount(); i++) row.add(result.getObject(i));
				all.add(row.toString());
			}
			return all;
		}
	}
}
