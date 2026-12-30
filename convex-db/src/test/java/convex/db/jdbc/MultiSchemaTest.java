package convex.db.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.api.Test;

import convex.core.cvm.CVMEncoder;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Format;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.db.ConvexDB;
import convex.db.calcite.ConvexColumnType;
import convex.db.calcite.ConvexSchema;
import convex.db.calcite.ConvexType;
import convex.db.calcite.SqlSchemaCatalog;
import convex.db.lattice.BTreeTableProvider;
import convex.db.calcite.SqlDatabaseAdapter;
import convex.db.lattice.DatabaseComponent;
import convex.db.lattice.MultiSchemaDatabase;
import convex.db.lattice.RowLWW;
import convex.db.lattice.SchemaCatalog;
import convex.lattice.MapComponent;
import convex.lattice.PathWriteException;
import convex.lattice.cursor.Cursors;

class MultiSchemaTest {
	private static final String COLUMNS = "(id INTEGER PRIMARY KEY, v INTEGER)";
	private static final String JOIN = "SELECT p.v + a.v FROM public.items p JOIN audit.items a ON p.id=a.id";

	private static int one(ResultSet rows) throws SQLException {
		try (rows) {
			assertTrue(rows.next());
			int n = rows.getInt(1);
			assertFalse(rows.next());
			return n;
		}
	}

	private static void error(Statement s, String state, String sql) {
		var failure = assertThrows(SQLException.class, () -> s.execute(sql), sql);
		assertEquals(state, failure.getSQLState(), failure.toString());
	}

	private static void setup(Statement s) throws SQLException {
		s.execute("CREATE SCHEMA audit");
		s.execute("CREATE TABLE items " + COLUMNS);
		s.execute("CREATE TABLE audit.items " + COLUMNS);
		s.execute("CREATE INDEX by_v ON items(v)");
		s.execute("CREATE INDEX by_v ON audit.items(v)");
		s.executeUpdate("INSERT INTO items VALUES (1,11)");
		s.executeUpdate("INSERT INTO audit.items SELECT id,v+1 FROM items");
	}

	@Test void namespaceAndReopen() throws Exception {
		var db = MultiSchemaDatabase.create();
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			assertEquals("PUBLIC", c.getSchema());
			setup(s);
			s.execute("CREATE SCHEMA IF NOT EXISTS audit");
			error(s, "42P06", "CREATE SCHEMA audit");
			error(s, "2BP01", "DROP SCHEMA audit");
			error(s, "3F000", "DROP SCHEMA missing");
			s.execute("DROP SCHEMA IF EXISTS missing");
			s.execute("CREATE SCHEMA \"Mixed Case\"");
			s.execute("CREATE TABLE \"Mixed Case\".items " + COLUMNS);
			var names = new HashSet<String>();
			try (var rows = c.getMetaData().getSchemas()) {
				while (rows.next()) names.add(rows.getString(1));
			}
			assertTrue(names.containsAll(Set.of("PUBLIC", "AUDIT", "Mixed Case")), names.toString());
			assertEquals(23, one(s.executeQuery(JOIN)));
			try (var current = c.prepareStatement("SELECT CURRENT_SCHEMA")) {
				for (String name : Set.of("PUBLIC", "Mixed Case", "AUDIT")) {
					c.setSchema(name);
					try (var rows = current.executeQuery()) {
						assertTrue(rows.next());
						assertEquals(name, rows.getString(1));
					}
				}
			}
			c.setSchema("AUDIT");
			assertEquals(12, one(s.executeQuery("SELECT v FROM items")));
		}

