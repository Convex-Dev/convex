package convex.db.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.apache.calcite.jdbc.CalciteConnection;
import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.CVMEncoder;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Format;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.db.calcite.ConvexColumnType;
import convex.db.calcite.ConvexSchema;
import convex.db.calcite.ConvexType;
import convex.db.calcite.DatabaseWriter.Operation;
import convex.db.calcite.DatabaseWriter.RowChange;
import convex.db.calcite.DatabaseWriter.StatementChanges;
import convex.db.calcite.IndexDdl;
import convex.db.calcite.SqlDatabaseAdapter;
import convex.db.calcite.SqlSchemaCatalog;
import convex.db.calcite.SqlTableAdapter;
import convex.db.calcite.StalePlanException;
import convex.db.jdbc.ConvexDriver;
import convex.etch.EtchStore;
import convex.lattice.LatticeHost;
import convex.lattice.MergeConflictException;
import convex.lattice.MapComponent;
import convex.lattice.PayloadMerge;
import convex.lattice.SignedWrapper;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;
import convex.lattice.generic.SignedLattice;
import convex.test.db.TableViewChecks;

class DatabaseComponentTest {
	private static final BTreeTableProvider TREE = BTreeTableProvider.INSTANCE;
	private static final String[] NAMES = {"ID", "LABEL"};
	private static final ConvexColumnType[] TYPES = {ConvexColumnType.of(ConvexType.INTEGER), ConvexColumnType.varchar(24)};

	private static void add(DatabaseComponent db, String name) {
		assertTrue(db.createTable(name, NAMES, TYPES));
	}

	private static DatabaseComponent reopen(DatabaseComponent db, TableProvider<?, ?>... providers) throws Exception {
		var bytes = Format.encodeMultiCell(db.value(), true);
		AHashMap<AString, AVector<ACell>> decoded = RT.ensureHashMap(CVMEncoder.INSTANCE.decodeMultiCell(bytes));
		return new DatabaseComponent(Cursors.root(decoded), providers);
	}

	@Test void typedWatchesObserveWholePublishedTransactionsEvenAtLazyLocations() {
		var slots = new Slots();
		var parent = new MapComponent<AString, ACell>(new Root<>()) {
			DatabaseComponent database() { return new DatabaseComponent(entry(Strings.create("db")), slots); }
		};
		var db = parent.database();
		var before = new ArrayList<DatabaseComponent>();
		var after = new ArrayList<DatabaseComponent>();
		try (var watch = db.getWatcher().watch((old, next) -> {
			before.add(old);
			after.add(next);
		})) {
			assertFalse(db.exists());
			var draft = db.fork();
			add(draft, "ITEMS");
			draft.createTable("SLOTS", slots, null);
			draft.edit("ITEMS", TREE, table -> table.insert(Vectors.of(1, "red")));
			assertTrue(after.isEmpty());
			draft.sync();
			assertEquals(1, after.size());
			assertFalse(before.getFirst().exists());
			assertEquals(Key.INSTANCE, after.getFirst().getTableView("SLOTS").getBinding());
			assertThrows(ReadOnlyCursorException.class, () -> after.getFirst().dropTable("ITEMS"));
			assertThrows(DuplicateKeyException.class, () -> db.edit("ITEMS", TREE, t -> t.insert(Vectors.of(1, "duplicate"))));
			db.edit("ITEMS", TREE, table -> table.put(Vectors.of(1, "red")));
			assertEquals(1, after.size());
			var previous = db.transactTable("ITEMS", TREE, table -> table.put(Vectors.of(1, "blue")));
			assertEquals(Vectors.of(1, "red"), previous);
			assertEquals(2, after.size());
			assertEquals(after.getFirst().value(), before.getLast().value());
		}
		db.dropTable("ITEMS");
		assertEquals(2, after.size());
		assertEquals(Vectors.of(1, "blue"), ((TableView.Keyed) after.getLast().getTableView("ITEMS")).selectByKey(CVMLong.ONE));
	}

