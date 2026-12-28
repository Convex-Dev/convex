package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.core.data.prim.CVMLong;
import convex.db.ConvexDB;
import convex.db.calcite.ConvexColumnType;
import convex.db.calcite.ConvexType;
import convex.db.jdbc.IdentifierPolicy;
import convex.db.lattice.RowLWW;
import convex.db.lattice.SQLDatabase;

/**
 * Tests for ConvexTable Calcite adapter, including adversarial cases.
 *
 * <p>Note: The current implementation assumes the first element of each row
 * is the primary key. This is a simplification - a production system would
 * need explicit PK declaration.
 */
public class ConvexTableTest {

	private static final AtomicLong DB_COUNTER = new AtomicLong();

	private ConvexDB cdb;
	private SQLDatabase db;
	private Connection conn;
	private String dbName;

	@BeforeEach
	void setUp() throws Exception {
		// Use unique database name for each test to avoid schema cache conflicts
		dbName = "testdb_" + DB_COUNTER.incrementAndGet();
		cdb = ConvexDB.create(RowLWW::merge);
		db = cdb.database(dbName);
		IdentifierPolicy.LOWER.applyTo(db);
		cdb.register(dbName);
		// Create typed table: id (INTEGER), name (VARCHAR), amount (INTEGER)
		db.tables().createTable("test_table",
			new String[]{"id", "name", "amount"},
			new ConvexType[]{ConvexType.INTEGER, ConvexType.VARCHAR, ConvexType.INTEGER});
		conn = DriverManager.getConnection("jdbc:convex:database=" + dbName);
	}

	@AfterEach
	void tearDown() throws Exception {
		assertAll("Close this test's connection and database",
			() -> { if (conn != null) conn.close(); },
			() -> { if (cdb != null) cdb.unregister(dbName); });
	}