		AHashMap<AString, AHashMap<AString, AVector<ACell>>> state = RT.ensureHashMap(
				CVMEncoder.INSTANCE.decodeMultiCell(Format.encodeMultiCell(db.value(), true)));
		var reopened = new MultiSchemaDatabase(Cursors.root(state));
		try (var c = ConvexDriver.connect("AUDIT", reopened); var s = c.createStatement()) {
			assertEquals(23, one(s.executeQuery(JOIN)));
			s.execute("DROP INDEX by_v");
			s.execute("DROP INDEX public.by_v");
			s.execute("DROP TABLE \"Mixed Case\".items");
			s.execute("DROP SCHEMA \"Mixed Case\"");
			assertEquals(Set.of("PUBLIC", "AUDIT"), reopened.schemaNames());
		}
	}

	@Test void oneTransactionForAllSchemas() throws Exception {
		var db = MultiSchemaDatabase.create();
		try (var c = ConvexDriver.connect(db); var s = c.createStatement();
				var other = ConvexDriver.connect(db); var observer = other.createStatement()) {
			assertEquals(Connection.TRANSACTION_REPEATABLE_READ, c.getTransactionIsolation());
			c.setAutoCommit(false);
			setup(s);
			assertNull(db.schema("AUDIT"));
			assertEquals(23, one(s.executeQuery(JOIN)));
			c.rollback();
			assertNull(db.schema("PUBLIC").getTableView("ITEMS"));
			setup(s);
			c.commit();
			assertEquals(23, one(observer.executeQuery(JOIN)));
			try (var read = other.prepareStatement(JOIN);
					var edit = c.prepareStatement("UPDATE audit.items SET v=? WHERE id=1")) {
				c.setSchema("AUDIT");
				edit.setInt(1, 20);
				edit.executeUpdate();
				s.executeUpdate("UPDATE public.items SET v=30");
				error(s, "23000", "INSERT INTO audit.items SELECT * FROM public.items");
				assertEquals(50, one(s.executeQuery(JOIN)));
				assertEquals(23, one(read.executeQuery()));
				c.commit();
				assertEquals(50, one(read.executeQuery()));
				edit.setInt(1, 77);
				edit.executeUpdate();
				s.execute("DROP TABLE public.items");
				s.execute("DROP SCHEMA public");
				c.rollback();
				assertEquals(50, one(s.executeQuery(JOIN)));
				observer.executeUpdate("UPDATE public.items SET v=31");
				assertEquals(50, one(s.executeQuery(JOIN)));
				edit.executeUpdate();
				assertEquals("40001", assertThrows(SQLException.class, c::commit).getSQLState());
				c.rollback();
				assertEquals(51, one(s.executeQuery(JOIN)));
				edit.executeUpdate();
				c.setAutoCommit(true);
				assertEquals(108, one(read.executeQuery()));
			}
		}
	}

	@Test void cachedLookupsFollowTheSelectedSchema() throws Exception {
		var db = MultiSchemaDatabase.create();
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			setup(s);
			String lookup = "SELECT v FROM items WHERE id=";
			var prepared = new AtomicInteger();
			try (var hook = Hook.PARSE_TREE.addThread((Object[] event) -> { prepared.incrementAndGet(); })) {
				assertEquals(11, one(s.executeQuery(lookup + "1")));
				try (var rows = s.executeQuery(lookup + "2")) { assertFalse(rows.next()); }
				assertEquals(1, prepared.get());
				c.setSchema("AUDIT");
				assertEquals(12, one(s.executeQuery(lookup + "1")));
				assertEquals(2, prepared.get());
			}
		}
	}

	@Test void grantsAndParentDraft() throws Exception {
		var db = MultiSchemaDatabase.create();
		var fork = db.fork();
		try (var c = ConvexDriver.connect(fork); var s = c.createStatement()) {
			setup(s);
			assertNull(db.schema("AUDIT"));
			c.setReadOnly(true);
			error(s, "25006", "CREATE SCHEMA scratch");
			error(s, "25006", "DROP TABLE audit.items");
			c.setReadOnly(false);
			var external = new SqlDatabaseAdapter(DatabaseComponent.create());
			c.unwrap(CalciteConnection.class).getRootSchema().add("EXTERNAL_DB",
					new ConvexSchema(external, external, external, external, "EXTERNAL_DB"));
			c.setAutoCommit(false);
			error(s, "25000", "CREATE TABLE external_db.items " + COLUMNS);
			s.execute("CREATE SCHEMA scratch");
			c.commit();
			assertNotNull(fork.schema("SCRATCH"));
			assertNull(db.schema("SCRATCH"));
			s.execute("DROP SCHEMA scratch");
		}
		assertNotNull(fork.schema("SCRATCH"));
		fork.sync();
		try (var c = ConvexDriver.connect(db.snapshot()); var s = c.createStatement()) {
			assertTrue(c.isReadOnly());
			assertEquals(23, one(s.executeQuery(JOIN)));
			error(s, "25006", "DROP SCHEMA scratch");
			assertThrows(SQLException.class, () -> c.setReadOnly(false));
		}
	}

	@Test void standardTablesRejectUnenforcedConstraints() throws Exception {
		var db = ConvexDB.create(RowLWW::merge).database("APP");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			error(s, "0A000", "CREATE TABLE t (id INTEGER, v INTEGER NOT NULL)");
			error(s, "0A000", "CREATE TABLE t (id INTEGER, v INTEGER, UNIQUE(v))");
			error(s, "0A000", "CREATE TABLE t (id INTEGER, v INTEGER DEFAULT 3)");
			error(s, "0A000", "CREATE TABLE t (id INTEGER, v INTEGER, CHECK(v>0))");
			error(s, "0A000", "CREATE SCHEMA audit");
			s.execute("CREATE TABLE t (id INTEGER NOT NULL, v INTEGER)");
		}
	}

	@Test void oneReadScopeEvenWhenACommitSplitsTheJoin() throws Exception {
		var db = MultiSchemaDatabase.create();
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) { setup(s); }
		var change = new AtomicBoolean(true);
		var snapshots = new AtomicInteger();
		// Only the execution snapshot triggers a commit, after resolving its first sibling.
		record Views(MultiSchemaDatabase source, boolean pinned, Runnable intervening, AtomicInteger reads)
				implements SchemaCatalog {
			@Override public Set<String> schemaNames() { return source.schemaNames(); }
			@Override public Mount mount(String name) {
				var schema = new SqlSchemaCatalog(source).mount(name);
				if (pinned && schema != null) intervening.run();
				return schema;
			}
			@Override public SchemaCatalog snapshot() {
				reads.incrementAndGet();
				return new Views(source.snapshot(), true, intervening, reads);
			}
		}
		var views = new Views(db, false, () -> {
			if (change.compareAndSet(true, false)) db.execute(draft -> {
				for (var name : draft.schemaNames()) draft.schema(name).edit("ITEMS", BTreeTableProvider.INSTANCE,
						table -> table.put(Vectors.of(1, 100)));
			});
		}, snapshots);
		try (var c = ConvexDriver.connect(views); var p = c.prepareStatement(JOIN)) {
			assertEquals(23, one(p.executeQuery()));
			assertFalse(change.get());
			assertEquals(1, snapshots.get());
			assertEquals(200, one(p.executeQuery()));
			assertEquals(2, snapshots.get());
		}
	}

	@Test void nestedUnderLazyParent() throws Exception {
		var name = Strings.create("database");
		var parent = new MapComponent<AString, ACell>(Cursors.root(Maps.empty())) {
			MultiSchemaDatabase database() { return new MultiSchemaDatabase(entry(name)); }
		};
		var db = parent.database();
		assertNull(db.schema("APP"));
		assertFalse(parent.containsKey(name));
		assertTrue(db.createSchema("APP"));
		var retained = db.schema("APP");
		assertTrue(parent.containsKey(name));
		assertTrue(db.dropSchema("APP"));
		assertThrows(PathWriteException.class, () -> retained.createTable("t", new String[]{"id"},
				new ConvexColumnType[]{ConvexColumnType.of(ConvexType.INTEGER)}));
		assertNull(db.schema("APP"));
	}
}