	@Test void nestedDatabasePersistsWithoutPublishingItsParentAndReopensFromEtch() throws Exception {
		File file;
		AHashMap<AString, ACell> initial = Maps.of("db", null, "sibling", 0);
		var location = Strings.create("db");
		var sibling = Strings.create("sibling");
		try (var store = EtchStore.createTemp("catalogue"); var host = LatticeHost.open(initial, store)) {
			file = store.getFile();
			var parent = new MapComponent<AString, ACell>(host.cursor().fork()) {
				DatabaseComponent database() { return new DatabaseComponent(entry(location)); }
			};
			var db = parent.database();
			var fork = db.fork();
			add(fork, "ITEMS");
			fork.edit("ITEMS", TREE, table -> {
				for (int i = 0; i < 128; i++) table.insert(Vectors.of(i, "label-" + i));
				table.createIndex("labels", true, List.of(new BTreeTable.Order(1, false)));
			});
			parent.put(sibling, CVMLong.ONE);
			assertEquals(fork.value(), fork.persist(host::persist));
			assertNull(db.value());
			fork.sync();
			db.sync();
			assertEquals(CVMLong.ONE, parent.get().get(sibling));
			assertEquals(initial, host.cursor().get());
			assertEquals(db.value(), db.persist(host::persist));
			assertEquals(initial, host.checkpoint());
			parent.sync();
		}
		try (var store = EtchStore.create(file); var host = LatticeHost.open(initial, store)) {
			var db = new DatabaseComponent(host.cursor().path(location));
			assertEquals(CVMLong.ONE, host.cursor().get().get(sibling));
			var items = (BTreeTable.View) db.getTableView("ITEMS");
			assertEquals(128, items.getRowCount());
			assertEquals(128, items.secondary("labels").count());
			assertEquals(Vectors.of(42, "label-42"), items.selectByKey(CVMLong.create(42)));
			assertThrows(DuplicateKeyException.class, () -> db.edit("ITEMS", TREE, t -> t.insert(Vectors.of(300, "label-42"))));
		}
	}

	@Test void onlyEnclosingSignedWrapperSignsOrPublishesTheDatabase() {
		var key = AKeyPair.createSeeded(1234);
		var signatures = new AtomicInteger();
		var destination = new Root<SignedData<AHashMap<AString, AVector<ACell>>>>();
		var payload = PayloadMerge.<AHashMap<AString, AVector<ACell>>>of(
				value -> value != null && value.containsKey(Strings.create("ITEMS")),
				(own, incoming) -> fail("Unexpected incoming delivery"));
		var rule = SignedLattice.create(payload).withOwner(key.getAccountKey());
		var signed = new SignedWrapper<>(rule, destination, value -> {
			signatures.incrementAndGet();
			return key.signData(value);
		}, DatabaseComponent::new);
		var db = signed.component();
		add(db, "ITEMS");
		var fork = db.fork();
		fork.edit("ITEMS", TREE, t -> t.insert(Vectors.of(1, "unsigned")));
		fork.sync();
		db.sync();
		assertEquals(0, signatures.get());
		assertNull(destination.get());
		assertThrows(UnsupportedOperationException.class, () -> db.merge(db.value()));
		assertThrows(UnsupportedOperationException.class, () -> db.mergeAt(null, Strings.create("ITEMS")));
		signed.sync();
		assertEquals(1, signatures.get());
		assertTrue(rule.checkForeign(destination.get()));
		assertEquals(db.value(), destination.get().getValue());
	}

	@Test void composedStorageAndRollbackAcrossTables() {
		var parent = new Root<AHashMap<AString, ACell>>(Maps.of("catalogue", null, "sibling", 42));
		var db = new DatabaseComponent(parent.path(Strings.create("catalogue")));
		assertNull(db.getTableView("ONE"));
		assertEquals(0, db.getTableNames().length);
		assertNull(db.value());
		db.execute(draft -> {
			add(draft, "ONE");
			add(draft, "TWO");
			draft.edit("ONE", TREE, t -> t.insert(Vectors.of(1, "a")));
			draft.edit("TWO", TREE, t -> t.insert(Vectors.of(2, "b")));
			assertNull(db.getTableView("ONE"));
		});
		var snapshot = db.forQuery();
		assertFalse(db.createTable("ONE", NAMES, TYPES));
		assertEquals(1, snapshot.getTableView("ONE").getRowCount());
		var before = db.value();
		assertThrows(DuplicateKeyException.class, () -> db.execute(draft -> {
			draft.dropTable("TWO");
			draft.edit("ONE", TREE, t -> t.insert(Vectors.of(1, "conflict")));
		}));
		assertSame(before, db.value());
		assertThrows(ReadOnlyCursorException.class, () -> snapshot.dropTable("ONE"));
		var fork = db.fork();
		assertTrue(fork.dropTable("TWO"));
		assertNotNull(db.getTableView("TWO"));
		fork.sync();
		assertNull(db.getTableView("TWO"));
		assertNotNull(snapshot.getTableView("TWO"));
		var stale = db.fork();
		add(stale, "THREE");
		add(db, "FOUR");
		assertThrows(MergeConflictException.class, stale::sync);
		assertNull(db.getTableView("THREE"));
		assertEquals(CVMLong.create(42), parent.get().get(Strings.create("sibling")));
	}

