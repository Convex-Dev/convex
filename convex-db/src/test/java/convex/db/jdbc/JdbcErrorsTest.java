package convex.db.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.sql.Statement;
import java.util.Locale;

import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.sql.validate.SqlValidatorException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import convex.core.data.Blob;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.db.ConvexDB;
import convex.db.lattice.RowLWW;
import convex.db.lattice.SQLRow;

class JdbcErrorsTest {
	@Test
	void batchErrorKeepsCompletedCounts() {
		var failure = new java.sql.BatchUpdateException("batch failed", null, 0,
				new long[] {1, 1}, new NumberFormatException("bad number"));
		var translated = assertInstanceOf(java.sql.BatchUpdateException.class, JdbcErrors.translate(failure));
		assertEquals("22P02", translated.getSQLState());
		assertArrayEquals(new long[] {1, 1}, translated.getLargeUpdateCounts());
	}

	@Test
	void prepareExecuteAndFetchErrorsCarrySqlState() throws Exception {
		ConvexDB db = ConvexDB.create(RowLWW::merge);
		try (Connection c = db.getConnection("errors"); Statement s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, v VARCHAR)");
			s.execute("INSERT INTO t VALUES (1, 'uno'), (2, '2')");
			assertInstanceOf(SQLSyntaxErrorException.class, state("42601", () -> s.execute("SELEC 1")));
			assertInstanceOf(SQLSyntaxErrorException.class, state("42P01", () -> s.execute("SELECT * FROM no_such_table")));
			assertInstanceOf(SQLSyntaxErrorException.class, state("42P01", () -> c.prepareStatement("SELECT * FROM no_such_table")));
			assertInstanceOf(SQLSyntaxErrorException.class, state("42P01", () -> s.execute("DROP TABLE no_such_table")));
			assertInstanceOf(SQLSyntaxErrorException.class, state("42703", () -> c.prepareStatement("SELECT no_such_column FROM t")));
			assertInstanceOf(SQLSyntaxErrorException.class, state("42703", () -> s.execute("SELECT t.no_such_column FROM t")));
			assertInstanceOf(SQLSyntaxErrorException.class, state("42703", () -> s.execute("INSERT INTO t (id, no_such_column) VALUES (3, 'x')")));
			assertInstanceOf(SQLSyntaxErrorException.class, state("42703", () -> s.execute("UPDATE t SET no_such_column = 'x' WHERE id = 1")));
			// Other validation failures keep generic 42000
			assertInstanceOf(SQLSyntaxErrorException.class, state("42000", () -> s.execute("SELECT no_such_func(id) FROM t")));
			state("22012", () -> consume(s, "SELECT 10 / (id - 1) FROM t"));
			state("22012", () -> consume(s, "SELECT 1 / 0"));
			state("22012", () -> consume(s, "SELECT 1 / 0"));
			state("22012", () -> consume(s, "SELECT id FROM t WHERE 10 / (id - 1) > 0"));
			state("22P02", () -> consume(s, "SELECT CAST(v AS INTEGER) FROM t"));
			state("22P02", () -> consume(s, "SELECT id FROM t WHERE CAST(v AS INTEGER) > 0"));
			state("22P02", () -> s.executeUpdate("INSERT INTO t VALUES ('uno', 'bad')"));
			try (PreparedStatement p = c.prepareStatement("SELECT 10 / ? FROM t")) {
				p.setInt(1, 0);
				state("22012", () -> { try (ResultSet r = p.executeQuery()) { while (r.next()) r.getObject(1); } });
				p.setInt(1, 2);
				try (ResultSet r = p.executeQuery()) { assertTrue(r.next()); assertEquals(5, r.getInt(1)); }
			}
			s.execute("CREATE TABLE nums (id INTEGER, v INTEGER)");
			var database = db.database("errors");
			database.mergeAt(SQLRow.create(Vectors.of(1L, BigInteger.ONE.shiftLeft(70)), CVMLong.MAX_VALUE),
					ConvexDB.KEY_TABLES, Strings.create("NUMS"), CVMLong.ONE, Blob.fromHex("0000000000000001"));
			state("22003", () -> consume(s, "SELECT v FROM nums"));
			state("22003", () -> consume(s, "SELECT id FROM nums WHERE CAST(v AS INTEGER) > 0"));
			database.mergeAt(SQLRow.create(Vectors.of(3L, 99L), CVMLong.MAX_VALUE),
					ConvexDB.KEY_TABLES, Strings.create("T"), CVMLong.ONE, Blob.fromHex("0000000000000003"));
			state("22000", () -> consume(s, "SELECT v FROM t WHERE id = 3"));
		}
	}

	@Test
	void existingStatesAndJdbcOwnershipArePreserved() throws Exception {
		try (Connection c = ConvexDB.create(RowLWW::merge).getConnection("ownership"); Statement s = c.createStatement()) {
			assertSame(c, s.getConnection());
			assertSame(c, c.unwrap(CalciteConnection.class));
			assertTrue(c.isWrapperFor(CalciteConnection.class));
			assertSame(c, c.getMetaData().getConnection());
			s.execute("CREATE TABLE t (id INTEGER, v INTEGER)");
			s.execute("INSERT INTO t VALUES (1, 1)");
			state("23000", () -> s.execute("INSERT INTO t VALUES (1, 2)"));
			try (ResultSet r = s.executeQuery("SELECT * FROM t")) {
				assertSame(s, r.getStatement());
				assertSame(r, s.getResultSet());
			}
		}
	}

	@Test
	void validationClassificationPreservesCalciteCauseAndWorksAcrossLocales() throws Exception {
		Locale previous = Locale.getDefault();
		try {
			Locale.setDefault(Locale.FRANCE);
			ConvexDB db = ConvexDB.create(RowLWW::merge);
			try (Connection c = db.getConnection("locales"); Statement s = c.createStatement()) {
				s.execute("CREATE TABLE t (id INTEGER, v VARCHAR)");
				SQLException missingTable = state("42P01", () -> s.execute("SELECT * FROM no_such_table"));
				SQLException missingColumn = state("42703", () -> s.execute("SELECT no_such_column FROM t"));
				assertTrue(hasCause(missingTable, CalciteContextException.class));
				assertTrue(hasCause(missingTable, SqlValidatorException.class));
				assertTrue(hasCause(missingColumn, CalciteContextException.class));
				assertTrue(hasCause(missingColumn, SqlValidatorException.class));
			}
		} finally {
			Locale.setDefault(previous);
		}
	}

	private static boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
		for (Throwable t = failure; t != null; t = t.getCause()) {
			if (type.isInstance(t)) return true;
		}
		return false;
	}

	private static void consume(Statement s, String sql) throws SQLException {
		try (ResultSet r = s.executeQuery(sql)) {
			while (r.next()) r.getObject(1);
		}
	}

	private static SQLException state(String expected, Executable action) {
		SQLException error = assertThrows(SQLException.class, action);
		assertEquals(expected, error.getSQLState(), error.toString());
		return error;
	}
}
