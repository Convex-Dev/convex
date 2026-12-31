package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.PreparedStatement;
import java.sql.SQLException;

import org.apache.calcite.DataContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.DatabaseComponent;

public class CatalogFunctionTest {
	private static final ThreadLocal<Selection> selection = ThreadLocal.withInitial(Selection::new);
	private static class Selection {
		Long id;
		int calls;
	}

	@AfterEach void clearSelection() { selection.remove(); }

	public static Long selectedId(DataContext context) {
		var current = selection.get();
		current.calls++;
		return current.id;
	}

	public static Long selectedId(DataContext context, long offset) {
		Long id = selectedId(context);
		return id == null ? null : id + offset;
	}

	private static class Functions extends CatalogSchema {
		private final boolean implicit;
		Functions(boolean implicit) {
			super(false);
			this.implicit = implicit;
			function("selected_id", CatalogFunctionTest.class, "selectedId");
			function("selected_id", CatalogFunctionTest.class, "selectedId", long.class);
		}
		@Override public boolean implicit() { return implicit; }
	}

	@Test void preparedFilterReadsTheCurrentSelection() throws SQLException {
		try (var c = ConvexDriver.connect("APP", DatabaseComponent.create()); var s = c.createStatement()) {
			s.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, label VARCHAR)");
			s.execute("INSERT INTO items VALUES (7, 'seven'), (8, 'eight')");
			new Functions(true).mount(c, "tools");
			var current = selection.get();
			current.id = 7L;
			try (var query = c.prepareStatement("SELECT label FROM items WHERE id = selected_id()")) {
				assertEquals(0, current.calls, "preparing a filter must not evaluate the function");
				assertSingle(query, "seven");
				current.id = 8L;
				assertSingle(query, "eight");
				current.id = null;
				try (var rows = query.executeQuery()) { assertFalse(rows.next()); }
			}
		}
	}

	@Test void qualifiedProjectionReadsTheCurrentSelection() throws SQLException {
		try (var c = ConvexDriver.connect("APP", DatabaseComponent.create())) {
			new Functions(false).mount(c, "tools");
			var current = selection.get();
			current.id = 7L;
			try (var query = c.prepareStatement("SELECT tools.selected_id()");
					var offset = c.prepareStatement("SELECT tools.selected_id(CAST(1 AS BIGINT))")) {
				assertEquals(0, current.calls, "preparing a projection must not evaluate the function");
				current.id = 8L;
				assertSingle(query, 8L);
				assertSingle(offset, 9L);
				current.id = null;
				assertSingle(query, null);
				assertSingle(offset, null);
			}
		}
	}

	private static void assertSingle(PreparedStatement query, Object expected) throws SQLException {
		try (var rows = query.executeQuery()) {
			assertTrue(rows.next());
			assertEquals(expected, rows.getObject(1));
			assertFalse(rows.next());
		}
	}
}