	@Test void optimisticRetryRecomputesTheResultAndAllTableEditsOnFreshState() {
		var db = DatabaseComponent.create();
		add(db, "ITEMS");
		add(db, "SUMMARY");
		var attempts = new AtomicInteger();
		long count = db.transact(draft -> {
			long observed = draft.getTableView("ITEMS").getRowCount();
			if (attempts.incrementAndGet() == 1) {
				db.edit("ITEMS", TREE, table -> table.insert(Vectors.of(1, "concurrent")));
			}
			draft.edit("SUMMARY", TREE, table -> table.insert(Vectors.of(observed, "count")));
			return observed;
		});
		assertEquals(2, attempts.get());
		assertEquals(1, count);
		var summary = (TableView.Keyed) db.getTableView("SUMMARY");
		assertEquals(1, summary.getRowCount());
		assertEquals(Vectors.of(1, "count"), summary.selectByKey(CVMLong.ONE));
	}

	@Test void lazyCatalogueAndStatementConflictDoNotReplayComputedRows() {
		var parent = new MapComponent<AString, ACell>(new Root<>()) {
			DatabaseComponent database() { return new DatabaseComponent(entry(Strings.create("db"))); }
		};
		var db = parent.database();
		db.execute(draft -> assertEquals(0, draft.getTableNames().length));
		assertNull(parent.get());
		add(db, "ITEMS");
		var binding = db.getTableView("ITEMS").getBinding();
		var change = new RowChange(null, Vectors.of(1, "one"));
		var conflict = assertThrows(SQLException.class, () -> new SqlDatabaseAdapter(db).executeStatement("ITEMS", binding, read -> {
			assertTrue(db.dropTable("ITEMS"));
			assertEquals(0, read.getTableView("ITEMS").getRowCount());
			return new StatementChanges(Operation.INSERT, List.of(), List.of(change));
		}));
		assertEquals("40001", conflict.getSQLState());
		assertNull(db.getTableView("ITEMS"));
	}

	@Test void jdbcWritesAndIndexCatalogueSurviveReopening() throws Exception {
		var db = DatabaseComponent.create();
		add(db, "ITEMS");
		add(db, "OTHER");
		var draft = db.fork();
		try (var c = ConvexDriver.connect("SHOP", draft); var s = c.createStatement()) {
			assertEquals(2, s.executeUpdate("INSERT INTO items VALUES (1, 'one'), (2, 'two')"));
			s.execute("CREATE UNIQUE INDEX by_label ON items (label)");
			var before = draft.value();
			assertEquals("23000", assertThrows(SQLException.class, () ->
					s.executeUpdate("INSERT INTO items VALUES (3, 'three'), (4, 'one')")).getSQLState());
			assertSame(before, draft.value());
			assertEquals("42P07", assertThrows(SQLException.class, () ->
					s.execute("CREATE INDEX by_label ON other (id)")).getSQLState());
			s.execute("CREATE INDEX IF NOT EXISTS by_label ON other (id)");
			assertEquals(0, db.getTableView("ITEMS").getRowCount());
			assertEquals(1, s.executeUpdate("UPDATE items SET label = 'new' WHERE id = 2"));
			assertEquals(2, s.executeUpdate("INSERT INTO other SELECT * FROM items"));
			assertEquals(0, db.getTableView("OTHER").getRowCount());
		}
		draft.sync();
		var restored = reopen(db);
		assertEquals(2, restored.getTableView("OTHER").getRowCount());
		var items = (BTreeTable.View) restored.getTableView("ITEMS");
		assertEquals(db.getTableView("ITEMS").getBinding(), items.getBinding());
		assertEquals(24, items.getBinding().columnTypes()[1].precision());
		assertEquals(Set.of("BY_LABEL"), items.indexNames());
		assertEquals(2, items.secondary("BY_LABEL").count());
		try (var c = ConvexDriver.connect("SHOP", restored); var s = c.createStatement();
				var p = c.prepareStatement("SELECT id FROM items WHERE label = 'new'")) {
			try (var rows = p.executeQuery()) { assertTrue(rows.next()); assertEquals(2, rows.getLong(1)); }
			s.execute("DROP INDEX by_label");
			s.execute("CREATE INDEX by_label ON other (id)");
			assertEquals(1, s.executeUpdate("DELETE FROM items WHERE label = 'new'"));
			try (var rows = p.executeQuery()) { assertFalse(rows.next()); }
		}
		assertEquals(2, items.getRowCount());
		assertEquals(1, restored.getTableView("ITEMS").getRowCount());
	}

