package convex.db.calcite;

import java.util.ArrayList;
import java.util.List;

import org.apache.calcite.DataContext;

import convex.core.data.ACell;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.TableView;

/** Enumerator over the visible rows of a database table. */
public class ConvexTableEnumerator extends ConvexEnumerator {

	private final List<ACell[]> rows;
	private int position = -1;

	/**
	 * Creates an enumerator for a full table scan.
	 */
	public ConvexTableEnumerator(DatabaseView tables, String tableName) {
		TableView table = tables.getTableView(tableName);
		this.rows = table == null ? List.of() : collect(table, null);
	}

	/** Materialises the logical scan for the execution that a context belongs to, or null for none. */
	public static List<ACell[]> collect(TableView table, DataContext context) {
		// A component may have no estimate or a very large one.
		int capacity = (int) Math.clamp(table.getRowCount(), 0, 65536);
		List<ACell[]> result = new ArrayList<>(capacity);
		table.forEachRow(row -> {
			Cancellation.check(context);
			result.add(row.toCellArray());
		});
		return result;
	}

	@Override
	public boolean moveNext() {
		if (++position < rows.size()) {
			currentRow = rows.get(position);
			return true;
		}
		currentRow = null;
		return false;
	}

	@Override
	public void reset() {
		position = -1;
		currentRow = null;
	}
}
