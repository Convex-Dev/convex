package convex.db.calcite.eval;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.calcite.rel.RelNode;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.db.ConvexDB;
import convex.db.calcite.ConvexColumnType;

import convex.db.calcite.ConvexType;
import convex.db.calcite.rules.ConvexRules;
import convex.db.jdbc.IdentifierPolicy;
import convex.db.lattice.RowLWW;
import convex.db.lattice.SQLDatabase;

/**
 * Tests for JOIN operations and subqueries.
 */
class JoinSubqueryTest {

	private static final AtomicLong DB_COUNTER=new AtomicLong();
	private final String dbName="join_test_"+DB_COUNTER.incrementAndGet();

	private ConvexDB cdb;
	private SQLDatabase db;
	private Connection conn;

	@BeforeEach
	void setUp() throws Exception {
		cdb = ConvexDB.create(RowLWW::merge);
		db = cdb.database(dbName);
		IdentifierPolicy.INSENSITIVE.applyTo(db);
		cdb.register(dbName);

		// Create customers table
		ConvexColumnType[] customerTypes = {
			ConvexColumnType.of(ConvexType.INTEGER),  // id
			ConvexColumnType.varchar(50),              // name
			ConvexColumnType.varchar(50)               // city
		};
		db.tables().createTable("customers", new String[]{"id", "name", "city"}, customerTypes);

		// Create orders table
		ConvexColumnType[] orderTypes = {
			ConvexColumnType.of(ConvexType.INTEGER),  // id
			ConvexColumnType.of(ConvexType.INTEGER),  // customer_id
			ConvexColumnType.of(ConvexType.DOUBLE),   // amount
			ConvexColumnType.varchar(20)               // status
		};
		db.tables().createTable("orders", new String[]{"id", "customer_id", "amount", "status"}, orderTypes);

		// Insert test data
		db.tables().insert("customers", 1L, "Alice", "London");
		db.tables().insert("customers", 2L, "Bob", "Paris");
		db.tables().insert("customers", 3L, "Carol", "London");
		db.tables().insert("customers", 4L, "Dave", "Berlin");

		db.tables().insert("orders", 101L, 1L, 100.00, "completed");
		db.tables().insert("orders", 102L, 1L, 200.00, "pending");
		db.tables().insert("orders", 103L, 2L, 150.00, "completed");
		db.tables().insert("orders", 104L, 3L, 300.00, "completed");
		db.tables().insert("orders", 105L, 5L, 50.00, "completed"); // customer_id 5 doesn't exist

		conn = DriverManager.getConnection("jdbc:convex:database="+dbName);
	}

	@AfterEach
	void tearDown() throws Exception {
		assertAll("Close this test's connection and database",
			() -> { if (conn != null) conn.close(); },
			() -> { if (cdb != null) cdb.unregister(dbName); });
	}

	// ========== INNER JOIN Tests ==========

