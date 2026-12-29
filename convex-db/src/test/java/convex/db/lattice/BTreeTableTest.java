package convex.db.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import convex.core.cvm.CVMEncoder;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Format;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.db.jdbc.ConvexDriver;
import convex.lattice.MapComponent;
import convex.lattice.MergeConflictException;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;

class BTreeTableTest {

	private enum Items implements TableView.Binding {
		INSTANCE;
		@Override public String[] columnNames() { return new String[] {"ID", "LABEL", "PRICE"}; }
		@Override public TableView.ColumnType[] columnTypes() {
			return new TableView.ColumnType[] {() -> "INTEGER", () -> "VARCHAR", () -> "INTEGER"};
		}
		@Override public List<Integer> primaryKey() { return List.of(0); }
	}

	private static final Comparator<ACell> IDS = (a, b) -> ((AInteger) a).compareTo((AInteger) b);
	private static final Comparator<AString> LABELS = Comparator.nullsLast(
			Comparator.comparing(AString::toString, String.CASE_INSENSITIVE_ORDER));

	private static BTreeTable table() {
		return new BTreeTable(new Root<>(), Items.INSTANCE, IDS, 1, LABELS);
	}

	private static List<AVector<ACell>> matches(BTreeTable.View view, String label) {
		var rows = new ArrayList<AVector<ACell>>();
		view.forEachMatch(label == null ? null : Strings.create(label), rows::add);
		return rows;
	}

	@Test void duplicatesMoveAndDeleteInOneSnapshot() {
		var table = table();
		assertEquals(0, table.view().getRowCount());
		assertFalse(table.deleteByKey(CVMLong.ONE));
		assertNull(table.value());
		var first = Vectors.of(1, "Red", 4);
		var second = Vectors.of(2, "RED", 7);
		table.insert(second);
		assertNull(table.put(first));
		var before = table.view();
		assertEquals(List.of(first, second), matches(before, "red"));
		assertEquals(first, before.selectByKey(CVMLong.ONE));
		assertEquals(first, table.put(Vectors.of(1, "Red", 5)));
		assertSame(before.secondary().getData(), table.view().secondary().getData());
		var changed = Vectors.of(1, "blue", 6);
		table.put(changed);
		assertEquals(List.of(second), matches(table.view(), "red"));
		assertEquals(List.of(changed), matches(table.view(), "BLUE"));
		assertTrue(table.deleteByKey(CVMLong.TWO));
		assertFalse(table.deleteByKey(CVMLong.TWO));
		assertTrue(matches(table.view(), "red").isEmpty());
		assertEquals(List.of(first, second), matches(before, "red"));
		assertEquals(1, table.view().getRowCount());
		assertEquals(changed, table.view().primary().listIterator(1).previous().getValue());
	}

