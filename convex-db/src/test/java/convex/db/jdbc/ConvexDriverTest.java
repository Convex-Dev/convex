package convex.db.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Blobs;
import convex.core.data.Ref;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.MissingDataException;
import convex.db.ConvexDB;
import convex.db.calcite.ConvexType;
import convex.db.lattice.RowLWW;
import convex.etch.EtchStore;
import convex.node.NodeServer;

/**
 * Tests for the ConvexDriver URL formats and connection model.
 */
public class ConvexDriverTest {

	private final Set<String> ownedInstances=new HashSet<>();

	@Test
	void standardConnectionsReportTheirActualSnapshotAndRejectSerializable() throws SQLException {
		var db = ConvexDB.create(RowLWW::merge).database("TEST");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement();
				var reader = ConvexDriver.connect(db.readOnly())) {
			var metadata = c.getMetaData();
			assertTrue(c.getAutoCommit());
			assertTrue(metadata.supportsTransactions());
			assertTrue(metadata.supportsDataDefinitionAndDataManipulationTransactions());
			assertFalse(metadata.supportsDataManipulationTransactionsOnly());
			assertFalse(metadata.dataDefinitionCausesTransactionCommit());
			assertEquals(Connection.TRANSACTION_REPEATABLE_READ, metadata.getDefaultTransactionIsolation());
			assertEquals(Connection.TRANSACTION_REPEATABLE_READ, reader.getTransactionIsolation());
			assertTrue(metadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ));
			assertFalse(metadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_SERIALIZABLE));
			c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
			assertEquals("0A000", assertThrows(SQLException.class, () ->
				c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE)).getSQLState());
			assertEquals(Connection.TRANSACTION_REPEATABLE_READ, c.getTransactionIsolation());

			c.setAutoCommit(false);
			assertFalse(c.getAutoCommit());
			s.execute("CREATE TABLE t (id INTEGER)");
			s.executeUpdate("INSERT INTO t VALUES (1)");
			assertFalse(db.tables().tableExists("T"));
			c.rollback();
			assertFalse(db.tables().tableExists("T"));
			c.setAutoCommit(true);
			assertTrue(c.getAutoCommit());
		}
	}

	@Test
	void readersSeeCompleteKeyMovesOnTheirOwnSnapshots() throws SQLException {
		var db = ConvexDB.create(RowLWW::merge).database("TEST");
		try (var writer = ConvexDriver.connect(db); var s = writer.createStatement();
				var live = ConvexDriver.connect(db.readOnly());
				var reader = ConvexDriver.connect(db.readOnly())) {
			s.execute("CREATE TABLE t (id INTEGER)");
			s.executeUpdate("INSERT INTO t VALUES (1), (2)");
			String query = "SELECT id FROM t ORDER BY id";
			try (var current = live.prepareStatement(query); var snapshot = reader.prepareStatement(query)) {
				reader.setAutoCommit(false);
				writer.setAutoCommit(false);
				assertEquals(2, s.executeUpdate("UPDATE t SET id = id + 10"));
				assertKeys(current, 1, 2);
				assertKeys(snapshot, 1, 2);
				writer.commit();
				assertKeys(current, 11, 12);
				assertKeys(snapshot, 1, 2);
				reader.commit();
				assertKeys(snapshot, 11, 12);
			}
		}
	}

	private static void assertKeys(java.sql.PreparedStatement statement, int... keys) throws SQLException {
		try (var rows = statement.executeQuery()) {
			for (int key : keys) {
				assertTrue(rows.next());
				assertEquals(key, rows.getInt(1));
			}
			assertFalse(rows.next());
		}
	}

	@Test
	void applicationViewReportsNoJdbcTransactionControl() throws SQLException {
		var db = ConvexDB.create(RowLWW::merge).database("TEST");
		try (var c = ConvexDriver.connectView("APP", db.tables())) {
			var metadata = c.getMetaData();
			assertTrue(c.getAutoCommit());
			assertFalse(metadata.supportsTransactions());
			assertFalse(metadata.supportsDataManipulationTransactionsOnly());
			assertFalse(metadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ));
			assertEquals(Connection.TRANSACTION_NONE, metadata.getDefaultTransactionIsolation());
			assertEquals(Connection.TRANSACTION_NONE, c.getTransactionIsolation());
			assertEquals("0A000", assertThrows(SQLException.class, () ->
				c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)).getSQLState());
			assertEquals("0A000", assertThrows(SQLException.class, () -> c.setAutoCommit(false)).getSQLState());
			assertTrue(c.getAutoCommit());
		}
	}

	@AfterEach
	public void tearDown() {
		List<Executable> cleanup=new ArrayList<>();
		for (String key:ownedInstances) cleanup.add(() -> {
			var instance=ConvexDriver.instances.remove(key);
			if (instance!=null) instance.close();
		});
		assertAll("Close this test's managed databases",cleanup);
	}

	private Connection connect(String url) throws SQLException {
		return connect(url,new Properties());
	}

	private Connection connect(String url,Properties properties) throws SQLException {
		Connection connection=DriverManager.getConnection(url,properties);
		var parsed=new ConvexDriver().parseURL(url,properties);
		if (parsed.mode==ConvexDriver.ParsedURL.Mode.MEM) {
			ownedInstances.add("mem:"+parsed.identifier);
		} else if (parsed.mode==ConvexDriver.ParsedURL.Mode.FILE) {
			File file=new File(parsed.identifier);
			String path;
			try { path=file.getCanonicalPath(); }
			catch (IOException e) { path=file.getAbsolutePath(); }
			ownedInstances.add("file:"+path);
		}
		return connection;
	}

	// ========== URL Parsing ==========

	@Test
	public void testParseMemExplicit() throws Exception {
		ConvexDriver driver = new ConvexDriver();
		var parsed = driver.parseURL("jdbc:convex:mem:mydb", new java.util.Properties());
		assertEquals(ConvexDriver.ParsedURL.Mode.MEM, parsed.mode);
		assertEquals("mydb", parsed.identifier);
		assertEquals("mydb", parsed.database);
	}

	@Test
	public void testParseMemShorthand() throws Exception {
		ConvexDriver driver = new ConvexDriver();
		var parsed = driver.parseURL("jdbc:convex:mydb", new java.util.Properties());
		assertEquals(ConvexDriver.ParsedURL.Mode.MEM, parsed.mode);
		assertEquals("mydb", parsed.identifier);
		assertEquals("mydb", parsed.database);
	}

	@Test
	public void testParseFile() throws Exception {
		ConvexDriver driver = new ConvexDriver();
		var parsed = driver.parseURL("jdbc:convex:file:/data/mydb.etch", new java.util.Properties());
		assertEquals(ConvexDriver.ParsedURL.Mode.FILE, parsed.mode);
		assertEquals("/data/mydb.etch", parsed.identifier);
		assertEquals("mydb", parsed.database); // stem of filename
	}

	@Test
	public void testParseFileWithDatabaseParam() throws Exception {
		ConvexDriver driver = new ConvexDriver();
		var parsed = driver.parseURL("jdbc:convex:file:/data/store.etch;database=market", new java.util.Properties());
		assertEquals(ConvexDriver.ParsedURL.Mode.FILE, parsed.mode);
		assertEquals("/data/store.etch", parsed.identifier);
		assertEquals("market", parsed.database);
	}

	@Test
	public void testParseLegacy() throws Exception {
		ConvexDriver driver = new ConvexDriver();
		var parsed = driver.parseURL("jdbc:convex:database=mydb", new java.util.Properties());
		assertEquals(ConvexDriver.ParsedURL.Mode.LEGACY, parsed.mode);
		assertEquals("mydb", parsed.identifier);
		assertEquals("mydb", parsed.database);
	}

	// ========== Connection Parameters ==========

	/** Set once a class that a caller named is initialised. */
	static final AtomicBoolean CANARY_LOADED = new AtomicBoolean();

	/** A class callers name in the tests below; initialising it sets {@link #CANARY_LOADED}. */
	public static class Canary {
		static {
			CANARY_LOADED.set(true);
		}
	}

	private static final String CANARY = Canary.class.getName();

	/** A URL carries only the driver's own parameters, so nothing in it can name a class. */
	@Test
	public void testUrlRefusesOtherParameters() {
		for (String param : new String[] {"schemaFactory=" + CANARY, "parserFactory=" + CANARY,
				"model=" + CANARY, "lex=JAVA", "database", "caseSensitive=maybe"}) {
			assertThrows(SQLException.class, () -> connect("jdbc:convex:params_test;" + param), param);
		}
		assertFalse(CANARY_LOADED.get());
	}

	/** Only the driver's own connection properties are read: the rest never reach Calcite. */
	@Test
	public void testOtherPropertiesIgnored() throws Exception {
		Properties props = new Properties();
		props.setProperty("schemaFactory", CANARY);
		props.setProperty("parserFactory", "org.apache.calcite.sql.parser.impl.SqlParserImpl#FACTORY");
		props.setProperty("database", "props_db");
		try (Connection conn = connect("jdbc:convex:mem:props_test", props);
				Statement stmt = conn.createStatement()) {
			assertEquals("props_db", conn.getSchema());
			// Parsed by the driver's own DDL parser, not the one the properties named
			stmt.executeUpdate("CREATE TABLE t (id INTEGER)");
		}
		assertFalse(CANARY_LOADED.get());
	}

	/**
	 * Identifier case is the database's setting, not the connection's: a URL connection
	 * follows the standard, and a URL cannot choose otherwise.
	 */
	@Test
	public void testIdentifiersFollowTheDatabase() throws Exception {
		try (Connection conn = connect("jdbc:convex:case_test");
				Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("CREATE TABLE t (id INTEGER)");
			assertFalse(stmt.executeQuery("SELECT * FROM \"T\"").next());
			assertThrows(SQLException.class, () -> stmt.executeQuery("SELECT * FROM \"t\""));
		}
		assertThrows(SQLException.class, () -> connect("jdbc:convex:case_test;caseSensitive=false"));
	}

	/**
	 * SQL cannot name a class either: DDL other than for tables is refused, and type
	 * and function names resolve only within the schema.
	 */
	@Test
	public void testSqlCannotNameClasses() throws Exception {
		try (Connection conn = connect("jdbc:convex:ddl_test");
				Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("CREATE TABLE t (id INTEGER)");
			for (String sql : new String[] {"CREATE FUNCTION f AS '" + CANARY + "'",
					"CREATE FOREIGN SCHEMA s LIBRARY '" + CANARY + "'",
					"CREATE TABLE u (id INTEGER, x \"" + CANARY + "\")",
					"SELECT CAST(id AS \"" + CANARY + "\") FROM t",
					"SELECT \"" + CANARY + "\"(id) FROM t"}) {
				assertThrows(SQLException.class, () -> stmt.execute(sql), sql);
			}
		}
		assertFalse(CANARY_LOADED.get());
	}

	// ========== In-Memory Connections ==========

	@Test
	public void testMemConnection() throws Exception {
		try (Connection conn = connect("jdbc:convex:mem:driver_test")) {
			assertNotNull(conn);
			try (Statement stmt = conn.createStatement()) {
				stmt.executeUpdate("CREATE TABLE t (id INTEGER, name VARCHAR)");
				stmt.executeUpdate("INSERT INTO t VALUES (1, 'Alice')");
				ResultSet rs = stmt.executeQuery("SELECT name FROM t WHERE id = 1");
				assertTrue(rs.next());
				assertEquals("Alice", rs.getString(1));
			}
		}
	}

	@Test
	public void testMemShorthandConnection() throws Exception {
		try (Connection conn = connect("jdbc:convex:shorthand_test")) {
			assertNotNull(conn);
			try (Statement stmt = conn.createStatement()) {
				stmt.executeUpdate("CREATE TABLE t (id INTEGER, val VARCHAR)");
				stmt.executeUpdate("INSERT INTO t VALUES (1, 'hello')");
				ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM t");
				assertTrue(rs.next());
				assertEquals(1, rs.getLong(1));
			}
		}
	}

	@Test
	public void testMemSharedAcrossConnections() throws Exception {
		// First connection creates table and inserts
		try (Connection conn1 = connect("jdbc:convex:mem:shared_test")) {
			try (Statement stmt = conn1.createStatement()) {
				stmt.executeUpdate("CREATE TABLE t (id INTEGER, name VARCHAR)");
				stmt.executeUpdate("INSERT INTO t VALUES (1, 'Alice')");
			}
		}

		// Second connection to same name sees the data
		try (Connection conn2 = connect("jdbc:convex:mem:shared_test")) {
			try (Statement stmt = conn2.createStatement()) {
				ResultSet rs = stmt.executeQuery("SELECT name FROM t WHERE id = 1");
				assertTrue(rs.next());
				assertEquals("Alice", rs.getString(1));
			}
		}
	}

	/** Regression for #645: generated DML must retain its connection instance. */
	@Test
	public void testDmlIsolationAcrossManagedInstances() throws Exception {
		String a="jdbc:convex:mem:isolation_a";
		String b="jdbc:convex:mem:isolation_b";

		executeUpdate(a,"CREATE TABLE t (id INTEGER, name VARCHAR)");
		assertEquals(1,executeUpdate(a,"INSERT INTO t VALUES (1, 'FromA')"));
		executeUpdate(b,"CREATE TABLE t (id INTEGER, name VARCHAR)");
		assertEquals(1,executeUpdate(b,"INSERT INTO t VALUES (1, 'FromB')"));

		assertEquals(List.of("FromA"),queryStrings(a,"SELECT name FROM t"));
		assertEquals(List.of("FromB"),queryStrings(b,"SELECT name FROM t"));

		assertEquals(1,executeUpdate(b,"UPDATE t SET name = 'UpdatedB' WHERE id = 1"));
		assertEquals(List.of("FromA"),queryStrings(a,"SELECT name FROM t"));
		assertEquals(List.of("UpdatedB"),queryStrings(b,"SELECT name FROM t"));

		assertEquals(1,executeUpdate(b,"DELETE FROM t WHERE id = 1"));
		assertEquals(List.of("FromA"),queryStrings(a,"SELECT name FROM t"));
		assertTrue(queryStrings(b,"SELECT name FROM t").isEmpty());
	}

	/** Regression for #646: Calcite represents a one-column row as a scalar. */
	@Test
	public void testSingleColumnDml() throws Exception {
		String url="jdbc:convex:mem:single_column";
		executeUpdate(url,"CREATE TABLE s (k VARCHAR)");

		assertEquals(1,executeUpdate(url,"INSERT INTO s VALUES ('x')"));
		assertEquals(List.of("x"),queryStrings(url,"SELECT k FROM s"));

		assertEquals(1,executeUpdate(url,"UPDATE s SET k = 'y' WHERE k = 'x'"));
		assertEquals(List.of("y"),queryStrings(url,"SELECT k FROM s"));

		assertEquals(1,executeUpdate(url,"DELETE FROM s WHERE k = 'y'"));
		assertTrue(queryStrings(url,"SELECT k FROM s").isEmpty());
	}

	private int executeUpdate(String url, String sql) throws Exception {
		try (Connection connection=connect(url);
				Statement statement=connection.createStatement()) {
			return statement.executeUpdate(sql);
		}
	}

	private List<String> queryStrings(String url, String sql) throws Exception {
		ArrayList<String> result=new ArrayList<>();
		try (Connection connection=connect(url);
				Statement statement=connection.createStatement();
				ResultSet rs=statement.executeQuery(sql)) {
			while (rs.next()) result.add(rs.getString(1));
		}
		return result;
	}

	// ========== File-Backed Connections ==========

	@Test
	public void testFileConnection() throws Exception {
		File tempFile = File.createTempFile("convex-driver-test", ".etch");
		tempFile.delete(); // EtchStore.create will create it
		tempFile.deleteOnExit();

		String url = "jdbc:convex:file:" + tempFile.getAbsolutePath().replace('\\', '/');

		try (Connection conn = connect(url)) {
			assertNotNull(conn);
			try (Statement stmt = conn.createStatement()) {
				stmt.executeUpdate("CREATE TABLE t (id INTEGER, name VARCHAR)");
				stmt.executeUpdate("INSERT INTO t VALUES (1, 'Bob')");
				ResultSet rs = stmt.executeQuery("SELECT name FROM t WHERE id = 1");
				assertTrue(rs.next());
				assertEquals("Bob", rs.getString(1));
			}
		}

		assertTrue(tempFile.exists(), "Etch file should exist after connection");

		// Closing the connection saves auto-committed statements to the store root
		ConvexDriver.ManagedInstance inst = ConvexDriver.instances.get("file:" + tempFile.getCanonicalPath());
		assertEquals(inst.server.getHost().cursor().get(), inst.store.getRootData());

		// Data survives closing and reopening the store
		ConvexDriver.instances.remove("file:"+tempFile.getCanonicalPath()).close();
		try (Connection conn = connect(url);
				Statement stmt = conn.createStatement()) {
			ResultSet rs = stmt.executeQuery("SELECT name FROM t WHERE id = 1");
			assertTrue(rs.next());
			assertEquals("Bob", rs.getString(1));
		}
	}

	/** A file database that fails to open is refused as an SQLException and leaves the file unlocked. */
	@Test
	public void testFailedFileOpenReleasesStore() throws Exception {
		File tempFile = File.createTempFile("convex-driver-failed-open", ".etch");
		tempFile.delete();
		tempFile.deleteOnExit();
		// A root stored without the cell it refers to: the store opens and locks its
		// file, then the node cannot save the root it starts from
		try (EtchStore broken = EtchStore.create(tempFile)) {
			AVector<ACell> root = Vectors.of(Blobs.createRandom(new Random(1), 1000));
			broken.storeTopRef(root.getRef(), Ref.STORED, null);
			broken.getEtch().setRootHash(root.getHash());
		}
		String url = "jdbc:convex:file:" + tempFile.getAbsolutePath().replace('\\', '/');

		SQLException first = assertThrows(SQLException.class, () -> connect(url));
		assertTrue(first.getCause() instanceof MissingDataException, String.valueOf(first.getCause()));
		// Refused the same way again, not by the lock the first attempt left behind
		SQLException second = assertThrows(SQLException.class, () -> connect(url));
		assertTrue(second.getCause() instanceof MissingDataException, String.valueOf(second.getCause()));
		assertFalse(ConvexDriver.instances.containsKey("file:" + tempFile.getCanonicalPath()));

		EtchStore reopened = EtchStore.create(tempFile);
		reopened.close();
	}

	@Test
	public void testFileCommitSaves() throws Exception {
		File tempFile = File.createTempFile("convex-driver-commit", ".etch");
		tempFile.delete();
		tempFile.deleteOnExit();
		String url = "jdbc:convex:file:" + tempFile.getAbsolutePath().replace('\\', '/');

		try (Connection conn = connect(url)) {
			try (Statement stmt = conn.createStatement()) {
				stmt.executeUpdate("CREATE TABLE t (id INTEGER, name VARCHAR)");
			}
			conn.setAutoCommit(false);
			try (Statement stmt = conn.createStatement()) {
				stmt.executeUpdate("INSERT INTO t VALUES (2, 'Eve')");
			}
			conn.commit();

			// Committed state is saved while the connection stays open
			ConvexDriver.ManagedInstance inst = ConvexDriver.instances.get("file:" + tempFile.getCanonicalPath());
			assertEquals(inst.server.getHost().cursor().get(), inst.store.getRootData());
		}
	}

	@Test
	public void readOnlyCommitAndCloseDoNotCheckpointOtherWriters() throws Exception {
		File file = File.createTempFile("convex-read-only", ".etch");
		file.deleteOnExit();
		String url = "jdbc:convex:file:" + file.getAbsolutePath().replace('\\', '/');
		try (Connection writer = connect(url); Statement write = writer.createStatement()) {
			write.execute("CREATE TABLE t (id INTEGER)");
			writer.commit();
			var instance = ConvexDriver.instances.get("file:" + file.getCanonicalPath());
			var saved = instance.store.getRootData();
			write.execute("INSERT INTO t VALUES (1)");
			try (Connection reader = connect(url); Statement read = reader.createStatement()) {
				reader.setReadOnly(true);
				reader.setAutoCommit(false);
				try (ResultSet rows = read.executeQuery("SELECT COUNT(*) FROM t")) {
					assertTrue(rows.next()); assertEquals(1, rows.getLong(1));
				}
				reader.commit();
				reader.setAutoCommit(true);
				assertEquals(saved, instance.store.getRootData());
			}
			assertEquals(saved, instance.store.getRootData());
			writer.commit();
			assertFalse(saved.equals(instance.store.getRootData()));
		}
	}

	@Test
	public void switchingToReadOnlyKeepsEarlierWritesDurableOnClose() throws Exception {
		File file = File.createTempFile("convex-read-only-save", ".etch");
		file.deleteOnExit();
		String url = "jdbc:convex:file:" + file.getAbsolutePath().replace('\\', '/');
		try (Connection c = connect(url); Statement s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER)");
			s.execute("INSERT INTO t VALUES (1)");
			c.setReadOnly(true);
		}
		var instance = ConvexDriver.instances.get("file:" + file.getCanonicalPath());
		assertEquals(instance.cdb.value(), instance.store.getRootData());
	}

	// ========== Direct API ==========

	@Test
	public void testDirectGetConnection() throws Exception {
		ConvexDB cdb = ConvexDB.create(RowLWW::merge);
		IdentifierPolicy.LOWER.applyTo(cdb.database("direct_test"));
		cdb.database("direct_test").tables().createTable("t",
				new String[]{"id", "name"},
				new ConvexType[]{ConvexType.INTEGER, ConvexType.VARCHAR});

		try (Connection conn = cdb.getConnection("direct_test")) {
			assertNotNull(conn);
			try (Statement stmt = conn.createStatement()) {
				stmt.executeUpdate("INSERT INTO t VALUES (1, 'Charlie')");
				ResultSet rs = stmt.executeQuery("SELECT name FROM t WHERE id = 1");
				assertTrue(rs.next());
				assertEquals("Charlie", rs.getString(1));
			}
		}
	}

	/** A direct connection leaves the driver's in-memory database of the same name in place (#789). */
	@Test
	public void testDirectConnectionLeavesDriverDatabase() throws Exception {
		try (Connection conn = connect("jdbc:convex:direct_shared");
				Statement stmt = conn.createStatement()) {
			stmt.executeUpdate("CREATE TABLE driver_t (id INTEGER)");
		}

		ConvexDB cdb = ConvexDB.create(RowLWW::merge);
		cdb.database("direct_shared").tables().createTable("APP_T", new String[]{"ID"});
		try (Connection conn = cdb.getConnection("direct_shared")) {
			assertEquals(List.of("APP_T"), tableNames(conn));
		}
		try (Connection conn = connect("jdbc:convex:direct_shared")) {
			assertEquals(List.of("DRIVER_T"), tableNames(conn), "the URL still reaches the driver's database");
		}
	}

	/** A direct connection's database name is never read as a URL (#789). */
	@Test
	public void testDirectConnectionTakesAnyName() throws Exception {
		ConvexDB cdb = ConvexDB.create(RowLWW::merge);
		for (String name : new String[] {"direct;b", "file:direct_any.etch", "database=direct_any", "direct=any"}) {
			cdb.database(name).tables().createTable("T", new String[]{"ID", "V"},
					new ConvexType[]{ConvexType.INTEGER, ConvexType.VARCHAR});
			try (Connection conn = cdb.getConnection(name); Statement stmt = conn.createStatement()) {
				stmt.executeUpdate("INSERT INTO t VALUES (1, 'one')");
			}
			assertEquals(Vectors.of(1L, "one"), cdb.database(name).tables().selectByKey("T", CVMLong.create(1)), name);
		}
	}

	// ========== Legacy Format ==========

	@Test
	public void testLegacyFormatWithRegistry() throws Exception {
		ConvexDB cdb = ConvexDB.create(RowLWW::merge);
		IdentifierPolicy.LOWER.applyTo(cdb.database("legacy_test"));
		cdb.database("legacy_test").tables().createTable("t",
				new String[]{"id", "name"},
				new ConvexType[]{ConvexType.INTEGER, ConvexType.VARCHAR});
		cdb.register("legacy_test");

		try (Connection conn = connect("jdbc:convex:database=legacy_test")) {
			assertNotNull(conn);
			try (Statement stmt = conn.createStatement()) {
				stmt.executeUpdate("INSERT INTO t VALUES (1, 'Legacy')");
				ResultSet rs = stmt.executeQuery("SELECT name FROM t WHERE id = 1");
				assertTrue(rs.next());
				assertEquals("Legacy", rs.getString(1));
			}
		} finally {
			cdb.unregister("legacy_test");
		}
	}

	// ========== Helpers ==========

	private static List<String> tableNames(Connection conn) throws Exception {
		List<String> names = new ArrayList<>();
		try (ResultSet rs = conn.getMetaData().getTables(null, null, "%", new String[]{"TABLE"})) {
			while (rs.next()) names.add(rs.getString("TABLE_NAME"));
		}
		return names;
	}
}
