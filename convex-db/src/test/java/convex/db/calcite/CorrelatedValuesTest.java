package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.db.ConvexDB;
import convex.db.lattice.RowLWW;

/**
 * A column of a VALUES list that is not its first. Its rows are sorted on
 * (SO, HEADER); Calcite took a call on HEADER (a CAST) as sorted on its own,
 * so ORDER BY on it returned the rows as listed, and a merge join on it read
 * the unsorted list as sorted: a subquery correlated with it, such as the
 * guard {@code NOT EXISTS (... c.HEADER = v.HEADER)} of an insert, missed
 * rows that exist. Fixed in convex-db's copy of
 * {@code org.apache.calcite.rex.RexCallBinding}.
 */
public class CorrelatedValuesTest {

	private static int counter = 0;
	private ConvexDB cdb;
	private String dbName;
	private Connection conn;

	@BeforeEach
	void setUp() throws Exception {
		dbName = "corrvalues_" + (++counter) + "_" + System.currentTimeMillis();
		cdb = ConvexDB.create(RowLWW::merge);
		cdb.database(dbName);
		cdb.register(dbName);
		conn = DriverManager.getConnection("jdbc:convex:database=" + dbName);
		try (Statement s = conn.createStatement()) {
			s.execute("CREATE TABLE tab (id INTEGER NOT NULL, parent INTEGER, tp INTEGER, header VARCHAR(40), PRIMARY KEY (id))");
			s.execute("INSERT INTO tab VALUES (11, 7, 1, 'Parts'), (12, 7, 1, 'Rates'), (13, 7, 1, 'Index'), "
				+ "(14, 7, 1, 'Level'), (15, 7, 1, 'Hours')");
		}
	}

	@AfterEach
	void tearDown() throws Exception {
		if (conn != null) conn.close();
		if (cdb != null) cdb.unregister(dbName);
	}

	private List<String> column(String sql) throws SQLException {
		List<String> out = new ArrayList<>();
		try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
			while (rs.next()) out.add(rs.getString(1).trim()); // a VALUES list may pad its strings
		}
		return out;
	}

	private static final String VALUES2 = "(VALUES (1, 'Parts'), (2, 'Rates'), (3, 'Index'), (4, 'Level'), (5, 'Hours')) AS v (SO, HEADER)";

	@Test
	void notExistsOnTheSecondColumnFindsEveryExistingName() throws SQLException {
		assertEquals(List.of(), column("SELECT v.HEADER FROM " + VALUES2
			+ " WHERE NOT EXISTS (SELECT 1 FROM tab c WHERE c.parent = 7 AND c.header = v.HEADER)"));
	}

	@Test
	void notExistsOnTheSecondColumnLetsAMissingNameThrough() throws SQLException {
		try (Statement s = conn.createStatement()) {
			s.execute("DELETE FROM tab WHERE id = 14");
		}
		assertEquals(List.of("Level"), column("SELECT v.HEADER FROM " + VALUES2
			+ " WHERE NOT EXISTS (SELECT 1 FROM tab c WHERE c.parent = 7 AND c.header = v.HEADER)"));
	}

	@Test
	void existsOnTheSecondColumnFindsEveryExistingName() throws SQLException {
		assertEquals(5, column("SELECT v.HEADER FROM " + VALUES2
			+ " WHERE EXISTS (SELECT 1 FROM tab c WHERE c.parent = 7 AND c.header = v.HEADER)").size());
	}

	@Test
	void orderByTheSecondColumnSorts() throws SQLException {
		assertEquals(List.of("Hours", "Index", "Level", "Parts", "Rates"),
			column("SELECT CAST(v.HEADER AS VARCHAR(40)) AS H FROM " + VALUES2 + " ORDER BY 1"));
	}
}
