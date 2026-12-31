package convex.db.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.db.jdbc.ConvexDriver;
import convex.lattice.MergeConflictException;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;
import convex.test.db.TableViewChecks;

class BulkTableTest {
	private enum Items implements TableView.Binding {
		INSTANCE;
		@Override public String[] columnNames() { return new String[]{"ID", "LABEL", "OWNER"}; }
		@Override public TableView.ColumnType[] columnTypes() {
			return new StandardType[]{StandardType.INTEGER, StandardType.VARCHAR, StandardType.INTEGER};
		}
		@Override public List<Integer> primaryKey() { return List.of(2, 0); }
	}

	private static AVector<ACell> row(int id, String label) { return Vectors.of(id, label, id % 3); }
	private static AVector<ACell> key(int id) { return Vectors.of(id % 3, id); }

	private static BTreeTable indexed(boolean unique) {
		var t = BTreeTable.forSql(new Root<>(), Items.INSTANCE);
		t.createIndex("labels", unique, List.of(new BTreeTable.Order(1, true)));
		t.createIndex("composite", false, List.of(new BTreeTable.Order(2, false), new BTreeTable.Order(1, true)));
		return t;
	}

	@Test void streamPublishesOnceAndStopsAtTheFirstFailingBatch() {
		var t = indexed(true);
		var before = t.value();
		var calls = new AtomicInteger();
		try (var watch = t.watch((a,b) -> calls.incrementAndGet())) {
			var rows = IntStream.range(0, 103).mapToObj(i -> {
				assertSame(before, t.value());
				return row(102-i, "v"+i);
			}).iterator();
			assertEquals(103, t.insertStream(rows, 13));
			assertEquals(1, calls.get());
			assertEquals(0, t.insertStream(rows, 13));
			assertNull(TableViewChecks.check(t.view()));
			var held = t.value();
			var input = List.of(row(110,"a"), row(111,"b"), row(112,"c"),
					row(113,"a"), row(114,"unread")).iterator();
			assertThrows(DuplicateKeyException.class, () -> t.insertStream(input, 2));
			assertEquals(row(114,"unread"), input.next());
			assertSame(held, t.value());
			assertEquals(1, calls.get());
		}
	}

	@Test void streamDoesNotReplayOrPublishAnEnclosingFork() {
		var t = indexed(false);
		var outer = t.fork();
		var input = List.of(row(1,"a"),row(2,"b")).iterator();
		assertThrows(IllegalArgumentException.class, () -> outer.insertStream(input, 0));
		assertThrows(ReadOnlyCursorException.class, () -> t.snapshot().insertStream(input, 1));
		assertEquals(2, outer.insertStream(input, 1));
		assertEquals(0, t.view().countRows());
		var earlier = outer.value();
		var failure = new IllegalStateException("source failed");
		var failing = IntStream.range(3, 10).mapToObj(i -> {
			if (i == 8) throw failure;
			return row(i, "c");
		}).iterator();
		assertSame(failure, assertThrows(IllegalStateException.class, () -> outer.insertStream(failing, 2)));
		assertSame(earlier, outer.value());
		outer.sync();
		assertEquals(2, t.view().countRows());
	}

	@Test void catalogueStreamKeepsLiveWritesIndependentAndRejectsConflicts() {
		var db = DatabaseComponent.create();
		var provider = BTreeTableProvider.INSTANCE;
		db.createTable("T", Items.INSTANCE.columnNames(), Items.INSTANCE.columnTypes(), Items.INSTANCE.primaryKey());
		var calls = new AtomicInteger();
		var read = new AtomicInteger();
		try (var watch = db.getWatcher().watch((a,b) -> calls.incrementAndGet())) {
			var input = IntStream.range(0, 9).mapToObj(i -> {
				read.incrementAndGet();
				if (i == 5) db.edit("T", provider, t -> t.insert(row(10, "live")));
				return row(i, "draft");
			}).iterator();
			assertThrows(MergeConflictException.class, () -> db.insertStream("T", provider, input, 2));
			assertEquals(9, read.get());
			assertEquals(1, calls.get());
			assertNull(TableViewChecks.check(db.getTableView("T"), List.of(row(10, "live")), List.of()));
			var retry = IntStream.range(0, 9).mapToObj(i -> row(i, "new")).iterator();
			assertEquals(9, db.insertStream("T", provider, retry, 2));
			assertEquals(2, calls.get());
			assertEquals(10, db.getTableView("T").countRows());
		}
	}

