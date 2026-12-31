package convex.db.psql;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMDouble;
import convex.core.data.prim.CVMLong;
import convex.db.ConvexDB;
import convex.db.calcite.ConvexColumnType;
import convex.db.calcite.ConvexType;
import convex.db.jdbc.IdentifierPolicy;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.MultiSchemaDatabase;
import convex.db.lattice.RowLWW;
import convex.db.lattice.SQLDatabase;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;

/**
 * Tests the extended query protocol message by message, driving the handler through an
 * EmbeddedChannel. Each response is summarised as its message types, with the values of
 * DataRows in brackets and the SQLSTATE of ErrorResponses in parentheses, followed by the
 * routine when one is given: "12D[Bob]CZ".
 */
public class PgExtendedQueryTest {

	private static final AtomicInteger DB_COUNTER = new AtomicInteger(0);
	private ConvexDB cdb;
	private SQLDatabase db;
	private String dbName;
	private EmbeddedChannel channel;
	/** JDBC statements prepared on the handler's connection, and how many of them are still open */
	private final AtomicInteger prepares = new AtomicInteger();
	private final AtomicInteger openStatements = new AtomicInteger();

	@BeforeEach
	public void setUp() {
		dbName = "pgext_" + DB_COUNTER.getAndIncrement();
		cdb = ConvexDB.create(RowLWW::merge);
		db = cdb.database(dbName);
		IdentifierPolicy.LOWER.applyTo(db);
		cdb.register(dbName);

		db.tables().createTable("users", new String[]{"id", "name", "email"}, new ConvexColumnType[] {
			ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.varchar(50), ConvexColumnType.varchar(100)});
		db.tables().insert("users", 1L, "Alice", "alice@example.com");
		db.tables().insert("users", 2L, "Bob", "bob@example.com");
		db.tables().createTable("items", new String[]{"id", "price", "active"}, new ConvexColumnType[] {
			ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.of(ConvexType.DOUBLE), ConvexColumnType.of(ConvexType.BOOLEAN)});

		channel = new EmbeddedChannel(new PgProtocolHandler(() -> {
			try {
				return tracked(DriverManager.getConnection("jdbc:convex:database=" + dbName));
			} catch (SQLException e) {
				throw new RuntimeException(e);
			}
		}, null));
		channel.writeInbound(new PgMessageDecoder.StartupMessage(3, 0, Map.of("user", "testuser", "database", dbName)));
		responses();
	}

	@AfterEach
	public void tearDown() {
		assertAll("Close this test's channel and database",
			() -> { if (channel != null) channel.finishAndReleaseAll(); },
			() -> { if (cdb != null) cdb.unregister(dbName); });
	}

	@Test
	void readOnlyBindingRefusesSimpleAndExtendedWritesAndRecoversAfterRollback() throws Exception {
		channel.finishAndReleaseAll();
		channel = new EmbeddedChannel(new PgProtocolHandler(() -> {
			try { return cdb.getReadOnlyConnection(dbName); }
			catch (SQLException e) { throw new RuntimeException(e); }
		}, null));
		channel.writeInbound(new PgMessageDecoder.StartupMessage(3, 0, Map.of("user", "testuser", "database", dbName)));
		responses();
		channel.writeInbound(new PgMessageDecoder.Query("DROP TABLE users"));
		assertEquals("E(25006)Z", responses());
		assertEquals("12E(25006)Z", execute("INSERT INTO users VALUES ($1, $2, $3)", new int[] {23, 25, 25}, "3", "Eve", "eve@example.com"));
		channel.writeInbound(new PgMessageDecoder.Query("BEGIN; DELETE FROM users"));
		assertEquals("CE(25006)Z", responses());
		channel.writeInbound(new PgMessageDecoder.Query("SELECT * FROM users"));
		assertEquals("E(25P02)Z", responses());
		channel.writeInbound(new PgMessageDecoder.Query("ROLLBACK"));
		assertEquals("CZ", responses());
		assertEquals("12D[Alice]CZ", query("SELECT name FROM users WHERE id = $1", 23, "1"));
	}

	private String simple(String sql) {
		channel.writeInbound(new PgMessageDecoder.Query(sql));
		return responses();
	}

	@Test
	void catalogueParametersAndLowerCaseNames() {
		assertEquals("12D[" + dbName + "]CZ", query(
				"SELECT table_schema FROM information_schema.tables WHERE table_name = $1", PgType.TEXT, "users"));
		assertEquals("12D[" + dbName + "]CZ", query(
				"SELECT nspname FROM pg_class c JOIN pg_catalog.pg_namespace n ON c.relnamespace=n.oid WHERE relname=$1",
				PgType.TEXT, "users"));
		assertEquals("TD[" + dbName + ", current_schema(), pg_class]CZ",
				simple("SELECT current_schema(), 'current_schema()', 'pg_class'"));
		assertEquals("CZ", simple("SET search_path TO missing"));
		assertEquals("TD[null]CZ", simple("SELECT current_schema()"));
		assertEquals("TD[" + dbName + "]CZ", simple("SELECT schemaname FROM pg_tables WHERE tablename='users'"));
		assertEquals("CZ", simple("RESET search_path"));
		assertEquals("TD[" + dbName + "]CZ", simple("SHOW search_path"));
	}

