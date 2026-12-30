package convex.db.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.test.db.TableViewChecks;

class TableViewChecksTest {
	@Test void nativeAndStandardProviders() {
		var db = DatabaseComponent.create();
		db.createTable("T", new String[]{"K", "GROUP", "OWNER"},
				new TableView.ColumnType[]{() -> "INTEGER", () -> "VARCHAR", () -> "INTEGER"}, List.of(2, 0));
		assertNull(TableViewChecks.checkDatabase(db));
		db.edit("T", BTreeTableProvider.INSTANCE, table -> {
			for (int i = 0; i < 24; i++) table.insert(Vectors.of(i / 2, i % 4 == 0 ? null : "g" + i % 3, i % 2));
			table.createIndex("G", false, List.of(new BTreeTable.Order(1, false), new BTreeTable.Order(0, true)));
		});
		assertNull(TableViewChecks.checkDatabase(db));
		var schema = SQLSchema.create();
		schema.createTable("T", new String[]{"ID", "VALUE"});
		schema.insert("T", 1, "value");
		assertNull(TableViewChecks.check(schema.getTableView("T"), List.of(Vectors.of(1, "value")), List.of(CVMLong.TWO)));
	}

	private static class Fixture implements TableView.Indexed, TableView.Scannable {
		@Override public Binding getBinding() {
			return new Binding() {
				@Override public String[] columnNames() { return new String[]{"ID"}; }
				@Override public ColumnType[] columnTypes() { return new ColumnType[]{() -> "INTEGER"}; }
			};
		}
		@Override public void forEachRow(Consumer<AVector<ACell>> visit) {
			visit.accept(Vectors.of(1));
			visit.accept(Vectors.of(1));
			visit.accept(Vectors.of(2));
		}
		@Override public boolean tryCandidates(Map<Integer, ACell> eq, Consumer<AVector<ACell>> visit) {
			forEachRow(visit);
			return true;
		}
		@Override public List<AccessPath> accessPaths(Scan request) { return List.of(new AccessPath("p", 2, 1)); }
		@Override public boolean tryScan(String name, Scan request, Predicate<AVector<ACell>> visit) { return false; }
	}

	@Test void acceptsResidualCandidatesDuplicatesAndFallbackButRejectsPartialResults() {
		assertNull(TableViewChecks.check(new Fixture()));
		assertTrue(TableViewChecks.check(new Fixture() {
			@Override public long countRows() { return 4; }
		}).contains("countRows"));
		assertTrue(TableViewChecks.check(new Fixture() {
			@Override public boolean tryCandidates(Map<Integer, ACell> eq, Consumer<AVector<ACell>> visit) {
				visit.accept(Vectors.of(3));
				return true;
			}
		}).contains("hidden"));
		assertTrue(TableViewChecks.check(new Fixture() {
			@Override public boolean tryScan(String name, Scan request, Predicate<AVector<ACell>> visit) {
				visit.test(Vectors.of(1));
				return false;
			}
		}).contains("declining"));
		assertTrue(TableViewChecks.check(new Fixture() {
			@Override public OrderedRows orderedRows(List<Ordering> order, List<Integer> projection) {
				if (order.isEmpty() || projection != null) return null;
				return new OrderedRows(new AccessPath("p", 3, 1), List.of(Vectors.of(1), Vectors.of(2), Vectors.of(1)));
			}
		}).contains("order"));
		assertTrue(TableViewChecks.check(new Fixture() {
			@Override public Range exactRange(Scan request, int column) {
				return new Range() {
					@Override public long count() { return 3; }
					@Override public void visit(long offset, List<Integer> projection, Predicate<AVector<ACell>> visit) {
						forEachRow(visit::test);
					}
				};
			}
		}).contains("offset"));
	}
}
