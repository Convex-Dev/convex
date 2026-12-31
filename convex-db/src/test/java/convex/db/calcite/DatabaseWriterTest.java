package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLTransactionRollbackException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.schema.ColumnStrategy;
import org.apache.calcite.sql2rel.InitializerContext;
import org.apache.calcite.sql2rel.InitializerExpressionFactory;
import org.apache.calcite.sql2rel.NullInitializerExpressionFactory;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.db.ConvexDB;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.RowLWW;
import convex.db.lattice.SchemaCatalog;
import convex.db.lattice.SQLDatabase;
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
		TableView.Binding definition = new Definition(1);
		StatementChanges last;

		Items() { this(Cursors.root(Vectors.empty())); }
		Items(AForkableCursor<AVector<AVector<ACell>>> cursor) { super(cursor); }
		boolean isReadOnly() { return storage().isReadOnly(); }
		@Override public Items rebind(AForkableCursor<AVector<AVector<ACell>>> cursor) {
			var rebound = new Items(cursor);
			rebound.definition = definition;
			return rebound;
		}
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

	@Test void customDateColumnsUseCalciteEpochDays() throws Exception {
		var items = new Items();
		items.definition = new TableView.Binding() {
			@Override public String[] columnNames() { return new String[] {"ID", "D"}; }
			@Override public TableView.ColumnType[] columnTypes() {
				return new TableView.ColumnType[] {() -> "INTEGER", () -> "DATE"};
			}
		};
		var leapDay = java.sql.Date.valueOf("2024-02-29");
		try (var c = ConvexDriver.connectView("APP", items, items); var s = c.createStatement()) {
			assertEquals(3, s.executeUpdate("INSERT INTO items VALUES (1, DATE '1969-12-31'), (2, DATE '1970-01-01'), (3, NULL)"));
			assertEquals(Vectors.of(1, -1), items.value().get(0));
			assertEquals(Vectors.of(2, 0), items.value().get(1));
			try (var insert = c.prepareStatement("INSERT INTO items VALUES (4, ?)")) {
				insert.setDate(1, leapDay);
				assertEquals(1, insert.executeUpdate());
			}
			assertEquals(Vectors.of(4, leapDay.toLocalDate().toEpochDay()), items.value().get(3));
			try (var r = s.executeQuery("SELECT d FROM items ORDER BY id")) {
				assertEquals(java.sql.Types.DATE, r.getMetaData().getColumnType(1));
				assertTrue(r.next()); assertEquals(java.sql.Date.valueOf("1969-12-31"), r.getDate(1));
				assertTrue(r.next()); assertEquals("1970-01-01", r.getString(1));
				assertTrue(r.next()); assertNull(r.getDate(1)); assertTrue(r.wasNull());
				assertTrue(r.next()); assertEquals(leapDay, r.getObject(1));
			}
			try (var query = c.prepareStatement("SELECT id FROM items WHERE d = ?")) {
				query.setDate(1, leapDay);
				try (var r = query.executeQuery()) {
					assertTrue(r.next()); assertEquals(4, r.getLong(1)); assertFalse(r.next());
				}
			}
			assertEquals(1, s.executeUpdate("UPDATE items SET d = DATE '1970-01-02' WHERE d < DATE '1970-01-01'"));
			assertEquals(Vectors.of(1, -1), items.last.rows().get(0).before());
			assertEquals(Vectors.of(1, 1), items.last.rows().get(0).after());
			try (var r = s.executeQuery("""
					SELECT CAST(d AS VARCHAR), EXTRACT(YEAR FROM d) FROM items
					WHERE d + INTERVAL '1' DAY = DATE '2024-03-01' AND EXTRACT(MONTH FROM d) = 2
					""")) {
				assertTrue(r.next()); assertEquals("2024-02-29", r.getString(1)); assertEquals(2024, r.getInt(2));
				assertFalse(r.next());
			}
			assertEquals(1, s.executeUpdate("UPDATE items SET d = d + INTERVAL '1' DAY WHERE id = 4"));
			assertEquals(Vectors.of(4, leapDay.toLocalDate().toEpochDay() + 1), items.last.rows().get(0).after());
		}
	}

	private static SchemaCatalog.TableFactory generatedLabel() {
		var initializer = new NullInitializerExpressionFactory() {
			@Override public ColumnStrategy generationStrategy(RelOptTable table, int column) {
				return column == 2 ? ColumnStrategy.STORED : super.generationStrategy(table, column);
			}

			@Override public RexNode newColumnDefaultValue(RelOptTable table, int column, InitializerContext context) {
				return column == 2 ? context.getRexBuilder().makeLiteral("generated")
						: super.newColumnDefaultValue(table, column, context);
			}
		};
		return withInitializer(initializer);
	}

	private static SchemaCatalog.TableFactory withInitializer(InitializerExpressionFactory initializer) {
		return (schema, name) -> new ConvexTable(schema, name) {
			@Override public <T> T unwrap(Class<T> type) {
				return type == InitializerExpressionFactory.class ? type.cast(initializer) : super.unwrap(type);
			}
		};
	}

	private record App(Items items, SchemaCatalog.TableFactory factory) implements SchemaCatalog {
		@Override public Set<String> schemaNames() { return Set.of("APP"); }
		@Override public Mount mount(String name) {
			return "APP".equals(name) ? new Mount(items, items, null, null, factory) : null;
		}
		@Override public boolean isReadOnly() { return items.isReadOnly(); }
		@Override public App snapshot() { return new App((Items) items.snapshot(), factory); }
		@Override public App fork() { return new App((Items) items.fork(), factory); }
		@Override public ACell sync() { return items.sync(); }
		@Override public long statement(Statement action) throws SQLException {
			App draft = fork();
			long count = action.apply(draft);
			draft.sync();
			return count;
		}
	}

	@Test void preparedValuesInferOnlyInsertableColumns() throws Exception {
		var items = new Items();
		items.definition = new TableView.Binding() {
			@Override public String[] columnNames() { return new String[]{"ID", "NM", "N", "OWNERID"}; }
			@Override public ConvexColumnType[] columnTypes() {
				var integer = ConvexColumnType.of(ConvexType.INTEGER);
				return new ConvexColumnType[]{integer, ConvexColumnType.varchar(40), integer, integer};
			}
			@Override public List<Integer> primaryKey() { return List.of(0); }
		};
		var app = new App(items, withInitializer(new NullInitializerExpressionFactory() {
			@Override public ColumnStrategy generationStrategy(RelOptTable table, int column) {
				return column == 3 ? ColumnStrategy.STORED : super.generationStrategy(table, column);
			}
		}));
		try (var c = ConvexDriver.connect("APP", app);
				var insert = c.prepareStatement("INSERT INTO items VALUES (?, ?, ?)")) {
			var parameters = insert.getParameterMetaData();
			assertEquals(3, parameters.getParameterCount());
			assertEquals(java.sql.Types.BIGINT, parameters.getParameterType(1));
			assertEquals(java.sql.Types.VARCHAR, parameters.getParameterType(2));
			assertEquals(java.sql.Types.BIGINT, parameters.getParameterType(3));
			insert.setLong(1, 1);
			insert.setString(2, "one");
			insert.setLong(3, 42);
			assertEquals(1, insert.executeUpdate());
			assertEquals(Vectors.of(1, "one", 42, null), items.value().get(0));
			try (var explicit = c.prepareStatement("INSERT INTO items (nm, id, n) VALUES (?, ?, ?)")) {
				explicit.setString(1, "two");
				explicit.setLong(2, 2);
				explicit.setNull(3, java.sql.Types.BIGINT);
				assertEquals(1, explicit.executeUpdate());
				assertEquals(Vectors.of(2, "two", null, null), items.value().get(1));
			}
			assertThrows(SQLException.class, () -> c.prepareStatement("INSERT INTO items VALUES (?, ?, ?, ?)"));
			assertThrows(SQLException.class, () -> c.prepareStatement("INSERT INTO items VALUES (?, ?)"));
			assertEquals(2, items.value().count());
		}
	}

	@Test void preparedRowsSkipAnInteriorGeneratedColumn() throws Exception {
		var app = new App(new Items(), withInitializer(new NullInitializerExpressionFactory() {
			@Override public ColumnStrategy generationStrategy(RelOptTable table, int column) {
				return column == 1 ? ColumnStrategy.STORED : super.generationStrategy(table, column);
			}
			@Override public RexNode newColumnDefaultValue(RelOptTable table, int column, InitializerContext context) {
				return column == 1 ? context.getRexBuilder().makeBigintLiteral(java.math.BigDecimal.ONE)
						: super.newColumnDefaultValue(table, column, context);
			}
		}));
		try (var c = ConvexDriver.connect("APP", app);
				var insert = c.prepareStatement("INSERT INTO items VALUES (?, ?), (?, ?)")) {
			insert.setLong(1, 10);
			insert.setString(2, "a");
			insert.setLong(3, 20);
			insert.setString(4, "b");
			assertEquals(2, insert.executeUpdate());
			assertEquals(Vectors.of(10, 1, "a"), app.items().value().get(0));
			assertEquals(Vectors.of(20, 1, "b"), app.items().value().get(1));
		}
	}

	@Test void catalogueRetainsProviderMetadataAcrossForksAndSnapshots() throws Exception {
		var app = new App(new Items(), generatedLabel());
		try (var c = ConvexDriver.connect("APP", app); var s = c.createStatement()) {
			c.setAutoCommit(false);
			assertEquals(1, s.executeUpdate("INSERT INTO items VALUES (1,2)"));
			assertThrows(SQLException.class, () -> s.executeUpdate("INSERT INTO items VALUES (1,3,NULL)"));
			assertThrows(SQLException.class, () -> s.executeUpdate("INSERT INTO items VALUES (1,3,'explicit')"));
			assertEquals(0, app.items().value().count());
			c.commit();
			assertEquals(Vectors.of(1, 2, "generated"), app.items().value().get(0));
		}
		try (var c = ConvexDriver.connect("APP", app.snapshot()); var s = c.createStatement();
				var rows = s.executeQuery("SELECT label FROM items")) {
			assertTrue(rows.next());
			assertEquals("generated", rows.getString(1));
		}
	}

	@Test void customTableSuppliesStoredColumnDuringPlanning() throws Exception {
		var items = new Items();
		var mount = new ConvexSchema(items, items, "APP") {
			@Override public ConvexTable getConvexTable(String name) {
				return generatedLabel().create(this, name);
			}
		};
		try (var c = ConvexDriver.connectView("APP", items, items); var s = c.createStatement()) {
			c.unwrap(CalciteConnection.class).getRootSchema().add("APP", mount);
			assertEquals(1, s.executeUpdate("INSERT INTO items VALUES (1, 2)"));
			assertEquals(Vectors.of(1, 2, "generated"), items.last.rows().get(0).after());
			assertThrows(SQLException.class, () -> s.executeUpdate("INSERT INTO items (owner,item,label) VALUES (1,3,NULL)"));
			assertEquals(1, items.value().count());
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

	/** The caller's decision depends on the entire set of matching rows. */
	private static int labelItems(PreparedStatement count, PreparedStatement update) throws SQLException {
		int n;
		try (var rows = count.executeQuery()) {
			assertTrue(rows.next());
			n = rows.getInt(1);
		}
		update.setString(1, n == 1 ? "single" : "multiple");
		assertEquals(n, update.executeUpdate());
		return n;
	}

	@Test void applicationRestartsTheWholeDecisionAfterRefusingPublication() throws Exception {
		var base = Vectors.<AVector<ACell>>of(Vectors.of(1, 1, "a"));
		var live = Cursors.root(base);
		var first = new Items(Cursors.root(base));
		try (var c = ConvexDriver.connectView("APP", first, first);
				var count = c.prepareStatement("SELECT COUNT(*) FROM items WHERE owner = 1");
				var update = c.prepareStatement("UPDATE items SET label = ? WHERE owner = 1")) {
			// Another writer changes the predicate result without touching our original row.
			var newer = base.conj(Vectors.of(1, 2, "b"));
			live.set(newer);
			assertEquals(1, labelItems(count, update));
			assertEquals(Vectors.of(Vectors.of(1, 1, "single")), first.value());
			assertFalse(live.compareAndSet(base, first.value()));
			assertEquals(newer, live.get());

			// Reuse the plans, but bind both sides to the new attempt before reading again.
			var nextBase = live.get();
			var second = new Items(Cursors.root(nextBase));
			c.unwrap(CalciteConnection.class).getRootSchema().add("APP", new ConvexSchema(second, second, "APP"));
			assertEquals(2, labelItems(count, update));
			assertEquals(2, second.value().count());
			assertTrue(second.value().contains(Vectors.of(1, 1, "multiple")));
			assertTrue(second.value().contains(Vectors.of(1, 2, "multiple")));
			assertEquals(Vectors.of(Vectors.of(1, 1, "single")), first.value());
			assertEquals(newer, live.get());
			assertTrue(live.compareAndSet(nextBase, second.value()));
			assertEquals(second.value(), live.get());
		}
	}

	@Test void writerConflictReachesTheCallerWithoutReplayingTheStatement() throws Exception {
		checkWriterConflict(false);
		checkWriterConflict(true);
	}

	private static void checkWriterConflict(boolean batch) throws SQLException {
		var live = new Items();
		var draft = (Items) live.fork();
		var attempts = new ArrayList<DatabaseWriter.StatementChanges>();
		DatabaseWriter writer = (table, binding, changes) -> {
			if (changes.operation() == DatabaseWriter.Operation.UPDATE) {
				attempts.add(changes);
				throw new SQLTransactionRollbackException("Restart the application transaction", "40001");
			}
			return draft.apply(table, binding, changes);
		};
		try (var c = ConvexDriver.connectView("APP", draft, writer); var s = c.createStatement();
				var update = c.prepareStatement("UPDATE items SET label = ? WHERE owner = 1")) {
			s.executeUpdate("INSERT INTO items VALUES (1,1,'a'),(1,2,'b')");
			var earlierWork = draft.value();
			update.setString(1, "both");
			if (batch) update.addBatch();
			var conflict = assertThrows(SQLException.class, batch ? update::executeBatch : update::executeUpdate);
			assertEquals("40001", conflict.getSQLState());
			assertEquals(1, attempts.size());
			assertEquals(2, attempts.get(0).rows().size());
			assertEquals(earlierWork, draft.value());
		}
		assertTrue(live.value().isEmpty());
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

	@Test void standardUpdatesKeepUnassignedCellsInTheirStoredForm() throws Exception {
		var db = ConvexDB.create(RowLWW::merge).database("STANDARD");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, payload ANY, n INTEGER)");
			var keyword = Keyword.create("foo");
			var vector = Vectors.of(3, 4);
			db.tables().insert("T", 1, keyword, 0);
			db.tables().insert("T", 2, vector, 0);
			assertEquals(2, s.executeUpdate("UPDATE t SET n = n + 1"));
			assertEquals(Vectors.of(1, keyword, 1), db.tables().selectByKey("T", CVMLong.ONE));
			assertEquals(Vectors.of(2, vector, 1), db.tables().selectByKey("T", CVMLong.create(2)));
			assertEquals(2, s.executeUpdate("UPDATE t SET payload = payload"));
			assertEquals(Vectors.of(1, keyword, 1), db.tables().selectByKey("T", CVMLong.ONE));
			assertEquals(Vectors.of(2, vector, 1), db.tables().selectByKey("T", CVMLong.create(2)));
			assertEquals(1, s.executeUpdate("UPDATE t SET id = 3, n = 2 WHERE id = 2"));
			assertNull(db.tables().selectByKey("T", CVMLong.create(2)));
			assertEquals(Vectors.of(3, vector, 2), db.tables().selectByKey("T", CVMLong.create(3)));
			assertEquals(1, s.executeUpdate("UPDATE t SET payload = 'changed' WHERE id = 1"));
			assertEquals(Vectors.of(1, "changed", 1), db.tables().selectByKey("T", CVMLong.ONE));
		}
	}

	@Test void dynamicScalarsStillParticipateInSqlExpressions() throws Exception {
		var db = ConvexDB.create(RowLWW::merge).database("STANDARD");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, n ANY, payload ANY)");
			var keyword = Keyword.create("foo");
			db.tables().insert("T", 1, 7, keyword);
			assertEquals(1, s.executeUpdate("UPDATE t SET n = n + 1, payload = payload"));
			assertEquals(Vectors.of(1, 8, keyword), db.tables().selectByKey("T", CVMLong.ONE));
		}
	}

	@Test void movingIntoOccupiedKeysFailsRegardlessOfTraversalOrder() throws Exception {
		var db = ConvexDB.create(RowLWW::merge).database("STANDARD");
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, n INTEGER)");
			s.executeUpdate("INSERT INTO t VALUES (1, 7), (2, 8), (3, 9)");
			var base = db.value();
			for (String expression : List.of("id-1", "id+1", "10")) {
				assertEquals("23000", assertThrows(SQLException.class, () ->
					s.executeUpdate("UPDATE t SET id=" + expression)).getSQLState());
				assertEquals(base, db.value());
			}
			assertEquals(3, s.executeUpdate("UPDATE t SET id=id"));
		}
	}

	@Test void eagerScansAndDeferredExpressionsBothReadTheTransactionDraft() throws Exception {
		// A reentrant application edit after draft capture can bypass the local claim.
		// Only a scan on the captured draft will still find n=7 and attempt publication.
		var hook = new AtomicReference<Runnable>();
		var db = new SQLDatabase(Cursors.root(Index.none()), Strings.create("MAIN"), null, null,
				null, RowLWW::merge, () -> CVMLong.ONE) {
			@Override public SQLDatabase rebind(AForkableCursor<Index<Keyword, ACell>> storage) {
				var action = hook.getAndSet(null);
				if (action != null) action.run();
				return super.rebind(storage);
			}
		};
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, n INTEGER)");
			s.execute("CREATE TABLE target (id INTEGER, n INTEGER)");
			for (String sql : List.of("UPDATE t SET n=n+1 WHERE n=7", "DELETE FROM t WHERE n=7",
					"INSERT INTO target SELECT * FROM t WHERE n=7", "UPDATE t SET n=? WHERE n=7")) {
				db.tables().insert("T", 1, 7);
				try (var write = c.prepareStatement(sql)) {
					if (sql.contains("?")) write.setInt(1, 8);
					hook.set(() -> db.tables().insert("T", 1, 99));
					assertEquals("40001", assertThrows(SQLException.class, write::executeUpdate, sql).getSQLState(), sql);
					assertEquals(Vectors.of(1, 99), db.tables().selectByKey("T", CVMLong.ONE));
					assertTrue(db.tables().selectAll("TARGET").isEmpty());
				}
			}
		}
	}

	@Test void standardInsertRefusesAReplacementTableDuringTheWrite() throws Exception {
		var hook = new AtomicReference<Runnable>();
		var db = withWriteHook(hook);
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, n INTEGER)");
			try (var insert = c.prepareStatement("INSERT INTO t VALUES (1, 7), (2, 8)")) {
				hook.set(() -> {
					db.tables().dropTable("T");
					db.tables().createTable("T", new String[] {"ID", "LABEL"},
						new ConvexType[] {ConvexType.INTEGER, ConvexType.VARCHAR});
				});
				var failure = assertThrows(SQLException.class, insert::executeUpdate);
				Throwable cause = failure;
				while (cause != null && !(cause instanceof StalePlanException)) cause = cause.getCause();
				assertInstanceOf(StalePlanException.class, cause);
				assertTrue(db.tables().selectAll("T").isEmpty());
			}
		}
	}

	@Test void standardKeyMoveCannotOverwriteAConcurrentInsert() throws Exception {
		var hook = new AtomicReference<Runnable>();
		var db = withWriteHook(hook);
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, n INTEGER)");
			s.executeUpdate("INSERT INTO t VALUES (1, 7), (2, 8)");
			hook.set(() -> db.tables().insert("T", 12, 99));
			assertEquals("23000", assertThrows(SQLException.class, () ->
				s.executeUpdate("UPDATE t SET id = id + 10 WHERE id < 3")).getSQLState());
			assertEquals(Vectors.of(1, 7), db.tables().selectByKey("T", CVMLong.ONE));
			assertEquals(Vectors.of(2, 8), db.tables().selectByKey("T", CVMLong.create(2)));
			assertNull(db.tables().selectByKey("T", CVMLong.create(11)));
			assertEquals(Vectors.of(12, 99), db.tables().selectByKey("T", CVMLong.create(12)));
		}
	}

	@Test void standardStatementRefusesConflictingRowEditsWithoutReplaying() throws Exception {
		var hook = new AtomicReference<Runnable>();
		var db = withWriteHook(hook);
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			s.execute("CREATE TABLE t (id INTEGER, n INTEGER)");
			s.executeUpdate("INSERT INTO t VALUES (1, 7)");
			hook.set(() -> db.tables().insert("T", 1, 99));
			assertEquals("40001", assertThrows(SQLException.class, () ->
				s.executeUpdate("UPDATE t SET n = n + 1")).getSQLState());
			assertEquals(Vectors.of(1, 99), db.tables().selectByKey("T", CVMLong.ONE));
			hook.set(() -> db.tables().insert("T", 1, 100));
			assertEquals("40001", assertThrows(SQLException.class, () ->
				s.executeUpdate("DELETE FROM t WHERE n = 99")).getSQLState());
			assertEquals(Vectors.of(1, 100), db.tables().selectByKey("T", CVMLong.ONE));
		}
	}

	private static SQLDatabase withWriteHook(AtomicReference<Runnable> hook) {
		var clock = new AtomicLong();
		return ConvexDB.create(RowLWW::merge, () -> {
			var action = hook.getAndSet(null);
			if (action != null) action.run();
			return CVMLong.create(clock.incrementAndGet());
		}).database("STANDARD");
	}

	@Test void standardInsertChecksForAKeyTakenAfterConversion() throws Exception {
		var hook = new AtomicReference<Runnable>();
		var db = withWriteHook(hook);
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