	@Test
	void testBasicCRUD() throws SQLException {
		try (Statement stmt = conn.createStatement()) {
			// INSERT
			assertEquals(1, stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 100)"));
			assertEquals(1, stmt.executeUpdate("INSERT INTO test_table VALUES (2, 'Bob', 200)"));

			// SELECT
			try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM test_table")) {
				assertTrue(rs.next());
				assertEquals(2, rs.getInt(1));
			}

			// UPDATE
			assertEquals(1, stmt.executeUpdate("UPDATE test_table SET amount = 150 WHERE id = 1"));
			try (ResultSet rs = stmt.executeQuery("SELECT amount FROM test_table WHERE id = 1")) {
				assertTrue(rs.next());
				// Use getObject() since columns are ANY type
				assertEquals(150, ((Number) rs.getObject(1)).intValue());
			}

			// DELETE
			assertEquals(1, stmt.executeUpdate("DELETE FROM test_table WHERE id = 2"));
			try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM test_table")) {
				assertTrue(rs.next());
				assertEquals(1, rs.getInt(1));
			}
		}
	}

	/**
	 * Tests that updating an integer column with a string value throws an error.
	 *
	 * <p>With explicit type declarations, the INTEGER column should reject
	 * string values - either at Calcite validation or our type checking.
	 */
	@Test
	void testUpdateIntegerColumnWithStringThrows() throws SQLException {
		try (Statement stmt = conn.createStatement()) {
			// Insert integer value
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 100)");

			// Update integer column with string - should throw SQLException
			SQLException ex = assertThrows(SQLException.class, () -> {
				stmt.executeUpdate("UPDATE test_table SET amount = 'not-a-number' WHERE id = 1");
			}, "Updating INTEGER column with string should throw SQLException");

			// Verify the cause chain contains the type conversion error
			assertTrue(ex.getMessage().contains("Type conversion error")
				|| ex.getCause() != null, "SQLException should have type error message or cause");
		}
	}

	/**
	 * Tests updating the primary key column to a new value.
	 *
	 * <p>PostgreSQL-like behavior: PK updates are allowed as long as
	 * the new value doesn't violate uniqueness.
	 */
	@Test
	void testUpdatePrimaryKey() throws SQLException {
		try (Statement stmt = conn.createStatement()) {
			// Insert rows
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 100)");
			stmt.executeUpdate("INSERT INTO test_table VALUES (2, 'Bob', 200)");

			// Update PK to a new value (allowed - no conflict)
			int updated = stmt.executeUpdate("UPDATE test_table SET id = 99 WHERE id = 1");
			assertEquals(1, updated);

			// Verify old row is gone
			try (ResultSet rs = stmt.executeQuery("SELECT * FROM test_table WHERE id = 1")) {
				assertFalse(rs.next(), "Old row with id=1 should be deleted");
			}

			// Verify new row exists with new PK
			try (ResultSet rs = stmt.executeQuery("SELECT name FROM test_table WHERE id = 99")) {
				assertTrue(rs.next(), "New row with id=99 should exist");
				assertEquals("Alice", rs.getObject(1));
			}

			// Verify total count is still 2 (no duplicates)
			try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM test_table")) {
				assertTrue(rs.next());
				assertEquals(2, rs.getInt(1), "Should still have exactly 2 rows");
			}
		}
	}

	/**
	 * Tests that updating PK to an existing value throws a uniqueness error.
	 *
	 * <p>PostgreSQL-like behavior: unique constraint violation.
	 */
	@Test
	void testUpdatePrimaryKeyDuplicateThrows() throws SQLException {
		try (Statement stmt = conn.createStatement()) {
			// Insert rows
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 100)");
			stmt.executeUpdate("INSERT INTO test_table VALUES (2, 'Bob', 200)");

			// Try to update PK to an existing value - should throw
			SQLException ex = assertThrows(SQLException.class, () -> {
				stmt.executeUpdate("UPDATE test_table SET id = 2 WHERE id = 1");
			}, "Updating PK to existing value should throw unique constraint violation");

			assertTrue(ex.getMessage().contains("Unique constraint violation") ||
					   ex.getCause().getMessage().contains("Unique constraint violation"),
				"Error should mention unique constraint violation");
		}
	}

	/**
	 * Tests that ORDER BY works correctly with typed columns.
	 */
	@Test
	void testOrderByTypedColumn() throws SQLException {
		try (Statement stmt = conn.createStatement()) {
			// Insert integer values
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 300)");
			stmt.executeUpdate("INSERT INTO test_table VALUES (2, 'Bob', 100)");
			stmt.executeUpdate("INSERT INTO test_table VALUES (3, 'Charlie', 200)");

			// ORDER BY should work correctly with typed columns
			try (ResultSet rs = stmt.executeQuery("SELECT name, amount FROM test_table ORDER BY amount")) {
				assertTrue(rs.next());
				assertEquals("Bob", rs.getString(1));
				assertEquals(100, rs.getInt(2));

				assertTrue(rs.next());
				assertEquals("Charlie", rs.getString(1));
				assertEquals(200, rs.getInt(2));

				assertTrue(rs.next());
				assertEquals("Alice", rs.getString(1));
				assertEquals(300, rs.getInt(2));

				assertFalse(rs.next());
			}
		}
	}

	/**
	 * Tests inserting NULL values.
	 */
	@Test
	void testNullValues() throws SQLException {
		try (Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, NULL, NULL)");

			try (ResultSet rs = stmt.executeQuery("SELECT name, amount FROM test_table WHERE id = 1")) {
				assertTrue(rs.next());
				assertNull(rs.getObject(1));
				assertNull(rs.getObject(2));
			}
		}
	}

	/**
	 * Tests updating multiple columns at once.
	 */
	@Test
	void testUpdateMultipleColumns() throws SQLException {
		try (Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 100)");

			int updated = stmt.executeUpdate("UPDATE test_table SET name = 'Alicia', amount = 999 WHERE id = 1");
			assertEquals(1, updated);

			try (ResultSet rs = stmt.executeQuery("SELECT name, amount FROM test_table WHERE id = 1")) {
				assertTrue(rs.next());
				assertEquals("Alicia", rs.getObject(1));
				// Use getObject() since columns are ANY type
				assertEquals(999, ((Number) rs.getObject(2)).intValue());
			}
		}
	}

	/**
	 * Tests that WHERE clause with no matches returns 0 updated rows.
	 */
	/**
	 * An UPDATE that keeps its key writes the row once; only a key change deletes the old
	 * row first. Each write reads the database clock once, so a counting clock sees them.
	 */
	@Test
	void testUpdateWritesOnce() throws Exception {
		AtomicLong ticks = new AtomicLong();
		Supplier<CVMLong> clock = () -> CVMLong.create(ticks.incrementAndGet());
		ConvexDB counted = ConvexDB.create(RowLWW::merge, clock);
		String name = dbName + "_clock";
		IdentifierPolicy.LOWER.applyTo(counted.database(name));
		counted.database(name).tables().createTable("t",
			new String[]{"id", "amount"}, new ConvexType[]{ConvexType.INTEGER, ConvexType.INTEGER});
		counted.register(name);
		try (Connection c = DriverManager.getConnection("jdbc:convex:database=" + name);
			 Statement stmt = c.createStatement()) {
			stmt.executeUpdate("INSERT INTO t VALUES (1, 10)");
			long before = ticks.get();
			assertEquals(1, stmt.executeUpdate("UPDATE t SET amount = 20 WHERE id = 1"));
			assertEquals(before + 1, ticks.get(), "an update in place is one write");
			assertEquals(1, stmt.executeUpdate("UPDATE t SET id = 2 WHERE id = 1"));
			assertEquals(before + 3, ticks.get(), "a key change deletes the old row, then writes the new");
			try (ResultSet rs = stmt.executeQuery("SELECT id, amount FROM t")) {
				assertTrue(rs.next());
				assertEquals(2, rs.getInt(1));
				assertEquals(20, rs.getInt(2));
				assertFalse(rs.next());
			}
		} finally {
			counted.unregister(name);
		}
	}

	/**
	 * A multi-row INSERT is one write, and atomic: a value that does not fit its column
	 * leaves none of the statement's rows written.
	 */
	@Test
	void testMultiRowInsertIsOneAtomicWrite() throws Exception {
		AtomicLong ticks = new AtomicLong();
		ConvexDB counted = ConvexDB.create(RowLWW::merge, () -> CVMLong.create(ticks.incrementAndGet()));
		String name = dbName + "_batch";
		SQLDatabase cdb2 = counted.database(name);
		IdentifierPolicy.LOWER.applyTo(cdb2);
		cdb2.tables().createTable("t", new String[]{"id", "amount"}, new ConvexType[]{ConvexType.INTEGER, ConvexType.INTEGER});
		counted.register(name);
		try (Connection c = DriverManager.getConnection("jdbc:convex:database=" + name);
			 Statement stmt = c.createStatement()) {
			long before = ticks.get();
			assertEquals(3, stmt.executeUpdate("INSERT INTO t VALUES (1, 10), (2, 20), (3, 30)"));
			assertEquals(before + 1, ticks.get(), "three rows, one write");
			assertEquals(3, cdb2.tables().getRowCount("t"));

			assertThrows(SQLException.class,
				() -> stmt.executeUpdate("INSERT INTO t VALUES (4, 40), (5, 99999999999999999999999)"));
			assertEquals(3, cdb2.tables().getRowCount("t"), "no row of the failed statement is written");
			assertNull(cdb2.tables().selectByKey("t", CVMLong.create(4)));
		} finally {
			counted.unregister(name);
		}
	}

	/**
	 * INSERT adds only new rows, as the SQL standard has it: a key the table holds, or one
	 * repeated in the statement, is an integrity constraint violation (23000) and writes
	 * nothing. A deleted key may be inserted again.
	 */
	@Test
	void testInsertOfAnExistingKeyIsAUniqueViolation() throws Exception {
		try (Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'one', 10)");

			SQLException taken = assertThrows(SQLException.class,
				() -> stmt.executeUpdate("INSERT INTO test_table VALUES (2, 'two', 20), (1, 'uno', 11)"));
			assertDuplicateKey(taken);
			assertEquals(1, db.tables().getRowCount("test_table"), "nothing of the statement is written");
			assertEquals("one", db.tables().selectByKey("test_table", CVMLong.create(1)).get(1).toString());

			SQLException repeated = assertThrows(SQLException.class,
				() -> stmt.executeUpdate("INSERT INTO test_table VALUES (3, 'a', 1), (3, 'b', 2)"));
			assertDuplicateKey(repeated);
			assertNull(db.tables().selectByKey("test_table", CVMLong.create(3)));

			stmt.executeUpdate("DELETE FROM test_table WHERE id = 1");
			assertEquals(1, stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'again', 12)"));
		}
	}

	@Test
	void lateDuplicateLeavesWholeStatementUnwritten() throws SQLException {
		try (var stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'one', 7), (2, 'two', 8), (12, 'twelve', 12)");
			var initial = db.value();
			assertLateDuplicate(stmt);
			assertEquals(initial, db.value(), "even the first move and its tombstone must be absent");
		}
	}

	@Test
	void lateDuplicateKeepsEarlierWorkInTransaction() throws SQLException {
		try (var stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'one', 7), (2, 'two', 8)");
			conn.setAutoCommit(false);
			stmt.executeUpdate("INSERT INTO test_table VALUES (12, 'twelve', 12)");
			assertLateDuplicate(stmt);
			assertEquals(2, db.tables().getRowCount("test_table"), "no premature publication");
			conn.commit();
			assertEquals(3, db.tables().getRowCount("test_table"));
			assertNotNull(db.tables().selectByKey("test_table", CVMLong.create(12)));
			assertNull(db.tables().selectByKey("test_table", CVMLong.create(11)));
		}
	}

	private static void assertLateDuplicate(Statement stmt) throws SQLException {
		// Moving 1 to 11 succeeds in isolation. Moving 2 to 12 then collides.
		assertDuplicateKey(assertThrows(SQLException.class, () ->
			stmt.executeUpdate("UPDATE test_table SET id = id + 10 WHERE id < 3")));
		try (var rows = stmt.executeQuery("SELECT id, amount FROM test_table ORDER BY id")) {
			for (int[] expected : new int[][] {{1, 7}, {2, 8}, {12, 12}}) {
				assertTrue(rows.next());
				assertEquals(expected[0], rows.getInt(1));
				assertEquals(expected[1], rows.getInt(2));
			}
			assertFalse(rows.next());
		}
	}

	/** An UPDATE that moves a row to a key the table holds is the same violation. */
	@Test
	void testUpdateToAnExistingKeyIsAUniqueViolation() throws Exception {
		try (Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'one', 10), (2, 'two', 20)");
			assertDuplicateKey(assertThrows(SQLException.class,
				() -> stmt.executeUpdate("UPDATE test_table SET id = 2 WHERE id = 1")));
			assertEquals("one", db.tables().selectByKey("test_table", CVMLong.create(1)).get(1).toString());
		}
	}

	/**
	 * A duplicate key reaches JDBC callers as the standard integrity constraint violation,
	 * with the lattice's DuplicateKeyException as its cause.
	 */
	private static void assertDuplicateKey(SQLException e) {
		java.sql.SQLIntegrityConstraintViolationException violation = null;
		for (Throwable c = e; c != null && violation == null; c = c.getCause()) {
			if (c instanceof java.sql.SQLIntegrityConstraintViolationException v) violation = v;
		}
		assertNotNull(violation, "an integrity constraint violation in the cause chain");
		assertEquals("23000", violation.getSQLState());
		assertInstanceOf(convex.db.lattice.DuplicateKeyException.class, violation.getCause());
	}

	@Test
	void testInsertNew() {
		convex.core.data.AVector<convex.core.data.ACell> row =
			convex.core.data.Vectors.of(CVMLong.create(5), convex.core.data.Strings.create("e"), CVMLong.create(5));
		convex.core.data.AString t = convex.core.data.Strings.create("test_table");
		assertEquals(1, db.tables().insertNew(t, java.util.List.of(row)));
		convex.db.lattice.DuplicateKeyException e = assertThrows(convex.db.lattice.DuplicateKeyException.class,
			() -> db.tables().insertNew(t, java.util.List.of(row)));
		assertEquals(row, e.getRow());
		// The lattice API's insert is an upsert
		assertTrue(db.tables().insert("test_table", row));
	}

	@Test
	void testInsertAll() {
		java.util.List<convex.core.data.AVector<convex.core.data.ACell>> rows = java.util.List.of(
			convex.core.data.Vectors.of(CVMLong.create(7), convex.core.data.Strings.create("a"), CVMLong.create(1)),
			convex.core.data.Vectors.of(CVMLong.create(8), convex.core.data.Strings.create("b"), CVMLong.create(2)),
			convex.core.data.Vectors.of(CVMLong.create(7), convex.core.data.Strings.create("c"), CVMLong.create(3)));
		assertEquals(3, db.tables().insertAll("test_table", rows));
		assertEquals(2, db.tables().getRowCount("test_table"), "a later row of the same key replaces the earlier");
		assertEquals("c", db.tables().selectByKey("test_table", CVMLong.create(7)).get(1).toString());
		assertEquals(0, db.tables().insertAll("no_such_table", rows));
	}

	@Test
	void testUpdateNoMatch() throws SQLException {
		try (Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 100)");

			int updated = stmt.executeUpdate("UPDATE test_table SET amount = 999 WHERE id = 999");
			assertEquals(0, updated);
		}
	}

	/**
	 * Tests DELETE with no matches.
	 */
	@Test
	void testDeleteNoMatch() throws SQLException {
		try (Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 100)");

			int deleted = stmt.executeUpdate("DELETE FROM test_table WHERE id = 999");
			assertEquals(0, deleted);

			// Original row still exists
			try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM test_table")) {
				assertTrue(rs.next());
				assertEquals(1, rs.getInt(1));
			}
		}
	}

	/**
	 * Tests that ANY-typed columns allow string values and can be updated to different types.
	 *
	 * <p>Note: Calcite has limitations with literal translation for ANY type,
	 * so we test dynamic typing via UPDATE rather than INSERT of mixed types.
	 */
	@Test
	void testAnyTypeAllowsDynamicTyping() throws Exception {
		// Create a table with an ANY-typed column
		String anyTableName = "any_table_" + System.currentTimeMillis();
		db.tables().createTable(anyTableName,
			new String[]{"id", "data"},
			new ConvexType[]{ConvexType.INTEGER, ConvexType.ANY});

		try (Statement stmt = conn.createStatement()) {
			// Insert string value into ANY column
			stmt.executeUpdate("INSERT INTO " + anyTableName + " VALUES (1, 'text')");

			// Verify string value
			try (ResultSet rs = stmt.executeQuery("SELECT data FROM " + anyTableName + " WHERE id = 1")) {
				assertTrue(rs.next());
				assertEquals("text", rs.getObject(1));
			}

			// Update to a different string - ANY column accepts it
			stmt.executeUpdate("UPDATE " + anyTableName + " SET data = 'updated' WHERE id = 1");

			try (ResultSet rs = stmt.executeQuery("SELECT data FROM " + anyTableName + " WHERE id = 1")) {
				assertTrue(rs.next());
				assertEquals("updated", rs.getObject(1));
			}
		}
	}

	/**
	 * Tests that INSERT with wrong type throws error.
	 *
	 * <p>When inserting a string literal into an INTEGER column, Calcite
	 * validates the type and throws an error.
	 */
	@Test
	void testInsertWrongTypeThrows() throws SQLException {
		try (Statement stmt = conn.createStatement()) {
			// Try to insert a string into the INTEGER amount column - should throw SQLException
			SQLException ex = assertThrows(SQLException.class, () -> {
				stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 'not-a-number')");
			}, "Inserting string into INTEGER column should throw SQLException");

			// Verify the cause chain contains the type conversion error
			assertTrue(ex.getMessage().contains("Type conversion error")
				|| ex.getCause() != null, "SQLException should have type error message or cause");
		}
	}

	/**
	 * Tests parameterized types like VARCHAR(n) and DECIMAL(p,s).
	 */
	@Test
	void testParameterizedTypes() throws Exception {
		// Create a table with parameterized types
		String tableName = "typed_table_" + System.currentTimeMillis();
		db.tables().createTable(tableName,
			new String[]{"id", "code", "price", "description"},
			new ConvexColumnType[]{
				ConvexColumnType.of(ConvexType.INTEGER),
				ConvexColumnType.character(3),        // CHAR(3)
				ConvexColumnType.decimal(10, 2),      // DECIMAL(10,2)
				ConvexColumnType.varchar(100)         // VARCHAR(100)
			});

		try (Statement stmt = conn.createStatement()) {
			// Insert valid data
			stmt.executeUpdate("INSERT INTO " + tableName + " VALUES (1, 'ABC', 99.99, 'Test item')");

			// Verify data
			try (ResultSet rs = stmt.executeQuery("SELECT * FROM " + tableName + " WHERE id = 1")) {
				assertTrue(rs.next());
				assertEquals(1, rs.getInt("id"));
				assertEquals("ABC", rs.getString("code"));
				// DECIMAL returns BigDecimal
				assertEquals(99.99, rs.getDouble("price"), 0.001);
				assertEquals("Test item", rs.getString("description"));
			}
		}
	}

	// ========== Transaction Tests (Stage 1: verify Meta hooks work) ==========

	/**
	 * Tests that setAutoCommit, commit, and rollback don't throw.
	 * Stage 1: ConvexMeta overrides CalciteMetaImpl's UnsupportedOperationException.
	 */
	@Test
	void testTransactionMethodsDontThrow() throws SQLException {
		// These would throw UnsupportedOperationException without ConvexMeta
		assertDoesNotThrow(() -> conn.setAutoCommit(false));
		assertDoesNotThrow(() -> conn.commit());
		assertDoesNotThrow(() -> conn.rollback());
		assertDoesNotThrow(() -> conn.setAutoCommit(true));
	}

	/**
	 * Tests that DML works within a transaction block (auto-commit off).
	 */
	@Test
	void testDMLWithAutoCommitOff() throws SQLException {
		conn.setAutoCommit(false);
		try (Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 100)");
			conn.commit();

			try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM test_table")) {
				assertTrue(rs.next());
				assertEquals(1, rs.getInt(1));
			}
		}
		conn.setAutoCommit(true);
	}

	/**
	 * Tests that uncommitted transaction data is not visible outside the transaction.
	 * Inserts into the forked schema via the lattice API (SQL DML path fixed in Stage 4),
	 * then verifies a second connection cannot see the uncommitted data.
	 */
	@Test
	void testTransactionNotVisibleUntilCommitted() throws SQLException {
		// Insert initial data in auto-commit mode
		try (Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 100)");
		}

		// Open a second connection — reads from the parent (non-forked) DB
		try (Connection conn2 = java.sql.DriverManager.getConnection("jdbc:convex:database=" + dbName)) {
			// Start a transaction on conn — forks the DB
			conn.setAutoCommit(false);

			// Insert into the fork via the connection's (now forked) schema
			getConnectionSchema().getTables().insert("test_table", 2, "Bob", 200);

			// Transaction connection sees its own write (reads from fork)
			try (Statement stmt = conn.createStatement();
				 ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM test_table")) {
				assertTrue(rs.next());
				assertEquals(2, rs.getInt(1), "Transaction should see its own writes");
			}

			// Second connection does NOT see uncommitted data
			try (Statement stmt2 = conn2.createStatement();
				 ResultSet rs = stmt2.executeQuery("SELECT COUNT(*) FROM test_table")) {
				assertTrue(rs.next());
				assertEquals(1, rs.getInt(1), "Uncommitted data should not be visible outside transaction");
			}

			// Commit
			conn.commit();

			// Now second connection sees the committed data
			try (Statement stmt2 = conn2.createStatement();
				 ResultSet rs = stmt2.executeQuery("SELECT COUNT(*) FROM test_table")) {
				assertTrue(rs.next());
				assertEquals(2, rs.getInt(1), "Committed data should be visible after commit");
			}
		}

		conn.setAutoCommit(true);
	}

	/**
	 * Tests that rollback discards transaction changes.
	 */
	@Test
	void testRollbackDiscardsChanges() throws SQLException {
		// Insert initial data
		try (Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("INSERT INTO test_table VALUES (1, 'Alice', 100)");
		}

		// Start transaction
		conn.setAutoCommit(false);

		// Insert into the fork via the connection's schema
		getConnectionSchema().getTables().insert("test_table", 2, "Bob", 200);

		// Transaction sees it
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM test_table")) {
			assertTrue(rs.next());
			assertEquals(2, rs.getInt(1));
		}

		// Rollback
		conn.rollback();

		// Data should be gone — back to parent state
		try (Statement stmt = conn.createStatement();
			 ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM test_table")) {
			assertTrue(rs.next());
			assertEquals(1, rs.getInt(1), "Rollback should discard transaction changes");
		}

		conn.setAutoCommit(true);
	}

	/**
	 * Gets the ConvexSchema currently registered on the connection.
	 * During a transaction, this is the forked schema.
	 */
	private ConvexSchema getConnectionSchema() throws SQLException {
		var calciteConn = conn.unwrap(org.apache.calcite.jdbc.CalciteConnection.class);
		var sub = calciteConn.getRootSchema().getSubSchema(dbName);
		return sub.unwrap(ConvexSchema.class);
	}

	/**
	 * Tests ConvexColumnType.parse() for SQL type strings.
	 */
	@Test
	void testColumnTypeParsing() {
		// Simple types
		assertEquals(ConvexType.INTEGER, ConvexColumnType.parse("INTEGER").getBaseType());
		assertEquals(ConvexType.VARCHAR, ConvexColumnType.parse("VARCHAR").getBaseType());

		// Parameterized types
		ConvexColumnType varchar100 = ConvexColumnType.parse("VARCHAR(100)");
		assertEquals(ConvexType.VARCHAR, varchar100.getBaseType());
		assertEquals(100, varchar100.getPrecision());
		assertFalse(varchar100.hasScale());

		ConvexColumnType decimal = ConvexColumnType.parse("DECIMAL(10,2)");
		assertEquals(ConvexType.DECIMAL, decimal.getBaseType());
		assertEquals(10, decimal.getPrecision());
		assertEquals(2, decimal.getScale());

		ConvexColumnType char3 = ConvexColumnType.parse("CHAR(3)");
		assertEquals(ConvexType.CHAR, char3.getBaseType());
		assertEquals(3, char3.getPrecision());
	}
}
