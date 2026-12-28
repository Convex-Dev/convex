package convex.db.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.calcite.jdbc.CalciteConnection;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.db.ConvexDB;
import convex.db.calcite.ConvexSchema;
import convex.db.jdbc.ConvexDriver;
import convex.lattice.cursor.Cursors;
import convex.lattice.kv.KVDatabase;
import convex.lattice.kv.LatticeKV;

class KVDatabaseViewTest {
	private final AtomicReference<CVMLong> clock = new AtomicReference<>(CVMLong.create(100));
	private final LatticeKV kv = LatticeKV.create(Strings.create("local"), clock::get);
	private final KVDatabaseView view = new KVDatabaseView(kv);

	@Test
	void emptyConnectedDatabaseIsReadableWithoutCreatingState() {
		var database = KVDatabase.connect(Cursors.root(null), Strings.create("test"));
		var empty = new KVDatabaseView(database.kv()).getTableView("ENTRIES");
		empty.forEachRow(row -> fail());
		assertNull(empty.selectByKey(Strings.create("key")));
		assertNull(database.kv().value());
	}

	@Test
	void pointAndScanShareOneSnapshotIncludingExpiryAndLiveNil() {
		assertNull(view.getTableView("missing"));
		kv.set("old", CVMLong.ONE);
		kv.del("old");
		kv.set("live", null, 5);
		var captured = view.getTableView("ENTRIES");
		clock.set(CVMLong.create(105));
		kv.set("new", CVMLong.ZERO);
		var rows = new ArrayList<AVector<ACell>>();
		captured.forEachRow(rows::add);
		assertEquals(1, rows.size());
		assertEquals(Vectors.of("live", "value", null, 100, 105), rows.getFirst());
		assertEquals(rows.getFirst(), captured.selectByKey(Strings.create("live")));
		assertNull(captured.selectByKey(Strings.create("old")));
		assertNull(captured.selectByKey(Strings.create("new")));
		assertNull(captured.selectByKey(CVMLong.ONE));
		var next = view.getTableView("ENTRIES");
		assertNull(next.selectByKey(Strings.create("live")));
		assertNotNull(next.selectByKey(Strings.create("new")));
	}

	@Test
	void collectionContentsAndMergedCounterAreLogicalValues() {
		kv.hset("h", "keep", CVMLong.ONE);
		kv.hset("h", "gone", CVMLong.ONE);
		kv.sadd("s", CVMLong.ONE, CVMLong.ZERO);
		kv.zadd("z", 2, CVMLong.ZERO);
		kv.zadd("z", 1, CVMLong.ONE);
		kv.rpush("l", CVMLong.ZERO, CVMLong.ONE);
		kv.incrby("c", 7);
		clock.set(CVMLong.create(101));
		kv.hdel("h", "gone");
		kv.srem("s", CVMLong.ZERO);
		var remote = LatticeKV.create(Strings.create("remote"), clock::get);
		remote.decrby("c", 3);
		kv.merge(remote.value());
		var table = view.getTableView("ENTRIES");
		assertEquals(kv.hgetall("h"), table.selectByKey(Strings.create("h")).get(2));
		assertEquals(kv.smembers("s"), table.selectByKey(Strings.create("s")).get(2));
		assertEquals(Vectors.of(1, 0), table.selectByKey(Strings.create("z")).get(2));
		assertEquals(Vectors.of(0, 1), table.selectByKey(Strings.create("l")).get(2));
		assertEquals(CVMLong.create(4), table.selectByKey(Strings.create("c")).get(2));
	}

	@Test
	void preparedReadsFollowTheLiveStore() throws SQLException {
		kv.set("a", Strings.create("first"));
		try (var c = ConvexDriver.connectView("KV", view);
				var p = c.prepareStatement("SELECT item_value FROM entries WHERE key_name = ?")) {
			assertTrue(c.isReadOnly());
			p.setString(1, "a");
			try (var r = p.executeQuery()) {
				assertTrue(r.next());
				assertEquals("first", r.getString(1));
			}
			kv.set("a", Strings.create("second"), 5);
			try (var r = p.executeQuery()) {
				assertTrue(r.next());
				assertEquals("second", r.getString(1));
			}
			clock.set(CVMLong.create(105));
			try (var r = p.executeQuery()) { assertFalse(r.next()); }
		}
	}

	@Test
	void joinWithStandardTableKeepsKVReadOnly() throws SQLException {
		kv.incrby("a", 42);
		var db = ConvexDB.create(RowLWW::merge).database("MAIN");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE items (id VARCHAR)");
			s.execute("INSERT INTO items VALUES ('a'), ('b')");
			c.unwrap(CalciteConnection.class).getRootSchema().add("KV", new ConvexSchema(view, "KV"));
			try (var r = s.executeQuery("SELECT e.item_value FROM items i JOIN kv.entries e ON i.id=e.key_name")) {
				assertTrue(r.next());
				assertEquals(42L, r.getObject(1));
				assertFalse(r.next());
			}
			assertEquals("25006", assertThrows(SQLException.class, () -> s.execute("DELETE FROM kv.entries")).getSQLState());
			assertTrue(kv.exists("a"));
		}
	}
}