	private void openMultiSchema() {
		channel.finishAndReleaseAll();
		var database = MultiSchemaDatabase.create();
		channel = new EmbeddedChannel(new PgProtocolHandler(() -> {
			try { return tracked(ConvexDriver.connect(database)); }
			catch (SQLException e) { throw new RuntimeException(e); }
		}, null));
		channel.writeInbound(new PgMessageDecoder.StartupMessage(3, 0, Map.of("user", "testuser", "database", "test")));
		responses();
	}

	@Test
	void searchPathRebindsNamedQueriesAndFollowsTransactions() {
		openMultiSchema();
		assertEquals("CCCCCZ", simple("CREATE SCHEMA \"A,B\"; CREATE TABLE t(id INTEGER PRIMARY KEY, v INTEGER); "
				+ "CREATE TABLE \"A,B\".t(id INTEGER PRIMARY KEY, v INTEGER); INSERT INTO t VALUES(1,10); "
				+ "INSERT INTO \"A,B\".t VALUES(1,20)"));
		parse("find", "SELECT v FROM t WHERE id=$1", PgType.INT4);
		assertEquals("2D[10]CZ", run("find", "1"));
		assertEquals("12CZ", execute("SET SESSION search_path = missing, \"A,B\", public", new int[0]));
		assertEquals("12D[MISSING, \"A,B\", PUBLIC]CZ", execute("SHOW search_path", new int[0]));
		assertEquals("2D[20]CZ", run("find", "1"));
		assertEquals("TD[A,B]CZ", simple("SELECT CURRENT_SCHEMA"));
		assertEquals("CCTD[PUBLIC]CCZ", simple("BEGIN; SET LOCAL search_path TO public; SELECT current_schema(); COMMIT"));
		assertEquals("2D[20]CZ", run("find", "1"));
		assertEquals("CCZ", simple("BEGIN; RESET search_path"));
		assertEquals("2D[10]CZ", run("find", "1"));
		assertEquals("CZ", simple("ROLLBACK"));
		assertEquals("2D[20]CZ", run("find", "1"));
		assertEquals("CZ", simple("SET search_path TO 'public, missing'"));
		assertEquals("2D[10]CZ", run("find", "1"));
		assertEquals("E(42601)Z", simple("SET search_path TO public,"));
		assertEquals("TD[2]CZ", simple("SELECT count(*) FROM pg_class WHERE relname='T'"));
		assertEquals("CCCZ", simple("CREATE SCHEMA more; CREATE TABLE more.t(id INTEGER PRIMARY KEY, v VARCHAR); SET search_path TO more"));
		assertEquals("2E(0A000 RevalidateCachedQuery)Z", run("find", "1"));
		assertEquals("CZ", simple("RESET search_path"));
		assertEquals("2D[10]CZ", run("find", "1"));
	}

	// ========== Text format parameters ==========

	@Test
	public void testTextIntegerParameter() {
		assertEquals("12D[Bob]CZ", query("SELECT name FROM users WHERE id = $1", PgType.INT8, "2"));
		assertEquals("12D[Bob]CZ", query("SELECT name FROM users WHERE id = $1", PgType.INT4, " 2 "));
		assertEquals("12D[Bob]CZ", query("SELECT name FROM users WHERE id > $1", PgType.INT8, "1"));
	}

	@Test
	public void testUndeclaredTextParameterTakesInferredType() {
		assertEquals("12D[Bob]CZ", query("SELECT name FROM users WHERE id = $1", 0, "2"));
		assertEquals("12D[Bob]CZ", query("SELECT name FROM users WHERE id = $1", PgType.UNKNOWN, "2"));
		assertEquals("12D[2]CZ", query("SELECT id FROM users WHERE name = $1", 0, "Bob"));

		assertEquals("12CZ", execute("INSERT INTO users VALUES ($1, $2, $3)", new int[] {0, 0, 0}, "5", "Eve", "eve@example.com"));
		assertEquals(Vectors.of(5L, "Eve", "eve@example.com"), db.tables().selectByKey("users", CVMLong.create(5)));

		assertEquals("12CZ", execute("INSERT INTO items VALUES ($1, $2, $3)", new int[] {0, 0, 0}, "1", "2.5", "t"));
		assertEquals(Vectors.of(CVMLong.create(1), CVMDouble.create(2.5), CVMBool.TRUE), db.tables().selectByKey("items", CVMLong.create(1)));
		assertEquals("12D[1]CZ", query("SELECT id FROM items WHERE active = $1", 0, "yes"));
		assertEquals("12D[1]CZ", query("SELECT id FROM items WHERE price > $1", 0, "2.25"));
	}

