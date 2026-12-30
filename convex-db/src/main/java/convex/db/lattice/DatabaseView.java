package convex.db.lattice;

import java.util.function.Consumer;

import convex.core.data.ACell;

/**
 * The tables a database exposes to a reader. An application can implement this
 * on a lattice component or supply an adapter over its current transaction.
 * Names are resolved as stored. Looking up a table must not create it.
 */
public interface DatabaseView {
	/**
	 * Optional catalogue comparison within one provider family. Capture each
	 * side once. Visit each changed table record, including definition and
	 * index edits, in unspecified order. Row comparison is caller-driven.
	 */
	interface Differentiable<D extends DatabaseView> extends DatabaseView {
		void visitDifferences(D after, Consumer<TableChange> visitor);
	}

	/**
	 * Optional manual JDBC transactions. A fork supplies the same capabilities
	 * on isolated working state. Sync publishes only to the immediate parent.
	 * Rollback discards the fork. Read-only transactions use a fixed snapshot.
	 */
	interface Forkable extends DatabaseView {
		Forkable fork();
		ACell sync();
		boolean isReadOnly();
		@Override DatabaseView forQuery();
	}

	/**
	 * Read scope shared by the scans of one SELECT. A component over a common
	 * root can return a view of one atomic snapshot. By default the mount
	 * manages its own read scope.
	 */
	default DatabaseView forQuery() { return this; }

	/** Names visible to this reader. */
	String[] getTableNames();

	/**
	 * Opens a consistent view of a live table, or null if absent. Resolve anew
	 * for each execution so a prepared query follows the current transaction.
	 */
	TableView getTableView(String name);
}