	@Test void vectorProviderReceivesBoundedBatchesBeforeMoreInputIsRead() {
		var sizes = new ArrayList<Long>();
		var accepted = new AtomicInteger();
		record Handle(AForkableCursor<AVector<AVector<ACell>>> state, List<Long> sizes, AtomicInteger accepted)
				implements BulkTable {
			@Override public long insertAll(Iterable<? extends AVector<ACell>> rows) {
				var data = state.get();
				if (data == null) data = Vectors.empty();
				long previous = data.count();
				for (var row : rows) data = data.append(row);
				state.set(data);
				long n = data.count() - previous;
				sizes.add(n);
				accepted.addAndGet(Math.toIntExact(n));
				return n;
			}
			@Override public long putAll(Iterable<? extends AVector<ACell>> rows) { return fail(); }
			@Override public long deleteAll(Iterable<? extends ACell> keys) { return fail(); }
		}
		var provider = new TableProvider<AVector<AVector<ACell>>, Handle>() {
			@Override public String type() { return "vector-test-v1"; }
			@Override public Handle open(AForkableCursor<ACell> definition, AForkableCursor<AVector<AVector<ACell>>> state) {
				return new Handle(state, sizes, accepted);
			}
			@Override public TableView view(Handle table) {
				var data = table.state().get();
				return new TableView() {
					@Override public Binding getBinding() { return Items.INSTANCE; }
					@Override public void forEachRow(java.util.function.Consumer<AVector<ACell>> action) {
						if (data != null) data.forEach(action);
					}
				};
			}
		};
		var db = DatabaseComponent.create(provider);
		db.createTable("V", provider, null);
		var input = IntStream.range(0, 11).mapToObj(i -> {
			assertEquals(4 * (i / 4), accepted.get());
			assertEquals(0, db.getTableView("V").countRows());
			return row(10-i, "v");
		}).iterator();
		assertEquals(11, db.insertStream("V", provider, input, 4));
		assertEquals(List.of(4L, 4L, 3L), sizes);
		assertEquals(11, db.getTableView("V").countRows());
		assertNull(TableViewChecks.checkDatabase(db));
	}

	@Test void onePublicationAndFinalUniqueness() throws Exception {
		var t = indexed(true);
		BulkTable bulk = t;
		var calls = new AtomicInteger();
		var iterations = new AtomicInteger();
		var input = new ArrayList<AVector<ACell>>();
		for (int i = 0; i < 160; i++) input.add(row(i, i < 2 ? null : "v"+i));
		try (var watch = t.watch((a,b) -> calls.incrementAndGet())) {
			assertEquals(160, bulk.insertAll(() -> {
				assertEquals(1, iterations.incrementAndGet());
				return input.iterator();
			}));
			assertEquals(1, calls.get());
			var old = t.view();
			assertEquals(2, bulk.putAll(List.of(row(2, "v3"), row(3, "v2"))));
			assertEquals("v2", old.selectByKey(key(2)).get(1).toString());
			assertEquals("v3", t.view().selectByKey(key(2)).get(1).toString());
			assertEquals(2, calls.get());
			var before = t.value();
			assertThrows(DuplicateKeyException.class, () -> bulk.insertAll(List.of(row(200,"a"), row(200,"b"))));
			assertThrows(DuplicateKeyException.class, () -> bulk.insertAll(List.of(row(200,"a"), row(2,"b"))));
			assertThrows(DuplicateKeyException.class, () -> bulk.putAll(List.of(row(200,"a"), row(201,"v2"))));
			assertThrows(InvalidRowException.class, () -> bulk.putAll(List.of(row(200,"a"), Vectors.of(1))));
			var duplicate = new ArrayList<>(input);
			duplicate.add(row(160,"v5"));
			assertThrows(DuplicateKeyException.class, () -> bulk.putAll(duplicate));
			assertEquals(0, bulk.deleteAll(List.of(key(555), key(666))));
			assertSame(before, t.value());
			assertEquals(2, calls.get());
			assertEquals(1, bulk.putAll(List.of(row(2, "v4"), row(2, "last"))));
			assertEquals(2, bulk.deleteAll(List.of(key(1), key(1), key(555), key(2))));
			assertEquals(4, calls.get());
			assertEquals(158, t.view().secondary("labels").count());
		}
	}