	@Test
	public void testInvalidTextParameter() {
		assertEquals("12E(22P02)Z", query("SELECT name FROM users WHERE id = $1", PgType.INT8, "not-a-number"));
		assertEquals("12E(22P02)Z", query("SELECT name FROM users WHERE id = $1", 0, "not-a-number"));
		assertEquals("12E(22P02)Z", query("SELECT name FROM users WHERE id = $1", PgType.INT8, "2.5"));
		assertEquals("12E(22P02)Z", query("SELECT id FROM items WHERE price > $1", PgType.FLOAT8, "1d"));
		assertEquals("12E(22P02)Z", query("SELECT id FROM items WHERE active = $1", PgType.BOOL, "maybe"));
		assertEquals("12E(22003)Z", query("SELECT name FROM users WHERE id = $1", PgType.INT2, "70000"));
		assertEquals("12E(22003)Z", query("SELECT name FROM users WHERE id = $1", PgType.INT8, "9223372036854775808"));
		assertEquals("12E(22003)Z", query("SELECT id FROM items WHERE price > $1", PgType.FLOAT8, "1e400"));
	}

	@Test
	public void testTextParsing() throws SQLException {
		assertEquals(0xffffffffL, bound(PgType.OID, "4294967295"));
		assertEquals(-5L, bound(PgType.INT4, "-5"));
		assertEquals(Double.NEGATIVE_INFINITY, bound(PgType.FLOAT8, "-Infinity"));
		assertEquals((double) 0.1f, bound(PgType.FLOAT4, "0.1"));
		assertEquals(false, bound(PgType.BOOL, "OFF"));
		assertEquals("2", bound(PgType.VARCHAR, "2"));
	}

	// ========== Errors ==========

	/** After an error, every message up to Sync is discarded, so a later statement never runs. */
	@Test
	public void testErrorDiscardsUntilSync() {
		channel.writeInbound(new PgMessageDecoder.Parse("", "SELECT name FROM users WHERE id = $1", new int[] {PgType.INT8}));
		bind("", "not-a-number");
		channel.writeInbound(new PgMessageDecoder.Execute("", 0));
		channel.writeInbound(new PgMessageDecoder.Parse("", "INSERT INTO users VALUES ($1, $2, $3)", new int[] {0, 0, 0}));
		bind("", "7", "Mallory", "mallory@example.com");
		channel.writeInbound(new PgMessageDecoder.Execute("", 0));
		channel.writeInbound(PgMessageDecoder.Flush.INSTANCE);
		channel.writeInbound(PgMessageDecoder.Sync.INSTANCE);

		assertEquals("12E(22P02)Z", responses(), "nothing between the error and Sync gets a response");
		assertNull(db.tables().selectByKey("users", CVMLong.create(7)), "a statement after the error must not run");

		// Sync ends the error state
		assertEquals("12D[Bob]CZ", query("SELECT name FROM users WHERE id = $1", PgType.INT8, "2"));
	}

	// ========== Prepared statement reuse ==========

	@Test
	public void testSqlStateFromJdbcBoundary() {
		channel.writeInbound(new PgMessageDecoder.Query("SELEC 1"));
		assertEquals("E(42601)Z", responses());
		channel.writeInbound(new PgMessageDecoder.Query("SELECT * FROM no_such_table"));
		assertEquals("E(42P01)Z", responses());
		channel.writeInbound(new PgMessageDecoder.Query("SELECT no_such_column FROM users"));
		assertEquals("E(42703)Z", responses());
		channel.writeInbound(new PgMessageDecoder.Query("SELECT 1 / 0"));
		assertEquals("E(22012)Z", responses());
		channel.writeInbound(new PgMessageDecoder.Query("SELECT CAST(name AS INTEGER) FROM users"));
		assertEquals("TE(22P02)Z", responses());
		assertEquals("12E(22P02)Z", query("SELECT id FROM users WHERE CAST(name AS INTEGER) > $1", PgType.INT8, "0"));
	}

	/** A failed execution, in binding or in executing, leaves the statement working after Sync. */
	@Test
	public void testStatementWorksAfterError() {
		parse("s1", "SELECT 10 / $1 FROM users WHERE id = 2", PgType.INT8);
		assertEquals("2D[2]CZ", run("s1", "5"));
		assertEquals("2E(22012)Z", run("s1", "0"), "division by zero fails in executing");
		assertEquals("2D[5]CZ", run("s1", "2"));
		assertEquals("2E(22P02)Z", run("s1", "abc"), "invalid text fails in binding");
		assertEquals("2D[10]CZ", run("s1", "1"));
		assertEquals(1, prepares.get(), "every execution uses the statement's one JDBC statement");
	}

