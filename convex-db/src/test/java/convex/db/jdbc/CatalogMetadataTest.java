package convex.db.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Test;

import convex.db.lattice.MultiSchemaDatabase;

class CatalogMetadataTest {
	private static int one(ResultSet rows) throws SQLException {
		try (rows) {
			assertTrue(rows.next());
			int result = rows.getInt(1);
			assertFalse(rows.next());
			return result;
		}
	}

	@Test
	void primaryAndSecondaryColumnsRetainTheirDeclaredOrder() throws Exception {
		try (var c = ConvexDriver.connect(MultiSchemaDatabase.create()); var s = c.createStatement()) {
			s.execute("CREATE SCHEMA \"Shop\"");
			s.execute("CREATE TABLE \"Shop\".items (label VARCHAR(30), id INTEGER, tenant INTEGER, PRIMARY KEY(tenant,id))");
			s.execute("CREATE INDEX \"By label\" ON \"Shop\".items(label DESC, id)");
			s.execute("CREATE UNIQUE INDEX u ON \"Shop\".items(id, label)");
			var metadata = c.getMetaData();
			try (var keys = metadata.getPrimaryKeys(null, "Shop", "ITEMS")) {
				assertTrue(keys.next());
				assertEquals("ID", keys.getString("COLUMN_NAME"));
				assertEquals(2, keys.getShort("KEY_SEQ"));
				assertTrue(keys.next());
				assertEquals("TENANT", keys.getString("COLUMN_NAME"));
				assertEquals(1, keys.getShort("KEY_SEQ"));
				assertFalse(keys.next());
			}
			try (var indexes = metadata.getIndexInfo(null, "Shop", "ITEMS", false, false)) {
				for (String column : List.of("TENANT", "ID", "ID", "LABEL", "LABEL", "ID")) {
					assertTrue(indexes.next());
					assertEquals(column, indexes.getString("COLUMN_NAME"));
					if (indexes.getBoolean("NON_UNIQUE")) {
						assertEquals("By label", indexes.getString("INDEX_NAME"));
						assertEquals(column.equals("LABEL") ? 1 : 2, indexes.getShort("ORDINAL_POSITION"));
						assertEquals(column.equals("LABEL") ? "D" : "A", indexes.getString("ASC_OR_DESC"));
					}
				}
				assertFalse(indexes.next());
			}
			try (var indexes = metadata.getIndexInfo(null, "Shop", "ITEMS", true, true)) {
				int count = 0;
				while (indexes.next()) {
					assertFalse(indexes.getBoolean("NON_UNIQUE"));
					count++;
				}
				assertEquals(4, count);
			}
			try (var keys = metadata.getPrimaryKeys(null, "SHOP", "ITEMS")) { assertFalse(keys.next()); }
			assertEquals(1, one(s.executeQuery("SELECT ordinal_position FROM information_schema.key_column_usage "
					+ "WHERE table_schema='Shop' AND column_name='TENANT'")));
			assertEquals(1, one(s.executeQuery("SELECT COUNT(*) FROM information_schema.table_constraints "
					+ "WHERE constraint_type='PRIMARY KEY'")));
			assertEquals(30, one(s.executeQuery("SELECT character_maximum_length FROM information_schema.columns "
					+ "WHERE is_nullable='YES'")));
			assertEquals(1, one(s.executeQuery("SELECT ordinal_position FROM information_schema.indexes "
					+ "WHERE index_name='By label' AND sort_order='DESC' AND NOT is_unique")));
			assertThrows(SQLException.class, () -> s.execute("CREATE TABLE information_schema.t(id INTEGER PRIMARY KEY)"));
		}
	}

	@Test
	void preparedIntrospectionTracksTheExecutingDraft() throws Exception {
		var database = MultiSchemaDatabase.create();
		try (var c = ConvexDriver.connect(database); var other = ConvexDriver.connect(database);
				var s = c.createStatement();
				var read = c.prepareStatement("SELECT COUNT(*) FROM information_schema.indexes WHERE table_schema=?")) {
			read.setString(1, "AUDIT");
			assertEquals(0, one(read.executeQuery()));
			c.setAutoCommit(false);
			s.execute("CREATE SCHEMA audit");
			s.execute("CREATE TABLE audit.t (id INTEGER PRIMARY KEY, v INTEGER)");
			s.execute("CREATE INDEX ix ON audit.t(v)");
			assertEquals(2, one(read.executeQuery()));
			try (var keys = c.getMetaData().getPrimaryKeys(null, "AUDIT", "T");
					var hidden = other.getMetaData().getPrimaryKeys(null, "AUDIT", "T")) {
				assertTrue(keys.next());
				assertFalse(hidden.next());
			}
			c.rollback();
			assertEquals(0, one(read.executeQuery()));
			assertEquals(0, one(s.executeQuery("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='AUDIT'")));
		}
	}

	@Test
	void searchEachTableIndependentlyAndCreateInFirstExistingSchema() throws Exception {
		try (var c = ConvexDriver.connect(MultiSchemaDatabase.create()); var s = c.createStatement()) {
			s.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, v INTEGER)");
			s.execute("INSERT INTO t VALUES (1,10)");
			s.execute("CREATE SCHEMA audit");
			var session = c.unwrap(ConvexConnection.class);
			session.setSearchPath(List.of("MISSING", "AUDIT", "PUBLIC"));
			s.execute("CREATE TABLE logs(id INTEGER PRIMARY KEY)");
			s.execute("INSERT INTO logs VALUES(1)");
			s.execute("UPDATE t SET v=20 WHERE id=1");
			assertEquals(20, one(s.executeQuery("SELECT v FROM logs l JOIN t ON l.id=t.id")));
			s.execute("CREATE INDEX ix ON t(v)");
			assertEquals(1, one(s.executeQuery("SELECT COUNT(*) FROM information_schema.indexes WHERE table_schema='PUBLIC' AND index_name='IX'")));
			s.execute("DROP INDEX ix");
			assertEquals(0, one(s.executeQuery("SELECT COUNT(*) FROM information_schema.indexes WHERE index_name='IX'")));
			s.execute("DROP TABLE t");
			session.setSearchPath(List.of());
			assertThrows(SQLException.class, () -> s.executeQuery("SELECT * FROM logs"));
			assertEquals(1, one(s.executeQuery("SELECT * FROM audit.logs")));
			assertEquals("3F000", assertThrows(SQLException.class, () -> s.execute("CREATE TABLE t(id INTEGER PRIMARY KEY)")).getSQLState());
			c.setSchema("AUDIT");
			assertEquals(1, one(s.executeQuery("SELECT * FROM logs")));
		}
	}
}
