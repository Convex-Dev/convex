package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.apache.calcite.jdbc.CalciteConnection;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.db.ConvexDB;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.RowLWW;
import convex.db.lattice.TableView;
import convex.lattice.ALatticeComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;

class DatabaseWriterTest {

	private record Definition(int revision) implements TableView.Binding {
		@Override public String[] columnNames() { return new String[] {"OWNER", "ITEM", "LABEL"}; }
		@Override public ConvexColumnType[] columnTypes() {
			var integer = ConvexColumnType.of(ConvexType.INTEGER);
			return new ConvexColumnType[] {integer, integer, ConvexColumnType.of(ConvexType.VARCHAR)};
		}
		@Override public List<Integer> primaryKey() { return List.of(0, 1); }
	}

	/** A vector-backed component with a composite key and an immutable owner column. */
	private static class Items extends ALatticeComponent<AVector<AVector<ACell>>> implements DatabaseView, DatabaseWriter {
		Definition definition = new Definition(1);
		StatementChanges last;

		Items() { this(Cursors.root(Vectors.empty())); }
		Items(AForkableCursor<AVector<AVector<ACell>>> cursor) { super(cursor); }
		@Override public Items rebind(AForkableCursor<AVector<AVector<ACell>>> cursor) { return new Items(cursor); }
		@Override public String[] getTableNames() { return new String[] {"ITEMS"}; }
		@Override public TableView getTableView(String name) {
			if (!"ITEMS".equals(name)) return null;
			var snapshot = value();
			var planned = definition;
			return new TableView() {
				@Override public Binding getBinding() { return planned; }
				@Override public void forEachRow(Consumer<AVector<ACell>> visit) { snapshot.forEach(visit); }
			};
		}

		@Override public long apply(String table, TableView.Binding binding, StatementChanges changes) throws SQLException {
			assertEquals("ITEMS", table);
			assertEquals(definition, binding);
			last = changes;
			if (changes.targetColumns().contains(0)) throw new SQLException("Cannot assign owner", "42501");
			// A private draft is single-writer. Install the new vector only after every check.
			var next = new ArrayList<>(value());
			for (var change : changes.rows()) {
				if (change.before() != null) assertTrue(next.remove(change.before()));
				var after = change.after();
				if (after == null) continue;
				for (var row : next) {
					if (row.get(0).equals(after.get(0)) && row.get(1).equals(after.get(1))) {
						throw new SQLException("Duplicate item", "23000");
					}
				}
				next.add(after);
			}
			cursor().set(Vectors.create(next));
			return changes.rows().size();
		}
	}

	@Test void compositeKeyMovesAndLateFailuresStayInTheApplicationDraft() throws Exception {
		var live = new Items();
		var draft = (Items) live.fork();
		try (var c = ConvexDriver.connectView("APP", draft, draft); var s = c.createStatement()) {
			assertFalse(c.isReadOnly());
			assertEquals(3, s.executeUpdate("INSERT INTO items VALUES (1,1,'a'),(1,2,'b'),(1,12,'c')"));
			assertNull(draft.last.rows().get(0).before());
			var initial = draft.value();
			assertEquals("23000", assertThrows(SQLException.class, () ->
				s.executeUpdate("UPDATE items SET item = item + 10 WHERE item < 3")).getSQLState());
			assertEquals(initial, draft.value());
			assertEquals("23000", assertThrows(SQLException.class, () ->
				s.executeUpdate("INSERT INTO items VALUES (2,1,'d'),(1,2,'e')")).getSQLState());
			assertEquals(initial, draft.value());
			assertEquals("42501", assertThrows(SQLException.class, () ->
				s.executeUpdate("UPDATE items SET owner = owner")).getSQLState());
			assertEquals(initial, draft.value());

			try (var update = c.prepareStatement("UPDATE items SET item = ? WHERE owner = 1 AND item = 2")) {
				update.setInt(1, 3);
				assertEquals(1, update.executeUpdate());
				assertEquals(List.of(1), draft.last.targetColumns());
				assertEquals(Vectors.of(1, 2, "b"), draft.last.rows().get(0).before());
				assertEquals(Vectors.of(1, 3, "b"), draft.last.rows().get(0).after());
			}
			try (var rows = s.executeQuery("SELECT item FROM items WHERE owner = 1 ORDER BY item")) {
				for (int key : new int[] {1, 3, 12}) {
					assertTrue(rows.next());
					assertEquals(key, rows.getInt(1));
				}
				assertFalse(rows.next());
			}
			assertEquals(1, s.executeUpdate("DELETE FROM items WHERE item = 3"));
			assertNull(draft.last.rows().get(0).after());
			assertEquals(Vectors.of(1, 3, "b"), draft.last.rows().get(0).before());
			assertEquals(2, draft.value().count());
		}
		assertTrue(live.value().isEmpty(), "closing JDBC cannot publish an application's draft");
		draft.sync();
		assertEquals(draft.value(), live.value());
	}