	/** A Parse under the name of an open statement replaces it, and Close closes it. */
	@Test
	public void testParseReplacesStatement() {
		parse("s1", "SELECT name FROM users WHERE id = $1", PgType.INT8);
		assertEquals("2D[Bob]CZ", run("s1", "2"));
		parse("s1", "SELECT email FROM users WHERE id = $1", PgType.INT8);
		assertEquals("2D[bob@example.com]CZ", run("s1", "2"));
		assertEquals("2D[alice@example.com]CZ", run("s1", "1"));
		assertEquals(2, prepares.get());
		assertEquals(1, openStatements.get(), "the replaced statement's JDBC statement is closed");

		channel.writeInbound(new PgMessageDecoder.Close((byte) 'S', "s1"));
		channel.writeInbound(PgMessageDecoder.Sync.INSTANCE);
		assertEquals("3Z", responses());
		assertEquals(0, openStatements.get());
	}

	/** A later execution binds only its own values: a parameter it does not supply is not the previous one. */
	@Test
	public void testParametersClearedBetweenExecutions() {
		parse("s1", "SELECT name FROM users WHERE id = $1 OR email = $2", PgType.INT8, PgType.VARCHAR);
		assertEquals("2D[Alice]D[Bob]CZ", run("s1", "1", "bob@example.com"));
		assertEquals("2E(42000)Z", run("s1", "1"), "the second parameter is unbound, not bob@example.com");
		assertEquals("2D[Alice]D[Bob]CZ", run("s1", "2", "alice@example.com"));
	}

	/** Every JDBC statement kept for a statement is closed when the connection ends, also after an error. */
	@Test
	public void testConnectionEndClosesStatements() {
		parse("s1", "SELECT name FROM users WHERE id = $1", PgType.INT8);
		parse("s2", "SELECT 10 / $1 FROM users WHERE id = 2", PgType.INT8);
		assertEquals("2D[Bob]CZ", run("s1", "2"));
		assertEquals("2E(22012)Z", run("s2", "0"));
		assertEquals("12D[Alice]CZ", query("SELECT name FROM users WHERE id = $1", PgType.INT8, "1"));
		assertEquals(3, openStatements.get());

		channel.close();
		assertEquals(0, openStatements.get());
	}

	// ========== Row limits ==========

	/** An Execute that reaches its limit suspends the portal, and the next one goes on from there. */
	@Test
	public void testRowLimitSuspendsAndResumes() {
		insertItems(5);
		assertEquals("CZ", simple("BEGIN"));
		parse("s1", "SELECT id FROM items WHERE id > $1 ORDER BY id", PgType.INT8);
		bindPortal("c1", "s1", "0");
		assertEquals("2D[1]D[2]sZ", fetch("c1", 2));
		assertEquals("D[3]D[4]sZ", fetch("c1", 2));
		assertEquals("D[5]CZ", fetch("c1", 2));

		// PostgreSQL does not look past the limit, so a last row that reaches it ends no result
		bindPortal("c1", "s1", "3");
		assertEquals("2D[4]D[5]sZ", fetch("c1", 2));
		assertEquals("CZ", fetch("c1", 0));
		assertEquals(1, prepares.get());
	}

	/** Suspended portals of one statement are independent, and see no later change to the table. */
	@Test
	public void testSuspendedPortalsAreIndependent() {
		insertItems(4);
		assertEquals("CZ", simple("BEGIN"));
		parse("s1", "SELECT id FROM items WHERE id > $1 ORDER BY id", PgType.INT8);
		bindPortal("c1", "s1", "0");
		assertEquals("2D[1]sZ", fetch("c1", 1));
		bindPortal("c2", "s1", "2");
		assertEquals("2D[3]sZ", fetch("c2", 1));
		assertEquals("CZ", simple("INSERT INTO items VALUES (9, 9, TRUE)"));
		assertEquals("2D[4]D[9]CZ", run("s1", "3"));
		channel.writeInbound(new PgMessageDecoder.Close((byte) 'S', "s1"));
		assertEquals("3D[4]CZ", fetch("c2", 0));
		assertEquals("D[2]D[3]D[4]CZ", fetch("c1", 0));
		assertEquals(0, openStatements.get(), "the statement is closed, so its JDBC statements go with the portals");
	}

	/** The rest of a result is dropped when its transaction ends, and its JDBC statement is used again. */
	@Test
	public void testSuspendedPortalEndsWithItsTransaction() {
		insertItems(3);
		parse("s1", "SELECT id FROM items WHERE id > $1 ORDER BY id", PgType.INT8);
		bindPortal("c1", "s1", "0");
		channel.writeInbound(new PgMessageDecoder.Execute("c1", 1));
		channel.writeInbound(PgMessageDecoder.Flush.INSTANCE);
		assertEquals("2D[1]s", responses());
		assertEquals("D[2]sZ", fetch("c1", 1), "outside a block, Sync ends the transaction");
		assertEquals("E(34000)Z", fetch("c1", 1));

		for (String end : List.of("COMMIT", "ROLLBACK")) {
			assertEquals("CZ", simple("BEGIN"));
			bindPortal("c1", "s1", "0");
			assertEquals("2D[1]sZ", fetch("c1", 1));
			assertEquals("CZ", simple(end));
			assertEquals("E(34000)Z", fetch("c1", 1), end);
		}
		assertEquals("2D[1]D[2]D[3]CZ", run("s1", "0"));
		assertEquals(1, prepares.get());
	}