	@Test void preparedJoinAcrossAliasesPinsOneRootPerExecution() throws Exception {
		var db = DatabaseComponent.create();
		add(db, "LEFTS");
		add(db, "RIGHTS");
		for (String name : db.getTableNames()) db.edit(name, TREE, t -> t.insert(Vectors.of(1, "old")));
		var onOpen = new AtomicReference<Runnable>();
		DatabaseView mounted = new DatabaseView() {
			@Override public String[] getTableNames() { return db.getTableNames(); }
			@Override public TableView getTableView(String name) { return db.getTableView(name); }
			@Override public DatabaseView forQuery() {
				var read = db.forQuery();
				var commit = onOpen.getAndSet(null);
				if (commit != null) commit.run();
				return read;
			}
		};
		try (var c = ConvexDriver.connectView("SHOP", mounted)) {
			c.unwrap(CalciteConnection.class).getRootSchema().add("ALIAS", new ConvexSchema(mounted, "ALIAS"));
			try (var p = c.prepareStatement("SELECT l.label, r.label FROM shop.lefts l JOIN alias.rights r ON l.id = r.id")) {
				onOpen.set(() -> db.execute(draft -> {
					for (String name : draft.getTableNames()) draft.edit(name, TREE, t -> t.put(Vectors.of(1, "new")));
				}));
				for (String expected : List.of("old", "new")) {
					try (var rows = p.executeQuery()) {
						assertTrue(rows.next());
						assertEquals(expected, rows.getString(1));
						assertEquals(expected, rows.getString(2));
						assertFalse(rows.next());
					}
				}
			}
		}
	}

	@Test void nativeEditsCannotReserveAnotherTablesIndexOrLeakMutableHandles() {
		var db = DatabaseComponent.create();
		add(db, "ONE");
		add(db, "TWO");
		var leaked = new AtomicReference<BTreeTable>();
		var order = List.of(new BTreeTable.Order(1, false));
		db.edit("ONE", TREE, t -> {
			t.createIndex("IDX", false, order);
			leaked.set(t);
		});
		var before = db.value();
		leaked.get().insert(Vectors.of(1, "private"));
		assertThrows(IllegalArgumentException.class, () -> db.edit("TWO", TREE, t -> t.createIndex("IDX", false, order)));
		assertSame(before, db.value());
		assertEquals(0, db.getTableView("ONE").getRowCount());
	}

	// This format has a composite logical key, a single scalar state and
	// stores its index name in the definition. No B-tree is involved.
	private record Slot(AForkableCursor<ACell> definition, AForkableCursor<CVMLong> state) {}
	private enum Key implements TableView.Binding {
		INSTANCE;
		@Override public String[] columnNames() { return new String[] {"NODEID", "ITEMID"}; }
		@Override public TableView.ColumnType[] columnTypes() { return new TableView.ColumnType[] {TYPES[0], TYPES[0]}; }
		@Override public List<Integer> primaryKey() { return List.of(0, 1); }
	}
	private static class Slots implements TableProvider<CVMLong, Slot> {
		@Override public String type() { return "slot-v1"; }
		@Override public Slot open(AForkableCursor<ACell> definition, AForkableCursor<CVMLong> state) {
			return new Slot(definition, state);
		}
		@Override public TableView view(Slot table) {
			var item = table.state.get();
			return new TableView() {
				@Override public Binding getBinding() { return Key.INSTANCE; }
				@Override public void forEachRow(Consumer<AVector<ACell>> action) {
					if (item != null) action.accept(Vectors.of(10, item));
				}
			};
		}
		@Override public Set<String> indexNames(Slot table) {
			var index = table.definition.get();
			return index == null ? Set.of() : Set.of(index.toString());
		}
	}

	private record SlotSql(Slots provider) implements SqlTableAdapter<Slot> {
		@Override public long apply(Slot table, String name, StatementChanges changes) throws SQLException {
			var row = changes.rows().getFirst().after();
			table.state.set((CVMLong) row.get(1));
			if (!CVMLong.create(10).equals(row.get(0))) throw new SQLException("Foreign node", "42501");
			return 1;
		}

		@Override public boolean createIndex(Slot table, String name, List<IndexDdl.Column> columns, boolean unique) throws SQLException {
			table.definition.set(Strings.create(name));
			if (unique) throw new SQLException("Unsupported unique index", "0A000");
			return true;
		}
		@Override public boolean dropIndex(Slot table, String name) {
			table.definition.set(null);
			return true;
		}
	}

