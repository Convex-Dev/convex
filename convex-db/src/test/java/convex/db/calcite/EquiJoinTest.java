package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import org.apache.calcite.rel.RelNode;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.api.Test;

import convex.core.data.Vectors;
import convex.db.calcite.rules.ConvexRules;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.BTreeTableProvider;
import convex.db.lattice.DatabaseComponent;

class EquiJoinTest {
	private record Row(int id, Integer grp, String tag) {}

	private static List<Row> populate(DatabaseComponent db, String name, int size) {
		var rows = new ArrayList<Row>();
		for (int i = 0; i < size; i++) {
			rows.add(new Row(i, i % 9 == 0 ? null : i % 5, i % 7 == 0 ? null : "t" + (i % 3)));
		}
		db.edit(name, BTreeTableProvider.INSTANCE, table -> {
			for (var row : rows) table.insert(Vectors.of(row.id, row.grp, row.tag));
		});
		return rows;
	}

	private static String plan(Connection c, String sql) throws Exception {
		try (var s = c.createStatement(); var rows = s.executeQuery("EXPLAIN PLAN FOR " + sql)) {
			assertTrue(rows.next());
			return rows.getString(1);
		}
	}

	private static List<String> pairs(ResultSet rows) throws Exception {
		try (rows) {
			var actual = new ArrayList<String>();
			while (rows.next()) actual.add(rows.getObject(1) + "/" + rows.getObject(2));
			Collections.sort(actual);
			return actual;
		}
	}

	// Independent nested-loop reference. Keep every duplicate and distinguish
	// an unmatched row from one whose key group has no qualifying pair.
	private static List<String> expected(List<Row> left, List<Row> right, String type, boolean nullSafe, int cutoff) {
		var result = new ArrayList<String>();
		boolean[] used = new boolean[right.size()];
		for (var a : left) {
			boolean matched = false;
			for (var b : right) {
				if (a.grp == null || !a.grp.equals(b.grp) || (!nullSafe && a.tag == null)
						|| !Objects.equals(a.tag, b.tag) || a.id + b.id <= cutoff) continue;
				result.add(a.id + "/" + b.id);
				used[b.id] = matched = true;
			}
			if (!matched && (type.equals("LEFT") || type.equals("FULL"))) result.add(a.id + "/null");
		}
		if (type.equals("RIGHT") || type.equals("FULL")) {
			for (var b : right) if (!used[b.id]) result.add("null/" + b.id);
		}
		Collections.sort(result);
		return result;
	}

	@Test void hashAndOrderedMergeAgreeWithReferenceAcrossDuplicatesNullsAndResiduals() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			for (var name : List.of("aa", "bb")) {
				s.execute("CREATE TABLE " + name + " (id INTEGER PRIMARY KEY, grp INTEGER, tag VARCHAR(10))");
			}
			var a = populate(db, "AA", 79);
			var b = populate(db, "BB", 117);
			for (boolean ordered : List.of(false, true)) {
				if (ordered) {
					s.execute("CREATE INDEX by_a ON aa(grp,tag)");
					s.execute("CREATE INDEX by_b ON bb(grp DESC,tag DESC)");
				}
				for (var type : List.of("INNER", "LEFT", "RIGHT", "FULL")) {
					for (boolean nullSafe : List.of(false, true)) {
						String sql = "SELECT a.id,b.id FROM aa a " + type + " JOIN bb b ON a.grp=b.grp AND a.tag "
								+ (nullSafe ? "IS NOT DISTINCT FROM" : "=") + " b.tag AND a.id+b.id > ?";
						String explain = plan(c, sql);
						assertTrue(explain.contains(ordered ? "ConvexOrderedMergeJoin" : "ConvexHashJoin"), explain);
						try (var p = c.prepareStatement(sql)) {
							for (int cutoff : List.of(0, 111, 500)) {
								p.setLong(1, cutoff);
								assertEquals(expected(a, b, type, nullSafe, cutoff), pairs(p.executeQuery()), sql);
							}
						}
					}
				}
			}
			String sql = "SELECT a.id,b.id FROM aa a FULL JOIN bb b ON a.grp=b.grp AND a.tag=b.tag AND a.id+b.id>20";
			try (var p = c.prepareStatement(sql)) {
				assertEquals(expected(a, b, "FULL", false, 20), pairs(p.executeQuery()));
				s.execute("DROP INDEX by_b");
				assertEquals(expected(a, b, "FULL", false, 20), pairs(p.executeQuery()));
			}
			// Exercise the sorting fallback with heterogeneous key comparators.
			try (var hook = Hook.CONVERTED.addThread((RelNode rel) -> rel.getCluster().getPlanner().removeRule(ConvexRules.HASH_JOIN))) {
				String explain = plan(c, sql);
				assertTrue(explain.contains("ConvexMergeJoin"), explain);
				assertEquals(expected(a, b, "FULL", false, 20), pairs(s.executeQuery(sql)));
			}
		}
	}

	@Test void buildTheSmallerInputAndKeepUnmatchedRowsFromBothDirections() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			s.execute("CREATE TABLE aa (id INTEGER PRIMARY KEY, grp INTEGER, tag VARCHAR(10))");
			s.execute("CREATE TABLE bb (id INTEGER PRIMARY KEY, grp INTEGER, tag VARCHAR(10))");
			var a = populate(db, "AA", 15);
			var b = populate(db, "BB", 200);
			for (boolean smallFirst : List.of(true, false)) {
				String sql = "SELECT a.id,b.id FROM " + (smallFirst ? "aa a FULL JOIN bb b" : "bb b FULL JOIN aa a")
						+ " ON a.grp=b.grp AND a.tag=b.tag AND a.id+b.id>40";
				String explain = plan(c, sql);
				assertTrue(explain.contains("ConvexHashJoin") && explain.contains(smallFirst ? "build=[left]" : "build=[right]"), explain);
				assertEquals(expected(a, b, "FULL", false, 40), pairs(s.executeQuery(sql)));
			}
		}
	}

	@Test void numericHashingRespectsSignedZeroNaNAndExactIntegerEquality() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			s.execute("CREATE TABLE nums (id INTEGER PRIMARY KEY, d DOUBLE, n BIGINT)");
			db.edit("NUMS", BTreeTableProvider.INSTANCE, table -> {
				for (int i = 0; i < 32; i++) {
					double d = switch (i) { case 0 -> -0.0; case 1 -> 0.0; case 2 -> Double.NaN; default -> i; };
					table.insert(Vectors.of(i, d, (1L << 60) + i));
				}
			});
			for (String field : List.of("d", "n")) {
				String sql = "SELECT COUNT(*) FROM nums a JOIN nums b ON a." + field + "=b." + field;
				String explain = plan(c, sql);
				assertTrue(explain.contains("ConvexHashJoin"), explain);
				try (var rows = s.executeQuery(sql)) {
					assertTrue(rows.next());
					assertEquals(field.equals("d") ? 33 : 32, rows.getLong(1));
				}
			}
		}
	}
}
