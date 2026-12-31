package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.calcite.adapter.enumerable.EnumerableRules;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.api.Test;

import convex.db.calcite.rules.ConvexRules;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.DatabaseComponent;

class PlannerIsolationTest {
	@Test void loadingConvexDoesNotChangeOtherCalcitePlanners() throws SQLException {
		var config = new Properties();
		config.setProperty("parserFactory", "org.apache.calcite.server.ServerDdlExecutor#PARSER_FACTORY");
		try (var plain = new org.apache.calcite.jdbc.Driver().connect("jdbc:calcite:", config);
				var statement = plain.createStatement()) {
			checkPlanner(plain, false);
			statement.execute("CREATE TABLE t (id INTEGER)");
			assertEquals(1, statement.executeUpdate("INSERT INTO t VALUES (1)"));
			try (var convex = ConvexDriver.connect("APP", DatabaseComponent.create())) {
				checkPlanner(convex, true);
				checkPlanner(plain, false);
				assertEquals(1, statement.executeUpdate("INSERT INTO t VALUES (2)"));
				try (var rows = statement.executeQuery("SELECT SUM(id) FROM t")) {
					assertTrue(rows.next());
					assertEquals(3, rows.getInt(1));
				}
			}
		}
	}

	private static void checkPlanner(Connection connection, boolean convex) throws SQLException {
		var checked = new AtomicBoolean();
		try (var hook = Hook.CONVERTED.addThread((RelNode rel) -> {
			var rules = rel.getCluster().getPlanner().getRules();
			assertEquals(convex, rules.contains(ConvexRules.FILTER));
			assertEquals(convex, rules.contains(ConvexTableModifyRule.INSTANCE));
			assertEquals(!convex, rules.contains(EnumerableRules.ENUMERABLE_TABLE_MODIFICATION_RULE));
			assertEquals(!convex, rules.contains(EnumerableRules.ENUMERABLE_JOIN_RULE));
			assertEquals(!convex, rules.contains(EnumerableRules.ENUMERABLE_AGGREGATE_RULE));
			checked.set(true);
		}); var s = connection.createStatement();
				var r = s.executeQuery("SELECT COUNT(*) FROM (VALUES (1), (2)) AS t(id)")) {
			assertTrue(checked.get());
			assertTrue(r.next());
			assertEquals(2, r.getLong(1));
		}
	}
}
