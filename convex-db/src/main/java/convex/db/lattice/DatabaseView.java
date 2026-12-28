package convex.db.lattice;

/**
 * The tables a database exposes to a reader. An application can implement this
 * on a lattice component or supply an adapter over its current transaction.
 * Names are resolved as stored. Looking up a table must not create it.
 */
public interface DatabaseView {

	/** Names visible to this reader. */
	String[] getTableNames();

	/**
	 * Opens a consistent view of a live table, or null if absent. Resolve anew
	 * for each execution so a prepared query follows the current transaction.
	 */
	TableView getTableView(String name);
}
