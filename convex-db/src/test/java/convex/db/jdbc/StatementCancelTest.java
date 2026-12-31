package convex.db.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.calcite.DataContext;
import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.linq4j.QueryProvider;
import org.apache.calcite.schema.SchemaPlus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import convex.db.ConvexDB;
import convex.db.calcite.ConvexSchema;
import convex.db.calcite.DatabaseWriter;
import convex.db.calcite.EndlessView;
import convex.db.lattice.RowLWW;

/** Stopping a running statement: JDBC's cancel, its query timeout and a connection's cancel flag. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StatementCancelTest {

	private static final AtomicInteger DATABASES = new AtomicInteger();
	private final String database = "statement_cancel_" + DATABASES.getAndIncrement();
	private final EndlessView view = new EndlessView();
	private ConvexDB cdb;
	private Connection connection;

	@BeforeEach void open() throws SQLException {
		cdb = ConvexDB.create(RowLWW::merge);
		cdb.database(database);
		cdb.register(database);
		connection = DriverManager.getConnection("jdbc:convex:database=" + database);
		connection.unwrap(CalciteConnection.class).getRootSchema().add("E", new ConvexSchema(view, "E"));
		try (var s = connection.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, label VARCHAR)");
			for (int i = 1; i <= 3; i++) s.execute("INSERT INTO t VALUES (" + i + ", 'row')");
		}
	}

	@AfterEach void close() throws SQLException {
		connection.close();
		cdb.unregister(database);
	}

	/** Runs work on another thread, stops it once its scan has started, and returns the failure. */
	private SQLException stopped(Executable work, Executable stop) throws Throwable {
		var running = CompletableFuture.runAsync(() -> {
			try {
				work.execute();
			} catch (Throwable e) {
				throw new CompletionException(e);
			}
		});
		view.awaitStart(running);
		stop.execute();
		var failure = assertThrows(CompletionException.class, running::join);
		assertEquals("57014", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
		return (SQLException) failure.getCause();
	}

	private static final List<String> STATEMENTS = List.of(
		"SELECT * FROM e.endless",
		"SELECT * FROM e.endless WHERE id = -1",
		"SELECT * FROM e.endless WHERE id < 0 ORDER BY label",
		"SELECT label, SUM(id) FROM e.endless GROUP BY label",
		"SELECT t.id FROM t JOIN e.endless e ON t.id = e.id",
		"SELECT t.id FROM t JOIN e.endless e ON t.id > e.id + 5",
		"SELECT t.id FROM t LEFT JOIN e.endless e ON UPPER(t.label) = INITCAP(e.label)",
		"SELECT id FROM t WHERE EXISTS (SELECT 1 FROM e.endless e WHERE e.id = -t.id)",
		"SELECT id FROM t WHERE id NOT IN (SELECT id FROM e.endless)",
		"SELECT INITCAP(label) FROM e.endless",
		"INSERT INTO t SELECT id + 100, label FROM e.endless",
		"UPDATE t SET label = 'x' WHERE id IN (SELECT id FROM e.endless)",
		"DELETE FROM t WHERE id IN (SELECT id FROM e.endless)");

	@Test void aCancelledStatementChangesNothingAndTheConnectionStaysUsable() throws Throwable {
		assertAll(STATEMENTS.stream().map(sql -> () -> checkCancelled(sql)));
	}

	private void checkCancelled(String sql) throws Throwable {
		try (var s = connection.createStatement()) {
			stopped(() -> s.execute(sql), s::cancel);
			assertEquals(1, view.stopped.drainPermits(), () -> "scans ended by " + sql);
			assertEquals(6, sumOfIds("label = 'row'"), sql);
			assertTrue(s.execute("SELECT id FROM t"), "the same statement runs again");
		}
	}

	/** Pairs of rows are compared long after both tables have been read. */
	@Test void aNestedLoopCanBeCancelled() throws Throwable {
		view.rows = 20_000;
		try (var s = connection.createStatement()) {
			stopped(() -> s.execute("SELECT a.id FROM e.endless a JOIN e.endless b ON a.id + b.id < 0"), () -> {
				view.stopped.acquire(2);
				s.cancel();
			});
		}
	}

	@Test void aPreparedStatementRunsAgainAfterACancel() throws Throwable {
		try (var s = connection.prepareStatement("SELECT COUNT(*) FROM e.endless WHERE id > ? AND label = 'row'")) {
			s.setLong(1, 5);
			stopped(s::executeQuery, s::cancel);
			view.rows = 20;
			try (var r = s.executeQuery()) {
				assertTrue(r.next());
				assertEquals(15, r.getLong(1));
			}
		}
	}

	@Test void cancellingAnIdleStatementDoesNotStopItsNextExecution() throws SQLException {
		try (var s = connection.createStatement()) {
			s.cancel();
			try (var r = s.executeQuery("SELECT id FROM t")) {
				assertTrue(r.next());
				s.cancel();
				assertEquals("57014", assertThrows(SQLException.class, r::next).getSQLState());
			}
			assertTrue(s.executeQuery("SELECT id FROM t").next());
		}
	}

	@Test void cancellationSignalledAsEndOfInputDiscardsCollectedChanges() throws SQLException {
		var flag = new AtomicBoolean();
		var calcite = connection.unwrap(CalciteConnection.class);
		var context = new DataContext() {
			@Override public QueryProvider getQueryProvider() { return calcite; }
			@Override public SchemaPlus getRootSchema() { return calcite.getRootSchema(); }
			@Override public JavaTypeFactory getTypeFactory() { return calcite.getTypeFactory(); }
			@Override public Object get(String name) { return Variable.CANCEL_FLAG.camelName.equals(name) ? flag : null; }
		};
		var schema = new ConvexSchema(cdb.database(database), database);
		var binding = schema.getView().getTableView("T").getBinding();
		// Some Calcite operators respond to cancellation by returning false from moveNext().
		Iterable<Object[]> input = () -> new Iterator<>() {
			boolean sent;
			@Override public boolean hasNext() {
				if (sent) flag.set(true);
				return !sent;
			}
			@Override public Object[] next() {
				sent = true;
				return new Object[]{4L, "partial"};
			}
		};
		var failure = assertThrows(RuntimeException.class, () -> schema.getConvexTable("T")
				.executeStatement(context, binding, DatabaseWriter.Operation.INSERT, new int[0], ignored -> input));
		assertEquals("57014", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
		flag.set(false);
		assertEquals(6, sumOfIds("TRUE"));
	}

	@Test void aCancelledWriteLeavesItsTransactionUsable() throws Throwable {
		connection.setAutoCommit(false);
		try (var s = connection.createStatement()) {
			s.execute("INSERT INTO t VALUES (4, 'row')");
			stopped(() -> s.execute("INSERT INTO t SELECT id + 100, label FROM e.endless"), s::cancel);
			connection.commit();
		}
		connection.setAutoCommit(true);
		assertEquals(10, sumOfIds("TRUE"));
	}

	@Test void aQueryTimeoutStopsAStatement() throws SQLException {
		try (var s = connection.createStatement()) {
			s.setQueryTimeout(1);
			var failure = assertThrows(SQLTimeoutException.class, () -> s.execute("SELECT * FROM e.endless WHERE id = -1"));
			assertEquals("57014", failure.getSQLState());
			assertTrue(s.execute("SELECT id FROM t"));
		}
	}

	@Test void aConnectionFlagStopsPlanningAndExecution() throws Throwable {
		var flag = new AtomicBoolean();
		connection.unwrap(ConvexConnection.class).setCancelFlag(flag);
		try (var s = connection.createStatement()) {
			stopped(() -> s.execute("SELECT * FROM e.endless"), () -> flag.set(true));
			String join = "SELECT a.id FROM t a JOIN t b ON a.id = b.id JOIN t c ON b.id = c.id WHERE c.label = 'row'";
			assertEquals("57014", assertThrows(SQLException.class, () -> connection.prepareStatement(join)).getSQLState());
			assertEquals("57014", assertThrows(SQLException.class, () -> s.execute("SELECT label FROM t WHERE id = 1")).getSQLState());
			assertEquals("57014", assertThrows(SQLException.class, () -> s.execute("DELETE FROM t")).getSQLState());
			flag.set(false);
			try (var r = connection.prepareStatement(join).executeQuery()) {
				assertTrue(r.next());
			}
			assertEquals(6, sumOfIds("TRUE"));
			connection.unwrap(ConvexConnection.class).setCancelFlag(null);
			flag.set(true);
			assertTrue(s.execute("SELECT id FROM t"));
		}
	}

	private long sumOfIds(String condition) throws SQLException {
		try (var s = connection.createStatement(); var r = s.executeQuery("SELECT SUM(id) FROM t WHERE " + condition)) {
			assertTrue(r.next());
			return r.getLong(1);
		}
	}
}
