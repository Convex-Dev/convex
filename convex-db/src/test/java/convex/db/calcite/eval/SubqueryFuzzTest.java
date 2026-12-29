package convex.db.calcite.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import convex.db.ConvexDB;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.DatabaseComponent;
import convex.db.lattice.RowLWW;

/**
 * Random conditions with up to three subqueries, on small tables with many NULLs, checked
 * against an evaluator that runs each subquery for each row as SQL defines it. No answer may
 * be wrong. Calcite fails to plan a few of these queries, which the caller sees as an error.
 *
 * Runs with {@code -Dconvex.test.extended=true}. {@link JoinSubqueryTest} has fixed cases for
 * everyday runs.
 */
@EnabledIfSystemProperty(named="convex.test.extended", matches="true")
public class SubqueryFuzzTest {

	private static final int ITERATIONS = 1500;
	/** How deep subqueries nest. */
	private static final int DEPTH = 2;

	private static final String[] COLUMNS = {"id", "x", "y"};
	private static final Integer[][] A = {{0, null, null}, {1, null, 1}, {2, 1, null}, {3, 1, 1}, {4, 2, 1}, {5, 0, 2}};
	private static final Integer[][] B = {{0, 1, null}, {1, null, 2}, {2, 1, 1}, {3, 2, 0}, {4, 2, 1}};

	/** SQL text, and its value given the current row of each enclosing query. */
	private record Sql<T>(String text, Function<Integer[][], T> value) {
		T at(Integer[][] rows) { return value.apply(rows); }
	}

	private Random random;
	private int subqueries;

	@Test
	void testMergedTables() throws Exception {
		check(ConvexDriver.connect(ConvexDB.create(RowLWW::merge).database("FUZZ")), "INTEGER", "INTEGER", 1);
	}

	@Test
	void testIndexedTables() throws Exception {
		check(ConvexDriver.connect("FUZZ", DatabaseComponent.create()), "INTEGER", "INTEGER", 2);
	}

	@Test
	void testMixedNumericColumns() throws Exception {
		check(ConvexDriver.connect("FUZZ", DatabaseComponent.create()), "BIGINT", "DECIMAL(10,2)", 3);
	}

	private void check(Connection connection, String type, String otherType, int seed) throws Exception {
		try (connection; Statement statement = connection.createStatement()) {
			for (String table : List.of("a", "b")) {
				statement.execute("CREATE TABLE " + table + " (id " + type + " PRIMARY KEY, x " + type + ", y " + otherType + ")");
				for (Integer[] row : table.equals("a") ? A : B) {
					statement.execute("INSERT INTO " + table + " VALUES (" + row[0] + ", " + row[1] + ", " + row[2] + ")");
				}
			}
			int failures = 0;
			for (int i = 0; i < ITERATIONS; i++) {
				random = new Random(seed * 1_000_003L + i);
				subqueries = 1 + random.nextInt(3);
				List<Sql<Boolean>> tests = new ArrayList<>();
				do tests.add(subquery(0)); while (subqueries > 0);
				if (!checkQuery(statement, tests, random.nextInt(3))) failures++;
			}
			assertTrue(failures <= ITERATIONS / 200, failures + " queries failed");
		}
	}

	/** Checks the rows of one query, or returns false if it fails. */
	private static boolean checkQuery(Statement statement, List<Sql<Boolean>> tests, int form) throws Exception {
		List<String> texts = tests.stream().map(Sql::text).toList();
		String sql = switch (form) {
			case 0 -> "SELECT t0.id, " + String.join(", ", texts) + " FROM a t0 ORDER BY t0.id";
			case 1 -> "SELECT t0.id FROM a t0 WHERE " + String.join(" AND ", texts) + " ORDER BY t0.id";
			default -> "SELECT t0.id FROM a t0 WHERE " + String.join(" OR ", texts) + " ORDER BY t0.id";
		};
		List<List<Object>> expected = new ArrayList<>();
		for (Integer[] row : A) {
			List<Boolean> answers = new ArrayList<>();
			for (var test : tests) answers.add(test.at(new Integer[][] {row}));
			List<Object> result = new ArrayList<>(List.of(row[0].toString()));
			if (form == 0) result.addAll(answers);
			else if (form == 1 ? !answers.stream().allMatch(Boolean.TRUE::equals) : !answers.contains(true)) continue;
			expected.add(result);
		}
		List<List<Object>> actual = new ArrayList<>();
		try (ResultSet rs = statement.executeQuery(sql)) {
			while (rs.next()) {
				List<Object> row = new ArrayList<>(List.of(rs.getString(1)));
				for (int i = 2; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getObject(i));
				actual.add(row);
			}
		} catch (Exception | AssertionError e) {
			return false;
		}
		assertEquals(expected, actual, sql);
		return true;
	}

	private static Boolean not(Boolean a) { return a == null ? null : (Boolean) !a; }