	@Test void customSqlGrantsFollowTheMountAcrossForksAndCannotCrossProviderInstances() throws Exception {
		var slots = new Slots();
		var root = MultiSchemaDatabase.create(slots);
		var db = root.schema("PUBLIC");
		db.createTable("SLOTS", slots, null);
		db.edit("SLOTS", slots, slot -> slot.state.set(CVMLong.ONE));
		assertNull(TableViewChecks.checkDatabase(db));
		var wrong = new SqlSchemaCatalog(root, new SlotSql(new Slots()));
		try (var c = ConvexDriver.connect(wrong); var s = c.createStatement()) {
			try (var r = s.executeQuery("SELECT itemid FROM slots")) {
				assertTrue(r.next());
				assertEquals(1, r.getInt(1));
			}
			assertEquals("0A000", assertThrows(SQLException.class,
					() -> s.executeUpdate("INSERT INTO slots VALUES (10, 2)")).getSQLState());
		}
		var sql = new SqlSchemaCatalog(root, new SlotSql(slots));
		try (var c = ConvexDriver.connect(sql); var s = c.createStatement()) {
			c.setAutoCommit(false);
			s.executeUpdate("INSERT INTO slots VALUES (10, 2)");
			s.execute("CREATE INDEX by_item ON slots (itemid)");
			assertNull(db.indexOwner("BY_ITEM"));
			assertNull(TableViewChecks.check(db.getTableView("SLOTS"), List.of(Vectors.of(10, 1)), List.of()));
			c.commit();
			assertEquals("SLOTS", db.indexOwner("BY_ITEM"));
			assertNull(TableViewChecks.check(db.getTableView("SLOTS"), List.of(Vectors.of(10, 2)), List.of()));
			s.execute("DROP INDEX by_item");
			c.rollback();
			assertEquals("SLOTS", db.indexOwner("BY_ITEM"));
		}
	}

	@Test void providerOwnsKeysAndDefinitionAndFailedStatementsRollBack() throws Exception {
		var slots = new Slots();
		var db = DatabaseComponent.create(slots);
		assertTrue(db.createTable("SLOTS", slots, null));
		add(db, "ITEMS");
		assertThrows(IllegalArgumentException.class, () -> db.edit("SLOTS", TREE, t -> fail()));
		assertThrows(IllegalArgumentException.class, () -> DatabaseComponent.create(slots, new Slots()));
		try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
			assertEquals("0A000", assertThrows(SQLException.class,
					() -> s.executeUpdate("INSERT INTO slots VALUES (10, 2)")).getSQLState());
		}
		var sql = new SqlDatabaseAdapter(db, new SlotSql(slots));
		try (var c = ConvexDriver.connectView("SHOP", sql, sql, sql); var s = c.createStatement()) {
			s.executeUpdate("INSERT INTO slots VALUES (10, 2)");
			s.executeUpdate("INSERT INTO items VALUES (2, 'two')");
			var before = db.value();
			assertEquals("42501", assertThrows(SQLException.class, () -> s.executeUpdate("INSERT INTO slots VALUES (8, 3)")).getSQLState());
			assertEquals("0A000", assertThrows(SQLException.class, () -> s.execute("CREATE UNIQUE INDEX idx ON slots (itemid)")).getSQLState());
			assertSame(before, db.value());
			s.execute("CREATE INDEX idx ON slots (itemid)");
			try (var r = s.executeQuery("SELECT label FROM items JOIN slots ON items.id = slots.itemid")) {
				assertTrue(r.next());
				assertEquals("two", r.getString(1));
			}
		}
		var missing = reopen(db);
		assertThrows(IllegalStateException.class, () -> missing.getTableView("SLOTS"));
		assertNotNull(missing.getTableView("ITEMS"));
		var provider = new Slots();
		var restored = new SqlDatabaseAdapter(reopen(db, provider), new SlotSql(provider));
		assertThrows(StalePlanException.class, () -> restored.apply("SLOTS", db.getTableView("ITEMS").getBinding(), null));
		var binding = restored.getTableView("ITEMS").getBinding();
		var columns = List.of(new IndexDdl.Column("LABEL", false));
		assertEquals("42P07", assertThrows(SQLException.class, () ->
				restored.createIndex("ITEMS", binding, "IDX", columns, false, false)).getSQLState());
		restored.dropIndex("IDX", false);
		restored.createIndex("ITEMS", binding, "IDX", columns, false, false);
	}
}