	@Test void rejectedEditsPublishNeitherRoot() {
		Comparator<ACell> rejecting = (a, b) -> {
			if (Strings.create("bad").equals(a) || Strings.create("bad").equals(b)) {
				throw new IllegalArgumentException("Unsupported label");
			}
			return a.toString().compareTo(b.toString());
		};
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, IDS, 1, rejecting);
		var row = Vectors.of(1, "old", 4);
		table.insert(row);
		var original = table.value();
		assertThrows(DuplicateKeyException.class, () -> table.insert(Vectors.of(1, "other", 5)));
		assertThrows(InvalidRowException.class, () -> table.put(Vectors.of(1, "short")));
		assertThrows(InvalidRowException.class, () -> table.put(Vectors.of(null, "nil", 0)));
		assertThrows(IllegalArgumentException.class, () -> table.put(Vectors.of(1, "bad", 0)));
		assertThrows(DuplicateKeyException.class, () -> table.execute(draft -> {
			draft.insert(Vectors.of(2, "ok", 5));
			draft.insert(row);
		}));
		assertSame(original, table.value());
		assertEquals(List.of(row), matches(table.view(), "old"));
		assertThrows(ReadOnlyCursorException.class, () -> table.snapshot().deleteByKey(CVMLong.ONE));
	}

	@Test void comparatorAliasesCannotReplaceADifferentPrimaryKey() {
		var table = new BTreeTable(new Root<>(), Items.INSTANCE, (a, b) -> 0, 1, LABELS);
		table.insert(Vectors.of(1, "one", 0));
		assertNull(table.view().selectByKey(CVMLong.TWO));
		assertFalse(table.deleteByKey(CVMLong.TWO));
		assertThrows(DuplicateKeyException.class, () -> table.put(Vectors.of(2, "two", 0)));
		assertEquals(1, table.view().getRowCount());
	}

	@Test void tableIsTheCommitBoundary() {
		var table = table();
		table.insert(Vectors.of(1, "one", 0));
		var fork = table.fork();
		fork.put(Vectors.of(1, "two", 0));
		assertTrue(matches(table.view(), "two").isEmpty());
		fork.sync();
		assertEquals(1, matches(table.view(), "two").size());
		fork.insert(Vectors.of(2, "three", 0));
		table.deleteByKey(CVMLong.ONE);
		assertThrows(MergeConflictException.class, fork::sync);
		assertEquals(0, table.view().getRowCount());
		assertEquals(0, table.view().secondary().count());
	}

	@Test void missingChildIsCreatedOnlyOnAChangedCommit() {
		var parent = new MapComponent<AString, ACell>(Cursors.root(Maps.of("sibling", 42))) {
			BTreeTable items() { return table().rebind(entry(Strings.create("items"))); }
		};
		var original = parent.get();
		var table = parent.items();
		assertEquals(0, table.view().getRowCount());
		assertFalse(table.deleteByKey(CVMLong.ONE));
		assertSame(original, parent.get());
		var first = Vectors.of(1, "a", 7);
		var second = Vectors.of(2, "A", 8);
		table.exclusive().execute(draft -> {
			draft.insert(first);
			draft.insert(second);
			assertEquals(List.of(first, second), matches(draft.view(), "a"));
			assertSame(original, parent.get());
		});
		assertEquals(CVMLong.create(42), parent.get(Strings.create("sibling")));
		assertEquals(List.of(first, second), matches(table.view(), "a"));
	}

	@Test void mixedEditsAgreeWithScanAfterReopening() throws Exception {
		var table = table();
		var expected = new TreeMap<Integer, AVector<ACell>>();
		var random = new Random(74);
		String[] labels = {"one", "two", "three", null};
		for (int i = 0; i < 1800; i++) {
			int id = random.nextInt(650);
			if (random.nextInt(4) == 0) {
				assertEquals(expected.remove(id) != null, table.deleteByKey(CVMLong.create(id)));
			} else {
				var row = Vectors.of(id, labels[random.nextInt(labels.length)], i);
				assertEquals(expected.put(id, row), table.put(row));
			}
		}
		var encoded = Format.encodeMultiCell(table.value(), true);
		AVector<ACell> decoded = RT.ensureVector(CVMEncoder.INSTANCE.decodeMultiCell(encoded));
		var view = table.rebind(Cursors.root(decoded)).view();
		view.primary().validate();
		view.secondary().validate();
		assertEquals(expected.size(), view.getRowCount());
		assertEquals(expected.size(), view.secondary().count());
		var scanned = new ArrayList<AVector<ACell>>();
		view.forEachRow(scanned::add);
		assertIterableEquals(expected.values(), scanned);
		for (String label : labels) {
			var rows = expected.values().stream()
					.filter(row -> label == null ? row.get(1) == null : Strings.create(label).equals(row.get(1)))
					.toList();
			assertEquals(rows, matches(view, label));
		}
	}

	@Test void jdbcReadsNewSnapshotsOfTheSameTable() throws Exception {
		var table = table();
		table.insert(Vectors.of(1, "one", 20));
		var database = new DatabaseView() {
			@Override public String[] getTableNames() { return new String[] {"ITEMS"}; }
			@Override public TableView getTableView(String name) {
				return "ITEMS".equals(name) ? table.view() : null;
			}
		};
		try (var connection = ConvexDriver.connectView("CUSTOM", database);
				var byId = connection.prepareStatement("SELECT label FROM items WHERE id = ?");
				var scan = connection.createStatement()) {
			byId.setLong(1, 1);
			try (var result = byId.executeQuery()) {
				assertTrue(result.next());
				assertEquals("one", result.getString(1));
				assertFalse(result.next());
			}
			table.put(Vectors.of(1, "two", 30));
			table.insert(Vectors.of(2, "two", 40));
			try (var result = byId.executeQuery()) {
				assertTrue(result.next());
				assertEquals("two", result.getString(1));
			}
			try (var result = scan.executeQuery("SELECT id FROM items WHERE label = 'two' ORDER BY id")) {
				assertTrue(result.next());
				assertEquals(1, result.getLong(1));
				assertTrue(result.next());
				assertEquals(2, result.getLong(1));
				assertFalse(result.next());
			}
		}
	}
}
