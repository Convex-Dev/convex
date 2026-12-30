package convex.db.psql;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import convex.db.calcite.CatalogSchema;
import convex.db.calcite.pgcatalog.PgCatalogSchema;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.MultiSchemaDatabase;

/** Exercise real pgJDBC discovery, including the driver's joins, expressions and parameters. */
class PgCatalogTest {
	private final MultiSchemaDatabase db = MultiSchemaDatabase.create();

	private PgServer start(boolean enabled) throws Exception {
		var server = PgServer.builder().port(0).database("shop").pgCatalog(enabled)
				.connectionSupplier(() -> {
					try { return ConvexDriver.connect(db); }
					catch (SQLException e) { throw new IllegalStateException(e); }
				}).build();
		server.start();
		return server;
	}

	private static Connection connect(PgServer server) throws SQLException {
		return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.getPort()
				+ "/shop?user=test&sslmode=disable&prepareThreshold=1");
	}

	@Test void pgJdbcDiscoversTablesKeysAndIndexOrder() throws Exception {
		var server = start(true);
		try (var c = connect(server); var s = c.createStatement()) {
			s.execute("CREATE SCHEMA \"Shop\"");
			s.execute("CREATE TABLE items (id INTEGER PRIMARY KEY)");
			s.execute("CREATE TABLE \"Shop\".items (id INTEGER, tenant INTEGER, label VARCHAR(24), PRIMARY KEY(tenant,id))");
			s.execute("CREATE INDEX \"By label\" ON \"Shop\".items(label DESC, id)");
			s.execute("CREATE UNIQUE INDEX by_id ON \"Shop\".items(id)");
			var m = c.getMetaData();
			try (var catalogs = m.getCatalogs()) {
				assertTrue(catalogs.next());
				assertEquals("shop", catalogs.getString(1));
			}
			try (var schemas = m.getSchemas(null, "Sh%")) {
				assertTrue(schemas.next());
				assertEquals("Shop", schemas.getString("TABLE_SCHEM"));
				assertFalse(schemas.next());
			}
			try (var tables = m.getTables(null, null, "ITE%", new String[]{"TABLE"})) {
				var found = new HashSet<String>();
				while (tables.next()) found.add(tables.getString("TABLE_SCHEM") + "." + tables.getString("TABLE_NAME"));
				assertEquals(Set.of("PUBLIC.ITEMS", "Shop.ITEMS"), found);
			}
			try (var columns = m.getColumns(null, "Shop", "ITEMS", "%")) {
				var names = new ArrayList<String>();
				while (columns.next()) {
					names.add(columns.getString("COLUMN_NAME") + " " + columns.getString("IS_NULLABLE"));
					if (names.size() == 3) assertEquals(24, columns.getInt("COLUMN_SIZE"));
				}
				assertEquals(List.of("ID NO", "TENANT NO", "LABEL YES"), names);
			}
			try (var keys = m.getPrimaryKeys(null, "Shop", "ITEMS")) {
				for (String column : List.of("TENANT", "ID")) {
					assertTrue(keys.next());
					assertEquals(column, keys.getString("COLUMN_NAME"));
					assertEquals(column.equals("ID") ? 2 : 1, keys.getInt("KEY_SEQ"));
				}
				assertFalse(keys.next());
			}
			try (var indexes = m.getIndexInfo(null, "Shop", "ITEMS", false, false)) {
				var found = new ArrayList<String>();
				while (indexes.next()) {
					found.add(indexes.getString("INDEX_NAME") + " " + indexes.getString("COLUMN_NAME")
							+ " " + indexes.getInt("ORDINAL_POSITION") + " " + indexes.getString("ASC_OR_DESC"));
				}
				assertEquals(List.of("BY_ID ID 1 A", "ITEMS_pkey TENANT 1 A", "ITEMS_pkey ID 2 A",
						"By label LABEL 1 D", "By label ID 2 A"), found);
			}
			try (var indexes = m.getIndexInfo(null, "Shop", "ITEMS", true, true)) {
				int count = 0;
				while (indexes.next()) {
					assertFalse(indexes.getBoolean("NON_UNIQUE"));
					count++;
				}
				assertEquals(3, count);
			}
			try (var rows = s.executeQuery("SELECT n.nspname, pg_catalog.pg_get_userbyid(c.relowner) "
					+ "FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON c.relnamespace=n.oid "
					+ "WHERE c.relkind='r' AND pg_catalog.pg_table_is_visible(c.oid)")) {
				assertTrue(rows.next());
				assertEquals("PUBLIC", rows.getString(1));
				assertEquals("convex", rows.getString(2));
				assertFalse(rows.next());
			}
			try (var rows = s.executeQuery("SELECT a.attname, pg_catalog.format_type(a.atttypid,a.atttypmod) "
					+ "FROM pg_class c JOIN pg_attribute a ON c.oid=a.attrelid "
					+ "WHERE c.relkind='i' AND c.relname='By label' ORDER BY a.attnum")) {
				assertTrue(rows.next());
				assertEquals("LABEL", rows.getString(1));
				assertEquals("character varying(24)", rows.getString(2));
				assertTrue(rows.next());
				assertEquals("ID", rows.getString(1));
				assertFalse(rows.next());
			}
			try (var indexes = c.prepareStatement("SELECT indexdef FROM pg_indexes WHERE schemaname=? AND indexname=?")) {
				indexes.setString(1, "Shop");
				indexes.setString(2, "By label");
				try (var r = indexes.executeQuery()) {
					assertTrue(r.next());
					assertTrue(r.getString(1).contains("\"LABEL\" DESC"));
				}
				c.setAutoCommit(false);
				s.execute("DROP INDEX \"Shop\".\"By label\"");
				try (var r = indexes.executeQuery()) { assertFalse(r.next()); }
				c.rollback();
				try (var r = indexes.executeQuery()) { assertTrue(r.next()); }
			}
		} finally {
			server.stop();
		}
	}

	@Test void wireServerCanOmitPostgresViews() throws Exception {
		var server = start(false);
		try (var c = connect(server); var s = c.createStatement()) {
			assertThrows(SQLException.class, () -> s.executeQuery("SELECT * FROM pg_catalog.pg_index"));
			try (var rows = s.executeQuery("SELECT schema_name FROM information_schema.schemata")) {
				assertTrue(rows.next());
				assertEquals("PUBLIC", rows.getString(1));
			}
		} finally {
			server.stop();
		}
	}

	@Test void independentCatalogueConventionsAreConnectionLocal() throws Exception {
		class Inventory extends CatalogSchema {
			Inventory() {
				super(false);
				add("stock", "location item", (metadata, rows) -> {
					for (var t : metadata.relations(null, null)) rows.add(new Object[]{t.schema(), t.name()});
				});
			}
			@Override public boolean implicit() { return true; }
		}
		try (var c = ConvexDriver.connect(db); var other = ConvexDriver.connect(db);
				var s = c.createStatement(); var t = other.createStatement()) {
			s.execute("CREATE TABLE things(id INTEGER PRIMARY KEY)");
			assertThrows(SQLException.class, () -> s.executeQuery("SELECT * FROM \"pg_catalog\".\"pg_class\""));
			new Inventory().mount(c, "inventory");
			assertThrows(SQLException.class, () -> new Inventory().mount(c, "PUBLIC"));
			try (var rows = s.executeQuery("SELECT location,item FROM stock")) {
				assertTrue(rows.next());
				assertEquals("PUBLIC", rows.getString(1));
				assertEquals("THINGS", rows.getString(2));
			}
			PgCatalogSchema.install(other, "shop");
			assertThrows(SQLException.class, () -> t.executeQuery("SELECT * FROM inventory.stock"));
			assertThrows(SQLException.class, () -> s.executeQuery("SELECT * FROM pg_catalog.pg_class"));
			try (var rows = t.executeQuery("SELECT pg_get_indexdef(indexrelid) FROM pg_index WHERE indisprimary")) {
				assertTrue(rows.next());
				assertTrue(rows.getString(1).contains("THINGS_pkey"));
			}
		}
	}
}