	@Test void suspendedStatementKeepsItsResultTypeAcrossSearchPaths() {
		openMultiSchema();
		assertEquals("CCCCCZ", simple("CREATE SCHEMA other; CREATE TABLE t(id INTEGER PRIMARY KEY, v INTEGER); "
				+ "CREATE TABLE other.t(id INTEGER PRIMARY KEY, v VARCHAR); INSERT INTO t VALUES(1,10); "
				+ "INSERT INTO other.t VALUES(1,'text')"));
		for (boolean parameter : List.of(true, false)) {
			assertEquals("CZ", simple("BEGIN"));
			parse("s", "SELECT v FROM t" + (parameter ? " WHERE id=$1" : ""), parameter ? new int[]{PgType.INT4} : new int[0]);
			var args = parameter ? new String[]{"1"} : new String[0];
			bindPortal("first", "s", args);
			assertEquals("2D[10]sZ", fetch("first", 1));
			assertEquals("CZ", simple("SET LOCAL search_path TO other"));
			channel.writeInbound(new PgMessageDecoder.Describe((byte) 'P', "first"));
			channel.writeInbound(PgMessageDecoder.Flush.INSTANCE);
			assertEquals("T", responses(), "a suspended portal still describes its original rows");
			assertEquals(1, openStatements.get());
			assertEquals("2E(0A000 RevalidateCachedQuery)Z", run("s", args));
			assertEquals("CZ", simple("ROLLBACK"));
			assertEquals("2D[10]CZ", run("s", args));
			assertEquals(1, openStatements.get());
		}
	}

	@Test void transactionEndExpiresAllPortalsButKeepsTheStatement() {
		parse("s", "SELECT id FROM users WHERE id=$1", PgType.INT8);
		for (String end : List.of("COMMIT", "ROLLBACK")) {
			assertEquals("CZ", simple("BEGIN"));
			bindPortal("bound", "s", "1");
			bindPortal("done", "s", "2");
			assertEquals("22D[2]CZ", fetch("done", 0));
			assertEquals("CZ", simple(end));
			assertEquals("E(34000)Z", fetch("done", 0));
			assertEquals("E(34000)Z", fetch("bound", 0));
		}
		assertEquals("2D[1]CZ", run("s", "1"));
		assertEquals("E(34000)Z", fetch("", 0), "Sync ends the implicit transaction");
		assertEquals("2D[2]CZ", run("s", "2"));
	}

	@Test
	public void testClosingSuspendedPortals() {
		insertItems(3);
		assertEquals("CZ", simple("BEGIN"));
		parse("s1", "SELECT id FROM items WHERE id > $1 ORDER BY id", PgType.INT8);
		bindPortal("c1", "s1", "0");
		assertEquals("2D[1]sZ", fetch("c1", 1));
		channel.writeInbound(new PgMessageDecoder.Close((byte) 'P', "c1"));
		assertEquals("3E(34000)Z", fetch("c1", 1));
		assertEquals("CZ", simple("ROLLBACK"));

		assertEquals("CZ", simple("BEGIN"));
		for (String portal : List.of("c1", "c2")) {
			bindPortal(portal, "s1", "0");
			assertEquals("2D[1]sZ", fetch(portal, 1));
		}
		assertEquals(2, openStatements.get());
		channel.close();
		assertEquals(0, openStatements.get());
	}

	/** The limit applies to rows only, with or without parameters or a Describe. */
	@Test
	public void testRowLimitWithoutParameters() {
		insertItems(3);
		channel.writeInbound(new PgMessageDecoder.Parse("", "SELECT id FROM items ORDER BY id", new int[0]));
		bind("");
		assertEquals("12D[1]D[2]sZ", fetch("", 2));
		channel.writeInbound(new PgMessageDecoder.Parse("", "DELETE FROM items", new int[0]));
		bind("");
		assertEquals("12CZ", fetch("", 1));
		assertEquals("TCZ", simple("SELECT id FROM items"));
	}

	// ========== Session statements ==========

	/** Settings with no meaning here are accepted alike in both protocols, and return no rows. */
	@Test
	public void testSessionStatementsReturnNoRows() {
		parse("d1", "SELECT id FROM users");
		for (String sql : List.of("SET extra_float_digits = 3", "set application_name TO 'x'", " SET\nTIME ZONE 'UTC'", "DEALLOCATE d1")) {
			channel.writeInbound(new PgMessageDecoder.Parse("", sql, new int[0]));
			bind("");
			channel.writeInbound(new PgMessageDecoder.Describe((byte) 'P', ""));
			assertEquals("12nCZ", fetch("", 0), sql);
		}
		assertEquals("CZ", simple("SET extra_float_digits = 3"));
		String serializable = "SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL SERIALIZABLE";
		assertEquals("12E(0A000)Z", execute(serializable, new int[0]));
		assertEquals("E(0A000)Z", simple(serializable));
	}

	// ========== Connections ==========

