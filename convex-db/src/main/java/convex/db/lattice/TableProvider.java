package convex.db.lattice;

import java.util.Set;

import convex.core.data.ACell;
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
}