	@Test void randomBatchesAgreeWithSequentialEdits() throws Exception {
		var t = indexed(false);
		var reference = indexed(false);
		var random = new Random(44176);
		for (int step = 0; step < 48; step++) {
			int n = step % 4 == 0 ? 3 : 40 + random.nextInt(180);
			var input = new ArrayList<AVector<ACell>>();
			var keys = new ArrayList<ACell>();
			var distinct = new TreeMap<Integer, String>();
			int removed = 0;
			for (int i = 0; i < n; i++) {
				int id = random.nextInt(720);
				String label = random.nextInt(6) == 0 ? null : "g" + random.nextInt(7);
				input.add(row(id,label));
				keys.add(key(id));
				distinct.put(id, label);
				if (step % 3 == 1) {
					if (reference.deleteByKey(key(id))) removed++;
				} else reference.put(row(id,label));
			}
			if (step % 3 == 1) assertEquals(removed, t.deleteAll(keys));
			else assertEquals(distinct.size(), t.putAll(input));
			var actual = t.view();
			var expected = reference.view();
			actual.primary().validate();
			actual.primary().visitDifferences(expected.primary(), (a,b) -> fail("Primary mismatch"));
			for (String name : actual.indexNames()) {
				actual.secondary(name).validate();
				actual.secondary(name).visitDifferences(expected.secondary(name), (a,b) -> fail("Index mismatch " + name));
			}
		}
		assertEquals(t.view().countRows(), t.deleteAll(java.util.stream.IntStream.range(0,720).mapToObj(BulkTableTest::key).toList()));
		assertNull(TableViewChecks.check(t.view()));
	}

	@Test void packedAppendsAndMiddleEditsRetainUnrelatedBranches() throws Exception {
		var t = BTreeTable.forSql(new Root<>(), Items.INSTANCE);
		var rows = new ArrayList<AVector<ACell>>();
		for (int i = 0; i < 6000; i += 3) rows.add(row(i, "a"));
		Collections.reverse(rows);
		t.insertAll(rows);
		var initial = t.view().primary();
		var children = (AVector<?>) ((AVector<?>) initial.getData()).get(2);
		rows.clear();
		for (int i = 6000; i < 6600; i += 3) rows.add(row(i, "b"));
		t.insertAll(rows);
		var appended = t.view().primary();
		appended.validate();
		assertSame(children.get(0), ((AVector<?>) ((AVector<?>) appended.getData()).get(2)).get(0));
		rows.clear();
		for (int i = 1500; i < 1800; i += 3) rows.add(row(i, "c"));
		t.putAll(rows);
		t.view().primary().validate();
		assertEquals(2200, t.view().countRows());
		assertEquals(row(1800, "a"), t.view().selectByKey(key(1800)));
		assertEquals(row(6000, "b"), t.view().selectByKey(key(6000)));
	}

	@Test void densePayloadOnlyUpdatesLeaveSecondaryRootsAlone() {
		var t = BTreeTable.forSql(new Root<>(), Items.INSTANCE);
		t.createIndex("owner", false, List.of(new BTreeTable.Order(2, false)));
		var build = t.view().prepareIndex("label", true, List.of(new BTreeTable.Order(1, false)));
		var rows = java.util.stream.IntStream.range(0,128).mapToObj(i -> row(i, "v"+i)).toList();
		t.insertAll(rows);
		assertTrue(t.installIndex(build));
		var owner = t.view().secondary("owner").getData();
		t.putAll(java.util.stream.IntStream.range(0,128).mapToObj(i -> row(i, "v"+(127-i))).toList());
		assertSame(owner, t.view().secondary("owner").getData());
		assertEquals(row(1, "v126"), t.view().selectByKey(key(1)));
	}

	@Test void sqlMultiRowStatementsAreAtomic() throws Exception {
		var db = DatabaseComponent.create();
		try (var c = ConvexDriver.connect("S", db); var s = c.createStatement()) {
			s.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, n INTEGER)");
			s.execute("CREATE UNIQUE INDEX nums ON items (n)");
			var values = java.util.stream.IntStream.range(0, 64).mapToObj(i -> "("+i+","+i+")")
					.collect(java.util.stream.Collectors.joining(","));
			assertEquals(64, s.executeUpdate("INSERT INTO items VALUES " + values));
			assertEquals(64, s.executeUpdate("UPDATE items SET n=63-n"));
			var before = db.value();
			for (var sql : List.of("UPDATE items SET id=id+1", "UPDATE items SET id=1000",
					"UPDATE items SET n=2", "INSERT INTO items VALUES (80,80),(81,80)")) {
				assertEquals("23000", assertThrows(SQLException.class, () -> s.executeUpdate(sql)).getSQLState());
				assertSame(before, db.value());
			}
			assertEquals(64, s.executeUpdate("UPDATE items SET id=id+100"));
			assertEquals(32, s.executeUpdate("DELETE FROM items WHERE n < 32"));
			assertNull(TableViewChecks.checkDatabase(db));
		}
	}
}