	private static Boolean and(Boolean a, Boolean b) {
		if (Boolean.FALSE.equals(a) || Boolean.FALSE.equals(b)) return false;
		return a == null || b == null ? null : (Boolean) true;
	}

	private static Boolean same(Integer a, Integer b) { return a == null || b == null ? null : (Boolean) a.equals(b); }

	private Sql<Integer> column(int query) {
		int column = random.nextInt(5) == 0 ? 0 : 1 + random.nextInt(2);
		return new Sql<>("t" + query + "." + COLUMNS[column], rows -> rows[query][column]);
	}

	private Sql<Boolean> comparison(int depth) {
		var own = column(depth);
		var other = column(random.nextInt(3) > 0 ? random.nextInt(depth) : depth);
		int constant = random.nextInt(3);
		return switch (random.nextInt(8)) {
			case 0, 1, 2 -> new Sql<>(own.text + " = " + other.text, rows -> same(own.at(rows), other.at(rows)));
			case 3 -> new Sql<>(own.text + " < " + other.text, rows -> {
				Integer a = own.at(rows), b = other.at(rows);
				return a == null || b == null ? null : (Boolean) (a < b);
			});
			case 4 -> new Sql<>("(" + own.text + " = " + other.text + ") IS NOT FALSE",
					rows -> !Boolean.FALSE.equals(same(own.at(rows), other.at(rows))));
			case 5 -> new Sql<>(other.text + " IS NULL", rows -> other.at(rows) == null);
			case 6 -> new Sql<>(other.text + " <> " + constant, rows -> not(same(other.at(rows), constant)));
			default -> new Sql<>(own.text + " IS NOT NULL", rows -> own.at(rows) != null);
		};
	}

	private Sql<Boolean> condition(int depth) {
		int kind = random.nextInt(10);
		if (kind == 2 || kind == 3) {
			var a = condition(depth);
			var b = condition(depth);
			return kind == 2 ? new Sql<>("(" + a.text + " AND " + b.text + ")", rows -> and(a.at(rows), b.at(rows)))
					: new Sql<>("(" + a.text + " OR " + b.text + ")", rows -> not(and(not(a.at(rows)), not(b.at(rows)))));
		}
		if (kind == 4) {
			var a = condition(depth);
			return new Sql<>("NOT (" + a.text + ")", rows -> not(a.at(rows)));
		}
		return kind > 4 && depth < DEPTH && subqueries > 0 ? subquery(depth) : comparison(depth);
	}

	/** A test that uses one subquery, in the query at the given depth. */
	private Sql<Boolean> subquery(int depth) {
		subqueries--;
		int inner = depth + 1;
		boolean first = random.nextBoolean();
		Sql<Boolean> where = random.nextInt(6) == 0 ? new Sql<>("1 = 1", rows -> true) : condition(inner);
		String from = " FROM " + (first ? "a" : "b") + " t" + inner + " WHERE " + where.text + ")";
		Function<Integer[][], List<Integer[][]>> matches = rows -> {
			List<Integer[][]> result = new ArrayList<>();
			for (Integer[] row : first ? A : B) {
				Integer[][] all = Arrays.copyOf(rows, inner + 1);
				all[inner] = row;
				if (Boolean.TRUE.equals(where.at(all))) result.add(all);
			}
			return result;
		};
		boolean negate = random.nextBoolean();
		var key = column(depth);
		var value = column(inner);
		switch (random.nextInt(5)) {
			case 0, 1:
				return new Sql<>((negate ? "NOT " : "") + "EXISTS (SELECT 1" + from, rows -> matches.apply(rows).isEmpty() == negate);
			case 2:
				boolean pair = random.nextBoolean();
				var key2 = column(depth);
				var value2 = column(inner);
				String text = pair ? "(" + key.text + ", " + key2.text + ")" : key.text;
				String values = pair ? value.text + " AS p, " + value2.text + " AS q" : value.text;
				return new Sql<>(text + (negate ? " NOT" : "") + " IN (SELECT " + values + from, rows -> {
					Boolean missing = true;
					for (Integer[][] match : matches.apply(rows)) {
						Boolean same = same(key.at(rows), value.at(match));
						if (pair) same = and(same, same(key2.at(rows), value2.at(match)));
						missing = and(missing, not(same));
					}
					return negate ? missing : not(missing);
				});
			case 3:
				return new Sql<>(key.text + " = (SELECT MAX(" + value.text + ")" + from, rows -> {
					Integer max = null;
					for (Integer[][] match : matches.apply(rows)) {
						Integer v = value.at(match);
						if (v != null && (max == null || v > max)) max = v;
					}
					return same(key.at(rows), max);
				});
			default:
				return new Sql<>("(SELECT COUNT(*)" + from + " < 2", rows -> matches.apply(rows).size() < 2);
		}
	}
}