	@Test
	public void testCancelRequestClosesItsConnection() {
		var cancel = new EmbeddedChannel(new PgProtocolHandler(() -> fail("a cancel request needs no database connection"), null));
		cancel.writeInbound(new PgMessageDecoder.CancelRequest(1, 2));
		assertFalse(cancel.isOpen());
		assertNull(cancel.readOutbound(), "PostgreSQL sends no answer to a cancel request");
		cancel.finishAndReleaseAll();
	}

	@Test
	public void testFailedDatabaseConnectionIsReported() {
		channel.finishAndReleaseAll();
		channel = new EmbeddedChannel(new PgProtocolHandler(() -> { throw new IllegalStateException("no database"); }, null));
		channel.writeInbound(new PgMessageDecoder.StartupMessage(3, 0, Map.of("user", "testuser", "database", dbName)));
		assertEquals("E(XX000)", responses());
		assertFalse(channel.isOpen());
	}

	/** Messages out of turn end the connection with the reason, and never open a second one. */
	@Test
	public void testMessagesOutOfTurn() {
		var connections = new AtomicInteger();
		for (boolean login : new boolean[] {false, true}) {
			channel.finishAndReleaseAll();
			channel = new EmbeddedChannel(new PgProtocolHandler(() -> {
				connections.incrementAndGet();
				return null;
			}, "secret"));
			channel.writeInbound(new PgMessageDecoder.StartupMessage(3, 0, Map.of("user", "testuser", "database", dbName)));
			if (login) channel.writeInbound(new PgMessageDecoder.PasswordMessage("secret"));
			responses();
			channel.writeInbound(login ? new PgMessageDecoder.PasswordMessage("secret") : new PgMessageDecoder.Query("SELECT 1"));
			assertEquals(login ? "E(08P01)" : "E(28000)", responses());
			assertFalse(channel.isOpen());
		}
		assertEquals(1, connections.get());
	}

	// ========== A table changed under a kept statement ==========

	@Test
	public void testPortalOutlivesReplacedStatementWithoutLeaking() {
		assertEquals("CZ", simple("BEGIN"));
		parse("s1", "SELECT name FROM users WHERE id = $1", PgType.INT8);
		for (int i = 0; i < 3; i++) bindPortal("old" + i, "s1", "2");
		channel.writeInbound(PgMessageDecoder.Flush.INSTANCE);
		assertEquals("222", responses());
		parse("s1", "SELECT email FROM users WHERE id = $1", PgType.INT8);
		for (int i = 0; i < 3; i++) {
			channel.writeInbound(new PgMessageDecoder.Describe((byte) 'P', "old" + i));
			channel.writeInbound(PgMessageDecoder.Flush.INSTANCE);
			assertEquals("T", responses());
			assertEquals(0, openStatements.get());
			channel.writeInbound(new PgMessageDecoder.Execute("old" + i, 0));
			channel.writeInbound(PgMessageDecoder.Sync.INSTANCE);
			assertEquals("D[Bob]CZ", responses());
			assertEquals(0, openStatements.get());
		}
		assertEquals("2D[bob@example.com]CZ", run("s1", "2"));
		bind("s1", "2");
		channel.writeInbound(new PgMessageDecoder.Close((byte) 'S', "s1"));
		channel.writeInbound(PgMessageDecoder.Flush.INSTANCE);
		assertEquals("23", responses());
		channel.writeInbound(new PgMessageDecoder.Execute("", 0));
		channel.writeInbound(PgMessageDecoder.Sync.INSTANCE);
		assertEquals("D[bob@example.com]CZ", responses());
		assertEquals(0, openStatements.get());
	}

	@Test
	public void testKeptStatementsFollowTransactions() {
		parse("read", "SELECT name FROM users WHERE id = $1", PgType.INT8);
		assertEquals("2D[Alice]CZ", run("read", "1"));
		channel.writeInbound(new PgMessageDecoder.Query("BEGIN"));
		assertEquals("CZ", responses());
		parse("write", "UPDATE users SET name = $1 WHERE id = $2", PgType.VARCHAR, PgType.INT8);
		assertEquals("2CZ", run("write", "changed", "1"));
		assertEquals("2D[changed]CZ", run("read", "1"));
		channel.writeInbound(new PgMessageDecoder.Query("COMMIT; BEGIN"));
		assertEquals("CCZ", responses());
		assertEquals("2CZ", run("write", "again", "1"));
		assertEquals("2D[again]CZ", run("read", "1"));
		channel.writeInbound(new PgMessageDecoder.Query("ROLLBACK"));
		assertEquals("CZ", responses());
		assertEquals("2D[changed]CZ", run("read", "1"));
	}

	@Test
	public void testDetachedPortalClosesStatementOnError() {
		assertEquals("CZ", simple("BEGIN"));
		parse("s1", "SELECT 10 / $1 FROM users WHERE id = 2", PgType.INT8);
		bind("s1", "0");
		channel.writeInbound(PgMessageDecoder.Flush.INSTANCE);
		assertEquals("2", responses());
		parse("s1", "SELECT name FROM users WHERE id = $1", PgType.INT8);
		channel.writeInbound(new PgMessageDecoder.Execute("", 0));
		channel.writeInbound(PgMessageDecoder.Sync.INSTANCE);
		assertEquals("E(22012)Z", responses());
		assertEquals(0, openStatements.get());
	}