	@Test
	void testInnerJoin() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT c.name, o.amount FROM customers c " +
				 "INNER JOIN orders o ON c.id = o.customer_id " +
				 "ORDER BY o.amount")) {
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name"));
			assertEquals(100.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Bob", rs.getString("name"));
			assertEquals(150.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name"));
			assertEquals(200.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Carol", rs.getString("name"));
			assertEquals(300.00, rs.getDouble("amount"), 0.01);
			assertFalse(rs.next()); // Order 105 has no matching customer
		}
	}

	@Test
	void testInnerJoinWithWhereOrderBy() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT c.name, o.amount FROM customers c " +
				 "INNER JOIN orders o ON c.id = o.customer_id " +
				 "WHERE o.status = 'completed' ORDER BY c.name")) {
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name"));
			assertEquals(100.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Bob", rs.getString("name"));
			assertEquals(150.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Carol", rs.getString("name"));
			assertEquals(300.00, rs.getDouble("amount"), 0.01);
			assertFalse(rs.next());
		}
	}

	@Test
	void testJoinWithAggregate() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT c.name, COUNT(*) as order_count, SUM(o.amount) as total " +
				 "FROM customers c " +
				 "INNER JOIN orders o ON c.id = o.customer_id " +
				 "GROUP BY c.name ORDER BY c.name")) {
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name"));
			assertEquals(2, rs.getInt("order_count"));
			assertEquals(300.00, rs.getDouble("total"), 0.01);
			assertTrue(rs.next());
			assertEquals("Bob", rs.getString("name"));
			assertEquals(1, rs.getInt("order_count"));
			assertEquals(150.00, rs.getDouble("total"), 0.01);
			assertTrue(rs.next());
			assertEquals("Carol", rs.getString("name"));
			assertEquals(1, rs.getInt("order_count"));
			assertEquals(300.00, rs.getDouble("total"), 0.01);
			assertFalse(rs.next());
		}
	}

	@Test
	void testInnerJoinWithWhereOrderByDesc() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT c.name, o.amount FROM customers c " +
				 "INNER JOIN orders o ON c.id = o.customer_id " +
				 "WHERE o.status = 'completed' ORDER BY o.amount DESC")) {
			assertTrue(rs.next());
			assertEquals("Carol", rs.getString("name"));
			assertEquals(300.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Bob", rs.getString("name"));
			assertEquals(150.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name"));
			assertEquals(100.00, rs.getDouble("amount"), 0.01);
			assertFalse(rs.next());
		}
	}

	// ========== LEFT JOIN Tests ==========

	@Test
	void testLeftJoin() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT c.name, o.amount FROM customers c " +
				 "LEFT JOIN orders o ON c.id = o.customer_id " +
				 "ORDER BY c.name, o.amount")) {
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name"));
			assertEquals(100.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name"));
			assertEquals(200.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Bob", rs.getString("name"));
			assertEquals(150.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Carol", rs.getString("name"));
			assertEquals(300.00, rs.getDouble("amount"), 0.01);
			assertTrue(rs.next());
			assertEquals("Dave", rs.getString("name"));
			assertNull(rs.getObject("amount")); // Dave has no orders
			assertFalse(rs.next());
		}
	}

	@Test
	void testLeftJoinFindUnmatched() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT c.name FROM customers c " +
				 "LEFT JOIN orders o ON c.id = o.customer_id " +
				 "WHERE o.id IS NULL")) {
			assertTrue(rs.next());
			assertEquals("Dave", rs.getString("name")); // No orders
			assertFalse(rs.next());
		}
	}

	// ========== Cross Join Tests ==========

	@Test
	void testCrossJoin() throws Exception {
		// Cross join produces cartesian product
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT c.name, o.id as order_id FROM customers c, orders o " +
				 "WHERE c.name = 'Alice' AND o.customer_id = 1 ORDER BY o.id")) {
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name"));
			assertEquals(101, ((Number) rs.getObject("order_id")).intValue());
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name"));
			assertEquals(102, ((Number) rs.getObject("order_id")).intValue());
			assertFalse(rs.next());
		}
	}

	// ========== Subquery Tests ==========

	@Test
	void testSubqueryInWhere() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT name FROM customers " +
				 "WHERE id IN (SELECT customer_id FROM orders WHERE amount > 100) " +
				 "ORDER BY name")) {
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name")); // Has order of 200
			assertTrue(rs.next());
			assertEquals("Bob", rs.getString("name")); // Has order of 150
			assertTrue(rs.next());
			assertEquals("Carol", rs.getString("name")); // Has order of 300
			assertFalse(rs.next());
		}
	}

	@Test
	void testSubqueryInSelect() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT name, " +
				 "  (SELECT COUNT(*) FROM orders WHERE customer_id = customers.id) as order_count " +
				 "FROM customers")) {
			// Collect results (order not guaranteed with correlated subqueries)
			java.util.Map<String, Integer> results = new java.util.HashMap<>();
			while (rs.next()) {
				results.put(rs.getString("name"), rs.getInt("order_count"));
			}
			assertEquals(4, results.size());
			assertEquals(2, results.get("Alice").intValue());
			assertEquals(1, results.get("Bob").intValue());
			assertEquals(1, results.get("Carol").intValue());
			assertEquals(0, results.get("Dave").intValue());
		}
	}

	@Test
	void testSubqueryInFrom() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT city, total_orders FROM " +
				 "  (SELECT c.city, COUNT(*) as total_orders " +
				 "   FROM customers c " +
				 "   INNER JOIN orders o ON c.id = o.customer_id " +
				 "   GROUP BY c.city) sub " +
				 "ORDER BY total_orders DESC")) {
			assertTrue(rs.next());
			assertEquals("London", rs.getString("city"));
			assertEquals(3, rs.getInt("total_orders")); // Alice(2) + Carol(1)
			assertTrue(rs.next());
			assertEquals("Paris", rs.getString("city"));
			assertEquals(1, rs.getInt("total_orders")); // Bob(1)
			assertFalse(rs.next());
		}
	}

	@Test
	void testExistsSubquery() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT name FROM customers c " +
				 "WHERE EXISTS (SELECT 1 FROM orders WHERE customer_id = c.id) " +
				 "ORDER BY name")) {
			assertTrue(rs.next());
			assertEquals("Alice", rs.getString("name"));
			assertTrue(rs.next());
			assertEquals("Bob", rs.getString("name"));
			assertTrue(rs.next());
			assertEquals("Carol", rs.getString("name"));
			assertFalse(rs.next()); // Dave has no orders
		}
	}

	// ========== DISTINCT Tests ==========

	@Test
	void testDistinct() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT DISTINCT city FROM customers ORDER BY city")) {
			assertTrue(rs.next());
			assertEquals("Berlin", rs.getString("city"));
			assertTrue(rs.next());
			assertEquals("London", rs.getString("city"));
			assertTrue(rs.next());
			assertEquals("Paris", rs.getString("city"));
			assertFalse(rs.next());
		}
	}

	@Test
	void testDistinctWithJoin() throws Exception {
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery(
				 "SELECT DISTINCT c.city FROM customers c " +
				 "INNER JOIN orders o ON c.id = o.customer_id " +
				 "ORDER BY c.city")) {
			assertTrue(rs.next());
			assertEquals("London", rs.getString("city")); // Alice, Carol
			assertTrue(rs.next());
			assertEquals("Paris", rs.getString("city")); // Bob
			assertFalse(rs.next()); // Berlin (Dave) has no orders
		}
	}

	// ========== SEMI join (a join whose right side only filters) ==========

	/** The ids the query returns, in order. */
	private String ids(String sql) throws Exception {
		StringBuilder sb = new StringBuilder();
		try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
			while (rs.next()) {
				if (sb.length() > 0) sb.append(',');
				sb.append(rs.getLong(1));
			}
		}
		return sb.toString();
	}

	private String plan(String sql) throws Exception {
		StringBuilder sb = new StringBuilder();
		try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("EXPLAIN PLAN FOR " + sql)) {
			while (rs.next()) sb.append(rs.getString(1)).append('\n');
		}
		return sb.toString();
	}

	/**
	 * A table joined with itself where only the left side's columns are selected,
	 * the right side is unique on the join key (its primary key) and the left side
	 * is filtered on three columns: Calcite plans a SEMI join and, from about 80
	 * rows on, gives it to ConvexJoin.
	 */
	@Test
	void testJoinUsedOnlyAsFilterBecomesSemiJoin() throws Exception {
		db.tables().createTable("content", new String[]{"id", "parent_id", "tool", "tp", "hdr"}, new ConvexColumnType[] {
			ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.of(ConvexType.INTEGER),
			ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.of(ConvexType.INTEGER),
			ConvexColumnType.varchar(20)
		});
		// parent_id: none for the first 5, else one of them or one that does not exist (id 99)
		StringBuilder expected = new StringBuilder();
		for (long i = 1; i <= 80; i++) {
			Long parent = i <= 5 ? null : (i % 6 == 0 ? 99L : (i % 5) + 1);
			db.tables().insert("content", i, parent, i % 7, i % 3, "h" + (i % 4));
			if (parent != null && parent != 99L && i % 7 == 5 && i % 3 == 1 && i % 4 == 1) {
				expected.append(expected.length() > 0 ? "," : "").append(i);
			}
		}
		String sql = "SELECT t.id FROM content t JOIN content m ON m.id = t.parent_id " +
			"WHERE t.tool = 5 AND t.tp = 1 AND t.hdr = 'h1'";
		assertFalse(expected.toString().isEmpty());
		assertTrue(plan(sql).contains("ConvexIndexJoin"));
		assertEquals(expected.toString(), ids(sql + " ORDER BY t.id"));
		// Preserve the original nested-loop SEMI regression even when the
		// planner prefers a primary key probe for this selective self-join.
		try (var hook = Hook.CONVERTED.addThread((RelNode rel) -> ConvexRules.INDEX_JOINS.forEach(rel.getCluster().getPlanner()::removeRule))) {
			String plan = plan(sql);
			assertTrue(plan.contains("ConvexJoin") && plan.contains("joinType=[semi]"), plan);
			assertEquals(expected.toString(), ids(sql + " ORDER BY t.id"));
		}
	}

	/**
	 * Membership in a column that is not a key, where a value can repeat or be NULL.
	 * A NULL on either side leaves a miss unknown, unless the subquery is empty.
	 */
	@Test
	void testMembershipInNonKeyColumn() throws Exception {
		db.tables().createTable("item", new String[]{"id", "v", "price"}, new ConvexColumnType[] {
			ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.decimal(10, 2)
		});
		db.tables().createTable("pick", new String[]{"id", "v"}, new ConvexColumnType[] {
			ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.of(ConvexType.INTEGER)
		});
		db.tables().insert("item", 1L, 1L, 1.0);
		db.tables().insert("item", 2L, 2L, 3.5);
		db.tables().insert("item", 3L, 3L, 3.0);
		db.tables().insert("item", 4L, null, null);
		db.tables().insert("pick", 1L, 1L);
		db.tables().insert("pick", 2L, 3L);
		db.tables().insert("pick", 3L, 3L);

		String notIn = "SELECT id FROM item WHERE v NOT IN (SELECT v FROM pick";
		assertEquals("2", ids(notIn + ") ORDER BY id"));
		assertEquals("2", ids("SELECT id FROM item WHERE price NOT IN (SELECT v FROM pick) ORDER BY id"));
		assertEquals("1,2,3,4", ids(notIn + " WHERE id > 9) ORDER BY id"));
		// Correlated: compare each item only with the pick of the same id
		assertEquals("2,4", ids("SELECT id FROM item WHERE COALESCE(v, 0) NOT IN (SELECT v FROM pick WHERE pick.id = item.id) ORDER BY id"));
		assertEquals("1,2,3", ids("SELECT id FROM item WHERE v IN (SELECT v FROM pick) OR id = 2 ORDER BY id"));

		db.tables().insert("pick", 4L, null);
		assertEquals("", ids(notIn + ") ORDER BY id"));
		assertEquals("2", ids(notIn + " WHERE v IS NOT NULL) ORDER BY id"));
		assertEquals("1,2,3", ids("SELECT id FROM item WHERE v IN (SELECT v FROM pick) OR id = 2 ORDER BY id"));
		try (Statement stmt = conn.createStatement();
				ResultSet rs = stmt.executeQuery("SELECT v IN (SELECT v FROM pick), v NOT IN (SELECT v FROM pick) FROM item ORDER BY id")) {
			for (Boolean found : new Boolean[] {true, null, true, null}) {
				assertTrue(rs.next());
				assertEquals(found, rs.getObject(1));
				assertEquals(found == null ? null : !found, rs.getObject(2));
			}
			assertFalse(rs.next());
		}
	}

	@Test
	void testLimitedMembership() throws Exception {
		var integer = ConvexColumnType.of(ConvexType.INTEGER);
		for (String table : List.of("item", "pick")) {
			db.tables().createTable(table, new String[]{"id", "x", "y"}, new ConvexColumnType[] {integer, integer, integer});
		}
		db.tables().insert("item", 1L, 1L, 1L);
		db.tables().insert("item", 2L, 2L, 1L);
		db.tables().insert("item", 3L, 3L, null);
		db.tables().insert("item", 4L, null, 2L);
		db.tables().insert("item", 5L, 2L, 2L);
		db.tables().insert("pick", 1L, 1L, null);
		db.tables().insert("pick", 2L, 2L, 1L);

		String head = "SELECT id FROM item WHERE (x,y) NOT IN (SELECT x,y FROM pick ";
		String first = head + "ORDER BY id LIMIT 1) ORDER BY id";
		String explain = plan(first);
		assertTrue(explain.contains("joinType=[anti]"), explain);
		assertEquals("2,3,5", ids(first));
		assertEquals("1,3,4,5", ids(head + "ORDER BY id LIMIT 1 OFFSET 1) ORDER BY id"));
		assertEquals("1,2,3,4,5", ids(head + "LIMIT 0) ORDER BY id"));
		assertEquals("3,4,5", ids(head + "WHERE pick.id<=item.id ORDER BY id DESC LIMIT 1) ORDER BY id"));
		assertEquals("1,2,3,5", ids(head + "ORDER BY id LIMIT 1) OR id=1 ORDER BY id"));
		try (var query = conn.prepareStatement("SELECT id FROM item WHERE (x,y) NOT IN "
				+ "(SELECT x,y+? FROM pick) ORDER BY id")) {
			assertEquals(List.of(3L, 5L), column(query, 0));
			assertEquals(List.of(2L, 3L), column(query, 1));
		}
		try (var query = conn.prepareStatement("SELECT (x,y) IN (SELECT x,y FROM pick WHERE id>=? ORDER BY id LIMIT 1) "
				+ "FROM item ORDER BY id")) {
			assertEquals(Arrays.asList(null, false, false, null, false), column(query, 1));
			assertEquals(List.of(false, true, false, false, false), column(query, 2));
		}
	}

	@Test
	void testNegativeExistenceFilters() throws Exception {
		String customers = "SELECT c.id FROM customers c WHERE ";
		String none = "NOT EXISTS (SELECT 1 FROM orders o WHERE o.customer_id=c.id)";
		String explain = plan(customers + none);
		assertTrue(explain.contains("joinType=[anti]"), explain);
		assertEquals("4", ids(customers + none + " ORDER BY c.id"));
		assertEquals("1,2,3,4", ids(customers + "NOT EXISTS (SELECT 1 FROM orders WHERE id<0) ORDER BY c.id"));
		assertEquals("", ids(customers + "NOT EXISTS (SELECT 1 FROM orders)"));
		assertEquals("1,4", ids(customers + none + " OR c.id=1 ORDER BY c.id"));
		try (var query = conn.prepareStatement(customers + "NOT EXISTS "
				+ "(SELECT 1 FROM orders o WHERE o.customer_id + c.id < ?) ORDER BY c.id")) {
			assertEquals(List.of(2L, 3L, 4L), column(query, 3));
			assertEquals(List.of(4L), column(query, 5));
		}
		try (var query = conn.prepareStatement(customers + "c.id>1 AND NOT EXISTS "
				+ "(SELECT 1 FROM orders o WHERE o.customer_id=c.id AND o.id>?) ORDER BY c.id")) {
			assertEquals(List.of(4L), column(query, 102));
			assertEquals(List.of(2L, 4L), column(query, 103));
			assertEquals(List.of(2L, 3L, 4L), column(query, 104));
		}
	}

	/** Queries whose rows Calcite loses when it turns subqueries into joins. */
	@Test
	void testCorrelatedSubqueriesKeepRows() throws Exception {
		ConvexColumnType integer = ConvexColumnType.of(ConvexType.INTEGER);
		for (String table : List.of("item", "pick")) {
			db.tables().createTable(table, new String[]{"id", "x", "y"}, new ConvexColumnType[] {integer, integer, integer});
		}
		db.tables().insert("item", 1L, null, 1L);
		db.tables().insert("item", 2L, 1L, null);
		db.tables().insert("item", 3L, 1L, 1L);
		db.tables().insert("item", 4L, 2L, 1L);
		db.tables().insert("pick", 1L, null, null);
		String select = "SELECT id FROM item i WHERE ";
		String none = "EXISTS (SELECT 1 FROM pick WHERE x = id)";

		// A NULL key in the second of two subqueries
		assertEquals("1,2,3,4", ids(select + "EXISTS (SELECT 1 FROM pick p WHERE p.x = i.x)"
			+ " OR EXISTS (SELECT 1 FROM pick p WHERE (p.x = i.x) IS NOT FALSE) ORDER BY id"));
		// A subquery that finds nothing, beside a correlated one
		assertEquals("1,2,3,4", ids(select + "EXISTS (SELECT 1 FROM pick p WHERE p.x = i.x) OR NOT " + none + " ORDER BY id"));
		// Two outer columns compared with one inner column
		assertEquals("1,2,4", ids(select + "(SELECT COUNT(*) FROM item j WHERE j.y = i.x AND j.y = i.y) < 2 ORDER BY id"));
		// A subquery that uses a row two levels out
		assertEquals("1,2,3,4", ids(select + "EXISTS (SELECT 1 FROM item j WHERE j.id = i.id"
			+ " AND NOT EXISTS (SELECT 1 FROM pick p WHERE p.x = i.x AND p.y = j.y)) ORDER BY id"));
		// Conditions on the outer row both inside and outside a multi-column test
		assertEquals("1,2,4", ids(select + "(x, id) NOT IN (SELECT j.x AS p, j.id AS q FROM item j WHERE j.id = i.id AND j.y = i.y AND j.id = 3) ORDER BY id"));
	}

	/** COUNT without GROUP BY has a row even if nothing matches, so the join keeps every customer. */
	@Test
	void testJoinWithCountOfNothing() throws Exception {
		String sql = "SELECT c.id FROM customers c CROSS JOIN (SELECT COUNT(*) AS n FROM orders WHERE customer_id = 99) t";
		assertEquals("1,2,3,4", ids(sql));
		assertEquals("4", ids("SELECT COUNT(*) FROM (" + sql + ") q"));
	}

	/** Rather than ignore the subquery and return wrong rows. */
	@Test
	void testOuterJoinSubqueryUsingBothTablesFails() {
		var e = assertThrows(java.sql.SQLException.class, () -> ids("SELECT c.id FROM customers c LEFT JOIN orders o"
			+ " ON c.id = o.customer_id AND c.id + o.id IN (SELECT id FROM orders)"));
		Throwable cause = e;
		while (cause.getCause() != null) cause = cause.getCause();
		assertEquals("0A000", assertInstanceOf(java.sql.SQLException.class, cause).getSQLState());
	}

	/** Whether two values are equal, or null if that is unknown. */
	private static Boolean same(Integer a, Integer b) {
		return a == null || b == null ? null : (Boolean) a.equals(b);
	}

	/** SQL's answer for whether a pair is in a list of pairs. */
	private static Boolean contains(List<Integer[]> list, Integer[] pair) {
		Boolean result = false;
		for (Integer[] other : list) {
			Boolean x = same(pair[0], other[0]), y = same(pair[1], other[1]);
			if (Boolean.FALSE.equals(x) || Boolean.FALSE.equals(y)) continue;
			if (x != null && y != null) return true;
			result = null;
		}
		return result;
	}

	/** Every pair of NULL, 1 and 2 against every list of up to two such pairs. */
	@Test
	void testPairMembershipWithNulls() throws Exception {
		Integer[] values = {null, 1, 2};
		List<Integer[]> pairs = new ArrayList<>();
		for (Integer x : values) for (Integer y : values) pairs.add(new Integer[] {x, y});
		List<List<Integer[]>> lists = new ArrayList<>(List.of(List.of()));
		for (int i = 0; i < pairs.size(); i++) {
			lists.add(List.<Integer[]>of(pairs.get(i)));
			for (int j = i; j < pairs.size(); j++) lists.add(List.of(pairs.get(i), pairs.get(j)));
		}
		ConvexColumnType integer = ConvexColumnType.of(ConvexType.INTEGER);
		db.tables().createTable("item", new String[]{"id", "x", "y"}, new ConvexColumnType[] {integer, integer, integer});
		db.tables().createTable("pick", new String[]{"id", "list", "x", "y"}, new ConvexColumnType[] {integer, integer, integer, integer});
		for (int i = 0; i < pairs.size(); i++) db.tables().insert("item", (long) i, pairs.get(i)[0], pairs.get(i)[1]);
		long id = 0;
		for (int list = 0; list < lists.size(); list++) {
			for (Integer[] pair : lists.get(list)) db.tables().insert("pick", id++, (long) list, pair[0], pair[1]);
		}

		String in = "(x, y) IN (SELECT x, y FROM pick WHERE list = ?)";
		String notIn = "(x, y) NOT IN (SELECT x, y FROM pick WHERE list = ?";
		try (var selected = conn.prepareStatement("SELECT " + in + " FROM item ORDER BY id");
				var found = conn.prepareStatement("SELECT id FROM item WHERE " + in + " ORDER BY id");
				var missing = conn.prepareStatement("SELECT id FROM item WHERE " + notIn + ") ORDER BY id");
				var correlated = conn.prepareStatement("SELECT id FROM item WHERE " + notIn + " AND pick.id >= item.id - 100) ORDER BY id");
				var either = conn.prepareStatement("SELECT id FROM item WHERE " + notIn + ") OR id < 0 ORDER BY id");
				var delete = conn.prepareStatement("DELETE FROM item WHERE " + notIn + ")")) {
			for (int list = 0; list < lists.size(); list++) {
				List<Object> answers = new ArrayList<>(), in1 = new ArrayList<>(), out = new ArrayList<>();
				for (int i = 0; i < pairs.size(); i++) {
					Boolean answer = contains(lists.get(list), pairs.get(i));
					answers.add(answer);
					if (Boolean.TRUE.equals(answer)) in1.add((long) i);
					if (Boolean.FALSE.equals(answer)) out.add((long) i);
				}
				String message = "list " + Arrays.deepToString(lists.get(list).toArray());
				assertEquals(answers, column(selected, list), message);
				assertEquals(in1, column(found, list), message);
				for (var query : List.of(missing, correlated, either)) assertEquals(out, column(query, list), message);
				conn.setAutoCommit(false);
				delete.setInt(1, list);
				assertEquals(out.size(), delete.executeUpdate(), message);
				conn.rollback();
				conn.setAutoCommit(true);
			}
		}
	}

	private static List<Object> column(PreparedStatement query, int parameter) throws Exception {
		List<Object> result = new ArrayList<>();
		query.setInt(1, parameter);
		try (ResultSet rs = query.executeQuery()) {
			while (rs.next()) result.add(rs.getObject(1));
		}
		return result;
	}

	/** A join on a column with NULLs: NULL = NULL is not true, so they match nothing. */
	@Test
	void testJoinOnNullKeys() throws Exception {
		db.tables().createTable("node", new String[]{"id", "parent_id", "tp"}, new ConvexColumnType[] {
			ConvexColumnType.of(ConvexType.INTEGER),
			ConvexColumnType.of(ConvexType.INTEGER),
			ConvexColumnType.of(ConvexType.INTEGER)
		});
		db.tables().insert("node", 1L, null, 5L);
		db.tables().insert("node", 2L, null, 0L);
		db.tables().insert("node", 3L, 1L, 1L);
		db.tables().insert("node", 4L, 1L, 1L);
		db.tables().insert("node", 5L, 2L, 1L);
		db.tables().insert("node", 6L, 3L, 0L);
		// NULL = NULL is not true: the two top nodes are not siblings
		assertEquals("3,3,4,4,5,6", ids(
			"SELECT a.id FROM node a JOIN node b ON a.parent_id = b.parent_id ORDER BY a.id"));
		// ... and in an outer join they come back unmatched
		assertEquals("1,2,3,3,4,4,5,6", ids(
			"SELECT a.id FROM node a LEFT JOIN node b ON a.parent_id = b.parent_id ORDER BY a.id"));
		assertEquals("1,2,3,3,4,4,5,6", ids(
			"SELECT COALESCE(b.id, 0) FROM node a RIGHT JOIN node b ON a.parent_id = b.parent_id ORDER BY 1"));
		assertEquals("0,0,1,2,3,3,4,4,5,6", ids(
			"SELECT COALESCE(a.id, 0) FROM node a FULL JOIN node b ON a.parent_id = b.parent_id ORDER BY 1"));
		// IS NOT DISTINCT FROM does match NULL with NULL
		assertEquals("1,1,2,2,3,3,4,4,5,6", ids(
			"SELECT a.id FROM node a JOIN node b ON a.parent_id IS NOT DISTINCT FROM b.parent_id ORDER BY a.id"));
	}
}
