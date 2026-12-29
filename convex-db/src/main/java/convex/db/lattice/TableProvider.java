package convex.db.lattice;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Set;

import convex.core.data.ACell;
import convex.db.calcite.DatabaseWriter.StatementChanges;
import convex.db.calcite.IndexDdl;
import convex.lattice.cursor.AForkableCursor;

/**
 * A self-contained table format in a {@link DatabaseComponent}. Providers
 * are supplied by the application, never loaded from stored class names.
 * Implementations must be safe to share between snapshots and drafts.
 *
 * @param <S> stored table state
 * @param <T> native table handle, private to one opening
 */
public interface TableProvider<S extends ACell,T> {
	/** Stable identifier including the format version. */
	String type();

	/**
	 * Bind without writing. A newly created table starts with nil state.
	 * Both cursors are read-only for reads and private to the same edit for
	 * writes. An edit can replace the definition as well as the state.
	 * Do not publish, retain the cursors or change any other component.
	 */
	T open(AForkableCursor<ACell> definition, AForkableCursor<S> state);

	/** Consistent logical rows. Keep physical index availability out of the binding. */
	TableView view(T table);

	/** All secondary names reserved by this table in the enclosing schema. */
	default Set<String> indexNames(T table) { return Set.of(); }

	/** Apply only the materialised row changes, maintaining existing indexes. This grant excludes DDL. */
	default long apply(T table, String name, StatementChanges changes) throws SQLException {
		throw new SQLFeatureNotSupportedException("No row writes for " + type(), "0A000");
	}

	/** Build the complete index. Return false only if the name already exists. */
	default boolean createIndex(T table, String name, List<IndexDdl.Column> columns, boolean unique) throws SQLException {
		throw new SQLFeatureNotSupportedException("No index creation for " + type(), "0A000");
	}

	/** Drop the named index, returning false if absent. */
	default boolean dropIndex(T table, String name) throws SQLException {
		throw new SQLFeatureNotSupportedException("No index removal for " + type(), "0A000");
	}
}
