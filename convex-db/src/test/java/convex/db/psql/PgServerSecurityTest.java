package convex.db.psql;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.event.Level;

import convex.db.ConvexDB;
import convex.db.lattice.RowLWW;
import convex.testsupport.ExpectedLogs;

/**
 * Tests for PgServer bind-address defaults, authentication enforcement, and
 * safe CURRENT_DATABASE() quoting (#792).
 */
public class PgServerSecurityTest {

	private static final AtomicInteger DB_COUNTER = new AtomicInteger(0);

	private ConvexDB cdb;
	private String dbName;
	private PgServer server;

	@BeforeEach
	public void setUp() {
		dbName = "pgsec_" + DB_COUNTER.getAndIncrement();
		cdb = ConvexDB.create(RowLWW::merge);
		cdb.database(dbName);
		cdb.register(dbName);
	}

	@AfterEach
	public void tearDown() {
		assertAll("Stop server and unregister database",
			() -> { if (server != null) server.stop(); },
			() -> { if (cdb != null) cdb.unregister(dbName); });
	}

	private Connection connect(String database, String user, String password) throws SQLException {
		Properties props = new Properties();
		if (user != null) props.setProperty("user", user);
		if (password != null) props.setProperty("password", password);
		props.setProperty("sslmode", "disable");
		return DriverManager.getConnection(
			"jdbc:postgresql://127.0.0.1:" + server.getPort() + "/" + database, props);
	}

	private static String queryString(Connection conn, String sql) throws SQLException {
		try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
			assertTrue(rs.next());
			return rs.getString(1);
		}
	}

	@Test
	public void testDefaultBindIsLoopbackWithTrustAuth() throws Exception {
		server = PgServer.builder()
			.port(0)
			.database(dbName)
			.build();
		server.start();

		InetAddress bound = InetAddress.getByName(server.getBindAddress());
		assertTrue(bound.isLoopbackAddress(), "Default bind should be loopback, got: " + server.getBindAddress());

		try (Connection conn = connect(dbName, "dev", null)) {
			assertEquals("1", queryString(conn, "SELECT 1"));
		}
	}

	@Test
	public void testNonLoopbackRefusesTrustAuthByDefault() {
		assertThrows(IllegalStateException.class, () -> PgServer.builder()
			.bindAddress("0.0.0.0")
			.port(0)
			.database(dbName)
			.build());

		assertThrows(IllegalStateException.class, () -> PgServer.builder()
			.bindAddress("::")
			.port(0)
			.database(dbName)
			.build());
	}

	private void startExpectingPlaintextWarning() throws Exception {
		try (var logs=ExpectedLogs.onThreads(PgServer.class.getName(),Thread.currentThread()).open()) {
			server.start();
			assertEquals(1,logs.records().size());
			var warning=logs.records().getFirst();
			assertEquals(Level.WARN,warning.level());
			assertTrue(warning.format().contains("require TLS"),warning::format);
		}
	}

	@Test
	public void testNonLoopbackAllowedWithPassword() throws Exception {
		server = PgServer.builder()
			.bindAddress("0.0.0.0")
			.port(0)
			.database(dbName)
			.password("s3cret")
			.build();
		startExpectingPlaintextWarning();

		try (Connection conn = connect(dbName, "alice", "s3cret")) {
			assertEquals("1", queryString(conn, "SELECT 1"));
		}

		SQLException failure = assertThrows(SQLException.class,
			() -> connect(dbName, "alice", "wrong"));
		assertEquals("28P01", failure.getSQLState());
	}

	@Test
	public void testNonLoopbackAllowedWithExplicitTrustOptIn() throws Exception {
		server = PgServer.builder()
			.bindAddress("0.0.0.0")
			.port(0)
			.database(dbName)
			.allowTrustAuth(true)
			.build();
		server.start();

		try (Connection conn = connect(dbName, "anyone", null)) {
			assertEquals("1", queryString(conn, "SELECT 1"));
		}
	}

	@Test
	public void testInvalidBindAddressRejected() {
		assertThrows(IllegalArgumentException.class, () -> PgServer.builder().bindAddress(null));
		assertThrows(IllegalArgumentException.class, () -> PgServer.builder().bindAddress("   "));
	}

	@Test
	public void testUsernameAndPasswordChecked() throws Exception {
		server = PgServer.builder()
			.port(0)
			.database(dbName)
			.username("alice")
			.password("secret")
			.build();
		startExpectingPlaintextWarning();

		try (Connection conn = connect(dbName, "alice", "secret")) {
			assertEquals("1", queryString(conn, "SELECT 1"));
		}

		SQLException wrongUser = assertThrows(SQLException.class,
			() -> connect(dbName, "bob", "secret"));
		assertEquals("28P01", wrongUser.getSQLState());

		SQLException wrongPass = assertThrows(SQLException.class,
			() -> connect(dbName, "alice", "nope"));
		assertEquals("28P01", wrongPass.getSQLState());
	}

	@Test
	public void testUsernameCheckedOnLoopbackTrustAuth() throws Exception {
		server = PgServer.builder()
			.port(0)
			.database(dbName)
			.username("alice")
			.build();
		server.start();

		try (Connection conn = connect(dbName, "alice", null)) {
			assertEquals("1", queryString(conn, "SELECT 1"));
		}

		SQLException wrongUser = assertThrows(SQLException.class,
			() -> connect(dbName, "bob", null));
		assertEquals("28P01", wrongUser.getSQLState());
	}

	@Test
	public void testCurrentDatabaseQuotesQuotesAndDollarSigns() throws Exception {
		server = PgServer.builder()
			.port(0)
			.database(dbName)
			.build();
		server.start();

		String quotedName = "o'reilly";
		try (Connection conn = connect(quotedName, "dev", null)) {
			assertEquals(quotedName, queryString(conn, "SELECT CURRENT_DATABASE()"));
		}

		String dollarName = "db$1\\test";
		try (Connection conn = connect(dollarName, "dev", null)) {
			assertEquals(dollarName, queryString(conn, "SELECT CURRENT_DATABASE()"));
		}
	}

	@Test
	public void testConstantTimeEqualsAndSqlStringLiteral() {
		assertTrue(PgProtocolHandler.constantTimeEquals("abc", "abc"));
		assertTrue(PgProtocolHandler.constantTimeEquals("pässwörd", "pässwörd"));
		assertFalse(PgProtocolHandler.constantTimeEquals("abc", "abd"));
		assertFalse(PgProtocolHandler.constantTimeEquals("abc", "ab"));
		assertFalse(PgProtocolHandler.constantTimeEquals(null, "abc"));
		assertFalse(PgProtocolHandler.constantTimeEquals("abc", null));

		assertEquals("''", PgProtocolHandler.sqlStringLiteral(null));
		assertEquals("'convex'", PgProtocolHandler.sqlStringLiteral("convex"));
		assertEquals("'o''reilly'", PgProtocolHandler.sqlStringLiteral("o'reilly"));
		assertEquals("'a$1\\b'", PgProtocolHandler.sqlStringLiteral("a$1\\b"));
	}
}
