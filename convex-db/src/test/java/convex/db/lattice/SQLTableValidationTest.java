package convex.db.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.Blob;
import convex.core.data.Keyword;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBigInteger;
import convex.core.data.prim.CVMLong;
import convex.db.ConvexDB;
import convex.db.calcite.ConvexType;

class SQLTableValidationTest {
	private final SQLDatabase db = ConvexDB.create(RowLWW::merge).database("test");
	private final SQLSchema tables = db.tables();

	@Test
	void differentLogicalKeysCannotReadDeleteOrReplaceTheSameIndexEntry() {
		tables.createTable("items", new String[] {"id", "v"});
		var text = Strings.create("12345678");
		var number = CVMLong.create(0x3132333435363738L);
		var bytes = Blob.fromHex("3132333435363738");
		assertTrue(tables.insert("items", text, 1));
		var original = db.value();
		var view = (TableView.Keyed) tables.getTableView("items");
		for (ACell key : List.<ACell>of(number, bytes)) {
			assertNull(tables.selectByKey("items", key));
			assertNull(view.selectByKey(key));
			assertFalse(tables.deleteByKey("items", key));
			assertThrows(DuplicateKeyException.class, () -> tables.insert("items", key, 2));
			assertThrows(DuplicateKeyException.class, () -> tables.insertAll("items",
					List.of(Vectors.of("other", 3), Vectors.of(key, 4))));
			assertSame(original, db.value());
		}
		assertTrue(tables.deleteByKey("items", text));
		assertTrue(tables.insert("items", number, 5));
		var wide = CVMBigInteger.wrap(number.big());
		assertEquals(Vectors.of(number, 5), tables.selectByKey("items", wide));
		assertTrue(tables.deleteByKey("items", wide));
	}

	@Test
	void directWritesCheckTheWholeRowAgainstTheCurrentSchema() {
		tables.createTable("items", new String[] {"id", "n"}, new ConvexType[] {ConvexType.INTEGER, ConvexType.INTEGER});
		var table = tables.getTable("items");
		var initial = table.getState();
		assertThrows(InvalidRowException.class, () -> tables.insert("items", Vectors.empty()));
		assertThrows(InvalidRowException.class, () -> tables.insert("items", 1));
		assertThrows(InvalidRowException.class, () -> tables.insert("items", 1, 2, 3));
		assertThrows(InvalidRowException.class, () -> tables.insert("items", null, 1));
		assertThrows(InvalidRowException.class, () -> table.insertRow(SQLSchema.toKey(CVMLong.ONE), Vectors.of(2, 3)));
		var batch = List.of(Vectors.<ACell>of(1, 2), Vectors.<ACell>of(2, "x"));
		assertThrows(InvalidRowException.class, () -> tables.insertAll("items", batch));
		assertThrows(InvalidRowException.class, () -> tables.insertNew(Strings.create("items"), batch));
		assertSame(initial, table.getState());
		assertTrue(tables.insert("items", 1, CVMBigInteger.wrap(BigInteger.ONE)));
		assertTrue(tables.insert("items", 2, null));
		assertEquals(2, table.getRowCount());
	}

	/** Keys of any length are distinct when they differ in their first 255 bytes. */
	@Test
	void longKeysMustDifferInTheirFirst255Bytes() {
		tables.createTable("items", new String[] {"id", "v"});
		var name = Strings.create("items");
		var tail = "k".repeat(300);
		var first = Strings.create("a" + tail);
		var second = Strings.create("b" + tail);
		assertEquals(2, tables.insertNew(name, List.of(Vectors.of(first, 1), Vectors.of(second, 2))));
		assertTrue(tables.insert("items", first, 3));
		assertEquals(2, tables.getRowCount("items"));

		// These share their first 255 bytes with a stored key, so have no entry of their own
		var original = db.value();
		var view = (TableView.Keyed) tables.getTableView("items");
		assertEquals(Vectors.of(first, 3), view.selectByKey(first));
		assertEquals(Vectors.of(second, 2), view.selectByKey(second));
		for (var clash : List.of(Strings.create("a" + "k".repeat(254)), Strings.create("a" + tail + "x"))) {
			assertNull(view.selectByKey(clash));
			assertNull(tables.selectByKey("items", clash));
			assertTrue(tables.isKeyOccupied(name, clash));
			assertFalse(tables.deleteByKey("items", clash));
			assertThrows(DuplicateKeyException.class, () -> tables.insert("items", clash, 4));
			assertThrows(DuplicateKeyException.class, () -> tables.insertNew(name, List.of(Vectors.of(clash, 4))));
			assertSame(original, db.value());
		}
	}

	@Test
	void nativeValuesSurviveButBothLogicalReadPathsRejectInvalidReplicatedRows() {
		tables.createTable("items", new String[] {"id", "n"}, new ConvexType[] {ConvexType.INTEGER, ConvexType.INTEGER});
		var row = Vectors.<ACell>of(1, Keyword.intern("wrong"));
		db.mergeAt(SQLRow.create(row, CVMLong.MAX_VALUE), ConvexDB.KEY_TABLES, Strings.create("items"),
				CVMLong.ONE, SQLSchema.toKey(CVMLong.ONE));
		var view = (TableView.Keyed) tables.getTableView("items");
		assertThrows(InvalidRowException.class, () -> view.selectByKey(CVMLong.ONE));
		assertThrows(InvalidRowException.class, () -> view.forEachRow(r -> fail()));
		assertThrows(InvalidRowException.class, view::countRows);
		assertEquals(row, tables.selectByKey("items", CVMLong.ONE));
	}
}