	/** A kept statement whose table changed is prepared again, and runs on if its rows are described alike. */
	@Test
	public void testStatementPreparedAgainAfterTableChange() {
		parse("s1", "SELECT name FROM users WHERE id = $1", PgType.INT8);
		assertEquals("2D[Bob]CZ", run("s1", "2"));

		// The name column, now in another position
		recreateUsers(new String[] {"id", "email", "name"}, ConvexColumnType.varchar(100), ConvexColumnType.varchar(50));
		db.tables().insert("users", 2L, "robert@example.com", "Robert");
		assertEquals("2D[Robert]CZ", run("s1", "2"));
		assertEquals(2, prepares.get());
		assertEquals(1, openStatements.get(), "the old JDBC statement is closed");
	}

	/** Rows of another description fail with 0A000, as in PostgreSQL, until the statement is parsed again. */
	@Test
	public void testResultTypeChangedUntilParsedAgain() {
		parse("s1", "SELECT * FROM users WHERE id = $1", PgType.INT8);
		assertEquals("2D[2, Bob, bob@example.com]CZ", run("s1", "2"));

		recreateUsers(new String[] {"id", "age", "name", "email"},
			ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.varchar(50), ConvexColumnType.varchar(100));
		db.tables().insert("users", 2L, 42L, "Bob", "bob@example.com");
		assertEquals("2E(0A000 RevalidateCachedQuery)Z", run("s1", "2"));
		assertEquals("2E(0A000 RevalidateCachedQuery)Z", run("s1", "2"), "the statement keeps failing");
		assertEquals(1, openStatements.get(), "only the old JDBC statement stays open");

		parse("s1", "SELECT * FROM users WHERE id = $1", PgType.INT8);
		assertEquals("2D[2, 42, Bob, bob@example.com]CZ", run("s1", "2"));
		assertEquals(1, openStatements.get());
	}

	/** A join fails on its changed table before it sends any row, so it is prepared again cleanly. */
	@Test
	public void testJoinPreparedAgainAfterTableChange() {
		db.tables().insert("items", 2L, 2.5, true);
		parse("s1", "SELECT u.name, i.price FROM users u JOIN items i ON u.id = i.id WHERE i.price > $1", PgType.FLOAT8);
		assertEquals("2D[Bob, 2.5]CZ", run("s1", "0"));

		assertTrue(db.tables().dropTable("items"));
		db.tables().createTable("items", new String[]{"id", "active", "price"}, new ConvexColumnType[] {
			ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.of(ConvexType.BOOLEAN), ConvexColumnType.of(ConvexType.DOUBLE)});
		db.tables().insert("items", 1L, true, 1.5);
		db.tables().insert("items", 2L, false, 3.5);
		assertEquals("2D[Alice, 1.5]D[Bob, 3.5]CZ", run("s1", "0"));
		assertEquals(2, prepares.get());
	}

	/** A kept statement fails while its table is dropped, and works again once the table is back as it was. */
	@Test
	public void testStatementAfterTableDropped() {
		parse("s1", "SELECT name FROM users WHERE id = $1", PgType.INT8);
		assertEquals("2D[Bob]CZ", run("s1", "2"));

		assertTrue(db.tables().dropTable("users"));
		assertEquals("2E(42P01)Z", run("s1", "2"), "preparing the statement again finds no table");

		createUsers(new String[] {"id", "name", "email"}, ConvexColumnType.varchar(50), ConvexColumnType.varchar(100));
		db.tables().insert("users", 2L, "Robert", "robert@example.com");
		assertEquals("2D[Robert]CZ", run("s1", "2"));
		assertEquals(1, prepares.get(), "the table has the binding the kept statement was planned for");
	}

	// ========== Helpers ==========

	/** Drops the users table and creates it again with an integer id followed by the given columns. */
	private void recreateUsers(String[] columns, ConvexColumnType... types) {
		assertTrue(db.tables().dropTable("users"));
		createUsers(columns, types);
	}

	/** Creates the users table with an integer id followed by the given columns. */
	private void createUsers(String[] columns, ConvexColumnType... types) {
		ConvexColumnType[] all = new ConvexColumnType[types.length + 1];
		all[0] = ConvexColumnType.of(ConvexType.INTEGER);
		System.arraycopy(types, 0, all, 1, types.length);
		assertTrue(db.tables().createTable("users", columns, all));
	}

	/** Parses a statement, then syncs. */
	private void parse(String name, String sql, int... types) {
		channel.writeInbound(new PgMessageDecoder.Parse(name, sql, types));
		channel.writeInbound(PgMessageDecoder.Sync.INSTANCE);
		assertEquals("1Z", responses());
	}

