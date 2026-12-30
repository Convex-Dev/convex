package convex.db.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.Cursors;

class DatabaseDifferencesTest {
	private record Change(AVector<ACell> before, AVector<ACell> after) {}

	private static List<Change> rows(TableChange table) {
		var result = new ArrayList<Change>();
		table.visitRows((a,b) -> result.add(new Change(a,b)));
		return result;
	}

	private static <D extends DatabaseView.Differentiable<D>> HashMap<String,TableChange> changes(D before, D after) {
		var result = new HashMap<String,TableChange>();
		before.visitDifferences(after, change -> assertNull(result.put(change.name(), change)));
		return result;
	}

	@Test void indexChangesAreIndependentOfLogicalRowsAndCallbacksStayPinned() {
		var db = DatabaseComponent.create();
		var provider = BTreeTableProvider.INSTANCE;
		var names = new String[]{"ID","LABEL"};
		var types = new StandardType[]{StandardType.INTEGER, StandardType.VARCHAR};
		for (var name : List.of("T","U","OLD","SAME")) db.createTable(name, names, types);
		var empty = db.snapshot();
		db.edit("T", provider, t -> t.insertAll(List.of(Vectors.of(1,"a"), Vectors.of(2,"b"))));
		var before = db.snapshot();
		db.edit("U", provider, t -> t.createIndex("X", false, List.of(new BTreeTable.Order(1,false))));
		db.dropTable("OLD");
		db.createTable("NEW", names, types);
		db.edit("T", provider, t -> {
			t.putAll(List.of(Vectors.of(1,"A"), Vectors.of(3,"c")));
			t.deleteByKey(CVMLong.TWO);
		});
		var diff = changes(before, db);
		assertEquals(Set.of("T","U","OLD","NEW"), diff.keySet());
		assertEquals(TableChange.Kind.CREATE, diff.get("NEW").kind());
		assertEquals(TableChange.Kind.DROP, diff.get("OLD").kind());
		assertEquals(TableChange.Kind.MODIFY, diff.get("U").kind());
		assertTrue(rows(diff.get("U")).isEmpty());
		db.dropTable("T");
		assertEquals(List.of(new Change(Vectors.of(1,"a"),Vectors.of(1,"A")),
				new Change(Vectors.of(2,"b"),null), new Change(null,Vectors.of(3,"c"))), rows(diff.get("T")));
		assertEquals(2, rows(changes(empty, before).get("T")).size());
		assertTrue(changes(before,before).isEmpty());
		var stop = new IllegalStateException();
		assertSame(stop, assertThrows(IllegalStateException.class, () -> diff.get("T").visitRows((a,b) -> { throw stop; })));
	}

	@Test void standardTablesHideTimestampsAndTombstones() {
		var db = SQLSchema.create();
		db.createTable("T", new String[]{"K","V"});
		db.insert("T", 1, "a");
		db.insert("T", 2, "b");
		db.insert("T", 3, "c");
		var old = SQLSchema.connect(Cursors.immutable(db.value()));
		db.insert("T", 1, "A");
		db.deleteByKey("T", CVMLong.TWO);
		db.insert("T", 3, "c");
		db.insert("T", 4, "d");
		var table = changes(old,db).get("T");
		assertEquals(3, rows(table).size());
		assertEquals(Set.of(new Change(Vectors.of(1,"a"),Vectors.of(1,"A")),
				new Change(Vectors.of(2,"b"),null), new Change(null,Vectors.of(4,"d"))), Set.copyOf(rows(table)));
		db.dropTable("T");
		assertEquals(TableChange.Kind.DROP, changes(old, db).get("T").kind());
		assertTrue(changes(SQLSchema.create(), db).isEmpty());
	}

	private record Definition(List<Integer> primaryKey) implements TableView.Binding {
		@Override public String[] columnNames() { return new String[]{"ID","VALUE","OWNER"}; }
		@Override public TableView.ColumnType[] columnTypes() {
			return new StandardType[]{StandardType.INTEGER, StandardType.VARCHAR, StandardType.INTEGER};
		}
	}

	private record Scan(Definition getBinding, List<AVector<ACell>> data) implements TableView {
		@Override public void forEachRow(Consumer<AVector<ACell>> action) { data.forEach(action); }
	}

	@Test void scanOnlyProviderUsesCompositeKeysAndReplacementPreservesMultiplicity() {
		var binding = new Definition(List.of(2,0));
		AVector<ACell> a = Vectors.of(1,"a",1), b = Vectors.of(1,"a",2), c = Vectors.of(1,"c",2);
		var first = new Scan(binding,List.of(a,b));
		var last = new Scan(binding,List.of(c,a));
		assertEquals(List.of(new Change(b,c)), rows(new TableChange("T", first, last)));
		var anonymous = new Scan(new Definition(List.of()), List.of(a,a));
		for (var view : List.of(first, anonymous)) {
			var replacement = new TableChange("T", view, anonymous);
			assertEquals(TableChange.Kind.REPLACE, replacement.kind());
			assertEquals(List.of(new Change(a,null), new Change(view.data.getLast(),null),
					new Change(null,a),new Change(null,a)), rows(replacement));
		}
	}

	@Test void traverseSchemasLazilyIncludingEmptyOnes() {
		var db = MultiSchemaDatabase.create();
		var old = db.snapshot();
		db.createSchema("A");
		db.createSchema("B");
		db.schema("A").createTable("T",new String[]{"ID"},new StandardType[]{StandardType.INTEGER});
		var diff = new HashMap<String, MultiSchemaDatabase.SchemaChange>();
		old.visitDifferences(db, diff::put);
		assertEquals(Set.of("A","B"),diff.keySet());
		assertNull(diff.get("A").before());
		diff.get("B").visitTables(t -> fail());
		db.schema("A").dropTable("T");
		var tables = new ArrayList<TableChange>();
		diff.get("A").visitTables(tables::add);
		assertEquals(TableChange.Kind.CREATE, tables.getFirst().kind());
		assertEquals("T", tables.getFirst().name());
	}
}