	@Test void grantsAreExplicitAndPreparedWritesFollowTheExecutingMount() throws Exception {
		var first = new Items();
		var second = new Items();
		try (var c = ConvexDriver.connectView("APP", first, first); var s = c.createStatement();
				var insert = c.prepareStatement("INSERT INTO items VALUES (1, 2, 'a')")) {
			assertEquals("25006", assertThrows(SQLException.class, () -> s.execute("DROP TABLE items")).getSQLState());
			assertEquals("25006", assertThrows(SQLException.class, () -> s.execute("CREATE TABLE t (x INTEGER)")).getSQLState());
			assertEquals("0A000", assertThrows(SQLException.class, () -> c.setAutoCommit(false)).getSQLState());
			c.setReadOnly(true);
			assertEquals("25006", assertThrows(SQLException.class, insert::executeUpdate).getSQLState());
			c.setReadOnly(false);
			var root = c.unwrap(CalciteConnection.class).getRootSchema();
			root.add("APP", new ConvexSchema(second, "APP"));
			assertEquals("25006", assertThrows(SQLException.class, insert::executeUpdate).getSQLState());
			root.add("APP", new ConvexSchema(second, second, "APP"));
			second.definition = new Definition(2);
			assertThrows(SQLException.class, insert::executeUpdate);
			assertNull(second.last);
			second.definition = first.definition;
			assertEquals(1, insert.executeUpdate());
			assertNull(first.last);
			assertEquals(1, second.value().count());
		}
	}

	@Test void standardInsertChecksForAKeyTakenAfterConversion() throws Exception {
		var hook = new AtomicReference<Runnable>();
		var clock = new AtomicLong();
		var db = ConvexDB.create(RowLWW::merge, () -> {
			var action = hook.getAndSet(null);
			if (action != null) action.run();
			return CVMLong.create(clock.incrementAndGet());
		}).database("STANDARD");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, n INTEGER)");
			// The clock runs after key encoding, immediately before the atomic insert.
			hook.set(() -> db.tables().insert("T", 2, 99));
			assertEquals("23000", assertThrows(SQLException.class, () ->
				s.executeUpdate("INSERT INTO t VALUES (1, 7), (2, 8)")).getSQLState());
			assertNull(db.tables().selectByKey("T", CVMLong.ONE));
			assertEquals(Vectors.of(2, 99), db.tables().selectByKey("T", CVMLong.create(2)));
		}
	}

	@Test void updateUsesTheResolvedColumnEvenWhenQuotedNamesDifferOnlyByCase() throws Exception {
		var db = ConvexDB.create(RowLWW::merge).database("STANDARD");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, \"x\" INTEGER, \"X\" INTEGER)");
			s.execute("INSERT INTO t VALUES (1, 10, 20)");
			assertEquals(1, s.executeUpdate("UPDATE t SET \"X\" = 99"));
			assertEquals(Vectors.of(1, 10, 99), db.tables().selectByKey("T", CVMLong.ONE));
		}
	}
}