	/** Inserts items with ids from 1 to the given count. */
	private void insertItems(int count) {
		for (long i = 1; i <= count; i++) db.tables().insert("items", i, 1.0, true);
	}

	/** Executes a portal with a row limit, then syncs. */
	private String fetch(String portal, int maxRows) {
		channel.writeInbound(new PgMessageDecoder.Execute(portal, maxRows));
		channel.writeInbound(PgMessageDecoder.Sync.INSTANCE);
		return responses();
	}

	/** Binds and executes a parsed statement with text parameters, then syncs. */
	private String run(String statement, String... values) {
		bind(statement, values);
		channel.writeInbound(new PgMessageDecoder.Execute("", 0));
		channel.writeInbound(PgMessageDecoder.Sync.INSTANCE);
		return responses();
	}

	/** Parses, binds and executes a query with one text parameter, then syncs. */
	private String query(String sql, int type, String value) {
		return execute(sql, new int[] {type}, value);
	}

	/** Parses, binds and executes a statement with text parameters, then syncs. */
	private String execute(String sql, int[] types, String... values) {
		channel.writeInbound(new PgMessageDecoder.Parse("", sql, types));
		bind("", values);
		channel.writeInbound(new PgMessageDecoder.Execute("", 0));
		channel.writeInbound(PgMessageDecoder.Sync.INSTANCE);
		return responses();
	}

	private void bind(String statement, String... values) {
		bindPortal("", statement, values);
	}

	private void bindPortal(String portal, String statement, String... values) {
		byte[][] bytes = new byte[values.length][];
		for (int i = 0; i < values.length; i++) {
			bytes[i] = values[i].getBytes(StandardCharsets.UTF_8);
		}
		channel.writeInbound(new PgMessageDecoder.Bind(portal, statement, new short[] {0}, bytes, new short[0]));
	}

	/** The value a text parameter of the given type binds to JDBC. */
	private static Object bound(int oid, String text) throws SQLException {
		Object[] value = new Object[1];
		java.sql.PreparedStatement statement = (java.sql.PreparedStatement) java.lang.reflect.Proxy.newProxyInstance(
			PgExtendedQueryTest.class.getClassLoader(), new Class<?>[] {java.sql.PreparedStatement.class},
			(proxy, method, args) -> {
				value[0] = args[1];
				return null;
			});
		PgProtocolHandler.bindTextParameter(statement, 1, text, oid);
		return value[0];
	}

	/** The connection, counting the statements prepared on it and keeping track of which are closed. */
	private java.sql.Connection tracked(java.sql.Connection connection) {
		return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
			PgExtendedQueryTest.class.getClassLoader(), new Class<?>[] {java.sql.Connection.class},
			(proxy, method, args) -> {
				Object result = invoke(connection, method, args);
				if (!method.getName().equals("prepareStatement")) return result;
				prepares.incrementAndGet();
				openStatements.incrementAndGet();
				java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
				return java.lang.reflect.Proxy.newProxyInstance(
					PgExtendedQueryTest.class.getClassLoader(), new Class<?>[] {java.sql.PreparedStatement.class},
					(p, m, a) -> {
						if (m.getName().equals("close") && closed.compareAndSet(false, true)) openStatements.decrementAndGet();
						return invoke(result, m, a);
					});
			});
	}

	private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
		try {
			return method.invoke(target, args);
		} catch (java.lang.reflect.InvocationTargetException e) {
			throw e.getCause();
		}
	}

	/** Reads and summarises everything the handler has written since the last call. */
	private String responses() {
		StringBuilder sb = new StringBuilder();
		Object msg;
		while ((msg = channel.readOutbound()) != null) {
			ByteBuf buf = (ByteBuf) msg;
			while (buf.isReadable()) {
				char type = (char) buf.readByte();
				byte[] body = new byte[buf.readInt() - 4];
				buf.readBytes(body);
				sb.append(type);
				if (type == 'D') sb.append(dataRow(body));
				if (type == 'E') {
					String routine = errorField(body, 'R');
					sb.append('(').append(errorField(body, 'C')).append((routine == null) ? "" : " " + routine).append(')');
				}
			}
			buf.release();
		}
		return sb.toString();
	}

	private static List<String> dataRow(byte[] body) {
		ByteBuffer buf = ByteBuffer.wrap(body);
		int count = buf.getShort();
		List<String> values = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			int length = buf.getInt();
			if (length < 0) {
				values.add(null);
			} else {
				byte[] value = new byte[length];
				buf.get(value);
				values.add(new String(value, StandardCharsets.UTF_8));
			}
		}
		return values;
	}

	/** A field of an ErrorResponse: a type byte and a null-terminated string per field. */
	private static String errorField(byte[] body, char field) {
		int i = 0;
		while (i < body.length && body[i] != 0) {
			char type = (char) body[i++];
			int end = i;
			while (body[end] != 0) end++;
			if (type == field) return new String(body, i, end - i, StandardCharsets.UTF_8);
			i = end + 1;
		}
		return null;
	}
}
