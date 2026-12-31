package convex.db.psql;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.apache.calcite.jdbc.CalciteConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.postgresql.PGConnection;

import convex.core.crypto.CertUtils;
import convex.core.crypto.TLS;
import convex.db.ConvexDB;
import convex.db.calcite.ConvexSchema;
import convex.db.calcite.EndlessView;
import convex.db.lattice.RowLWW;

/**
 * How the server runs queries: stopping them, sharing few threads among many clients, and
 * recovering from clients and queries that misbehave. Unless a test says otherwise its server
 * has a single query thread, so anything that failed to give that up would stop the test.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PgQueryExecutionTest {

	private static final AtomicInteger DATABASES = new AtomicInteger();
	private static final String ENDLESS = "SELECT * FROM e.endless WHERE id = -1";
	private final String database = "pgexec_" + DATABASES.getAndIncrement();
	private final EndlessView view = new EndlessView();
	private ConvexDB cdb;
	private PgServer server;

	@BeforeEach void open() throws Exception {
		cdb = ConvexDB.create(RowLWW::merge);
		cdb.database(database);
		cdb.register(database);
		start(builder());
		try (var c = connect(); var s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, label VARCHAR)");
			s.execute("INSERT INTO t VALUES (1, 'one')");
		}
	}

	@AfterEach void close() {
		server.stop();
		cdb.unregister(database);
	}

	private PgServer.Builder builder() {
		return PgServer.builder().port(0).queryThreads(1).connectionSupplier(() -> {
			try {
				Connection c = DriverManager.getConnection("jdbc:convex:database=" + database);
				c.unwrap(CalciteConnection.class).getRootSchema().add("E", new ConvexSchema(view, "E"));
				return c;
			} catch (SQLException e) {
				throw new IllegalStateException(e);
			}
		});
	}

	/** Replaces the server with one that has other settings. */
	private void start(PgServer.Builder builder) throws InterruptedException {
		if (server != null) server.stop();
		server = builder.build();
		server.start();
	}

	private Connection connect() throws SQLException {
		return DriverManager.getConnection("jdbc:postgresql://localhost:" + server.getPort() + "/" + database + "?user=test");
	}

	/** Runs a statement on another thread, returning once its scan has started. */
	private CompletableFuture<Void> startEndless(java.sql.Statement s, String sql) throws InterruptedException {
		var running = CompletableFuture.runAsync(() -> {
			try {
				s.execute(sql);
			} catch (SQLException e) {
				throw new CompletionException(e);
			}
		});
		view.awaitStart(running);
		return running;
	}

	private static String stateOf(CompletableFuture<Void> failed) {
		var failure = assertThrows(CompletionException.class, failed::join);
		return assertInstanceOf(SQLException.class, failure.getCause()).getSQLState();
	}

	private static long count(Connection c) throws SQLException {
		try (var s = c.createStatement(); var r = s.executeQuery("SELECT COUNT(*) FROM t")) {
			assertTrue(r.next());
			return r.getLong(1);
		}
	}

	private static String show(java.sql.Statement s) throws SQLException {
		try (var r = s.executeQuery("SHOW statement_timeout")) {
			assertTrue(r.next());
			return r.getString(1);
		}
	}

	@Test void aCancelRequestStopsAStatementAndKeepsItsConnection() throws Exception {
		start(builder().maxConnections(1)); // a cancel request needs no room of its own
		try (var c = connect(); var s = c.createStatement()) {
			for (String sql : new String[] {ENDLESS, "INSERT INTO t SELECT id + 100, label FROM e.endless"}) {
				var running = startEndless(s, sql);
				s.cancel();
				assertEquals("57014", stateOf(running), sql);
				assertEquals(1, count(c), sql);
			}

			c.setAutoCommit(false);
			s.execute("INSERT INTO t VALUES (2, 'two')");
			var running = startEndless(s, ENDLESS);
			s.cancel();
			assertEquals("57014", stateOf(running));
			assertEquals("25P02", assertThrows(SQLException.class, () -> count(c)).getSQLState());
			c.rollback();
			assertEquals(1, count(c));
		}
	}

	@Test void aCancelRequestNeedsTheSecretKey() throws Exception {
		try (var c = connect(); var s = c.createStatement()) {
			var running = startEndless(s, ENDLESS);
			try (var socket = new Socket("localhost", server.getPort())) {
				var out = new DataOutputStream(socket.getOutputStream());
				out.writeInt(16);
				out.writeInt(80877102);
				out.writeInt(c.unwrap(PGConnection.class).getBackendPID());
				out.writeInt(0);
				assertEquals(-1, socket.getInputStream().read(), "the server has dealt with the request");
			}
			assertFalse(running.isDone());
			assertEquals(0, view.stopped.availablePermits());
			s.cancel();
			assertEquals("57014", stateOf(running));
		}
	}

	@Test void aStatementTimeoutStopsAStatement() throws Exception {
		start(builder().statementTimeout(Duration.ofMinutes(1)));
		// Only endless statements run here: the short timeout would apply to any other, even the one ending it
		try (var c = connect(); var s = c.createStatement()) {
			s.execute("SET statement_timeout = '20ms'");
			for (String sql : new String[] {ENDLESS, "WITH RECURSIVE r(n) AS (VALUES (1) UNION ALL SELECT n + 1 FROM r) SELECT COUNT(*) FROM r"}) {
				assertEquals("57014", assertThrows(SQLException.class, () -> s.execute(sql)).getSQLState(), sql);
			}
		}
		try (var c = connect(); var s = c.createStatement()) {
			assertEquals("1min", show(s));
			s.execute("SET statement_timeout TO 0");
			assertEquals("0", show(s));
			assertEquals(1, count(c));
			s.execute("RESET statement_timeout");
			assertEquals("1min", show(s));
			assertEquals("22023", assertThrows(SQLException.class, () -> s.execute("SET statement_timeout = 'soon'")).getSQLState());
		}
	}

	@Test void timeoutCannotCommitPartOfARecursiveInsert() throws Exception {
		// Counts on another connection, as the short timeout applies to every statement on this one
		try (var c = connect(); var s = c.createStatement(); var other = connect()) {
			String insert = "INSERT INTO t WITH RECURSIVE r(n) AS "
					+ "(VALUES (2) UNION ALL SELECT n + 1 FROM r WHERE n < 100000) SELECT n, 'generated' FROM r";
			s.execute("SET statement_timeout = '20ms'");
			assertEquals("57014", assertThrows(SQLException.class, () -> s.executeUpdate(insert)).getSQLState());
			assertEquals(1, count(other));
		}
	}

	@Test void aDisconnectedClientStopsItsStatement() throws Exception {
		try (var other = connect()) {
			var c = connect();
			var running = startEndless(c.createStatement(), ENDLESS);
			c.abort(Runnable::run);
			view.stopped.acquire();
			assertThrows(CompletionException.class, running::join);
			assertEquals(1, count(other));
		}
	}

	/** An Error, such as running out of memory, ends its own connection and no other. */
	@Test void anErrorEndsOnlyItsOwnConnection() throws Exception {
		try (var other = connect(); var c = connect(); var s = c.createStatement()) {
			view.failure = new OutOfMemoryError("test");
			assertEquals("08006", assertThrows(SQLException.class, () -> s.execute(ENDLESS)).getSQLState());
			assertEquals(1, count(other));
		}
	}

	@Test void stoppingTheServerStopsItsStatements() throws Exception {
		try (var c = connect(); var s = c.createStatement()) {
			var running = startEndless(s, ENDLESS);
			server.stop();
			assertEquals(1, view.stopped.availablePermits(), "ended before stop() returned");
			assertThrows(CompletionException.class, running::join);
		}
	}

	@Test void connectionsAreLimited() throws Exception {
		start(builder().maxConnections(2));
		try (var kept = connect()) {
			var closed = connect();
			assertEquals("53300", assertThrows(SQLException.class, this::connect).getSQLState());
			closed.close();
			// The server frees the place soon after the client disconnects
			Connection next = null;
			while (next == null) {
				try {
					next = connect();
				} catch (SQLException e) {
					assertEquals("53300", e.getSQLState());
				}
			}
			assertEquals(1, count(next));
			next.close();
			assertEquals(1, count(kept));
		}
	}

	@Test void clientsShareTheThreads() throws Exception {
		var clients = new ArrayList<CompletableFuture<Void>>();
		for (int i = 0; i < 8; i++) {
			clients.add(CompletableFuture.runAsync(() -> {
				try (var c = connect()) {
					for (int q = 0; q < 10; q++) assertEquals(1, count(c));
				} catch (SQLException e) {
					throw new CompletionException(e);
				}
			}));
		}
		CompletableFuture.allOf(clients.toArray(CompletableFuture[]::new)).join();
	}

	@Test void aSlowClientGivesUpItsThread() throws Exception {
		checkSlowClient(null);
	}

	@Test void aSlowClientGivesUpItsThreadUnderTLS() throws Exception {
		var generator = KeyPairGenerator.getInstance("RSA");
		generator.initialize(2048);
		var key = generator.generateKeyPair();
		var certificate = CertUtils.selfSign(key, "CN=localhost");
		start(builder().allowPlaintext(true).sslContext(TLS.serverContext(key.getPrivate(), certificate)));
		var identities = KeyStore.getInstance(KeyStore.getDefaultType());
		identities.load(null, null);
		identities.setCertificateEntry("server", certificate);
		var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
		trust.init(identities);
		var client = SSLContext.getInstance("TLS");
		client.init(null, trust.getTrustManagers(), null);
		checkSlowClient(client);
	}

	/** A client that reads nothing holds up neither other clients nor, once it reads, itself. */
	private void checkSlowClient(SSLContext tls) throws Exception {
		int length = 1 << 20, rows = 32;
		try (var c = connect(); var s = c.prepareStatement("INSERT INTO t VALUES (?, ?)")) {
			s.setInt(1, 2);
			s.setString(2, "x".repeat(length));
			s.execute();
		}
		view.rows = rows;
		try (var slow = new RawClient(tls); var other = connect()) {
			slow.query("SELECT t.label, e.id FROM t JOIN e.endless e ON e.id > t.id - 2 WHERE t.id = 2");
			view.started.acquire();
			assertEquals(2, count(other));
			int received = 0;
			for (byte[] row = slow.next('D'); row != null; row = slow.next('D')) {
				assertTrue(row.length > length);
				received++;
			}
			assertEquals(rows, received);
			slow.query("SELECT id FROM t");
			assertNotNull(slow.next('D'));
		}
	}

	/** Far more messages than the server queues, sent without waiting for any answer. */
	@Test void pipelinedMessagesAreAnsweredInOrder() throws Exception {
		int queries = 1000;
		try (var client = new RawClient(null)) {
			for (int i = 0; i < queries; i++) client.query("SELECT " + i + " FROM t");
			for (int i = 0; i < queries; i++) {
				byte[] row = client.next('D');
				assertNotNull(row);
				String value = Integer.toString(i);
				assertEquals(value, new String(row, 6, row.length - 6, StandardCharsets.UTF_8));
				assertNull(client.next('D'));
			}
		}
	}

	/** A client that decides when it reads, with little room for what it has not read. */
	private final class RawClient implements AutoCloseable {
		private Socket socket = new Socket();
		private final DataInputStream in;
		private final ByteArrayOutputStream unsent = new ByteArrayOutputStream();

		RawClient(SSLContext tls) throws IOException {
			socket.setReceiveBufferSize(16 * 1024);
			socket.connect(new InetSocketAddress("localhost", server.getPort()));
			if (tls != null) {
				var request = new DataOutputStream(socket.getOutputStream());
				request.writeInt(8);
				request.writeInt(80877103);
				assertEquals('S', socket.getInputStream().read());
				socket = tls.getSocketFactory().createSocket(socket, "localhost", server.getPort(), true);
			}
			in = new DataInputStream(new java.io.BufferedInputStream(socket.getInputStream()));
			var out = new DataOutputStream(unsent);
			byte[] params = "user\0test\0\0".getBytes(StandardCharsets.UTF_8);
			out.writeInt(8 + params.length);
			out.writeInt(196608);
			out.write(params);
			assertNull(next('D'));
		}

		void query(String sql) throws IOException {
			var out = new DataOutputStream(unsent);
			byte[] text = (sql + "\0").getBytes(StandardCharsets.UTF_8);
			out.writeByte('Q');
			out.writeInt(4 + text.length);
			out.write(text);
			unsent.writeTo(socket.getOutputStream());
			unsent.reset();
		}

		/** The body of the next message of a type, or null if the server is ready for a query first. */
		byte[] next(char type) throws IOException {
			unsent.writeTo(socket.getOutputStream());
			unsent.reset();
			while (true) {
				char got = (char) in.readByte();
				byte[] body = new byte[in.readInt() - 4];
				in.readFully(body);
				if (got == type) return body;
				if (got == 'Z') return null;
				assertNotEquals('E', got, () -> new String(body, StandardCharsets.UTF_8));
			}
		}

		@Override public void close() throws IOException { socket.close(); }
	}
}
