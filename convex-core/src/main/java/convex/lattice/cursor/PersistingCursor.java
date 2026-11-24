package convex.lattice.cursor;

import java.io.IOException;
import java.util.Objects;

import convex.core.data.ACell;
import convex.core.exceptions.StoreException;
import convex.core.store.Persister;

/**
 * A same-type view which persists each changed write, so that its source always
 * holds a value whose cells the persister has stored. Reads are unchanged, and a
 * write that changes nothing persists nothing. As the destination of a fork it
 * persists once per commit, and the fork then holds the stored cells too.
 *
 * <p>The view writes its source within the source's atomic update, so a write that
 * retries persists again; cells already stored are found, not written again. A
 * persist that fails fails the write with a {@link StoreException} and changes
 * nothing. Placed beneath signing or stamping views, it persists the value as
 * stored, envelope and timestamp included. Storing cells retains no root and is
 * not a durability barrier.</p>
 *
 * @param <V> Value type
 */
public final class PersistingCursor<V extends ACell> extends ATransformCursor<V,V> {

	private final Persister persister;

	private PersistingCursor(ACursor<V> base,Persister persister) {
		super(base);
		this.persister=Objects.requireNonNull(persister,"Persister must not be null");
	}

	/**
	 * Wraps a cursor so that each changed write is persisted.
	 *
	 * @param <V> Value type
	 * @param base Cursor whose value this view reads and writes
	 * @param persister Writes cells and returns the equal, persisted value, such as {@code host::persist}
	 * @return View over the cursor which persists its writes
	 */
	public static <V extends ACell> PersistingCursor<V> create(ACursor<V> base,Persister persister) {
		return new PersistingCursor<>(base,persister);
	}

	@Override protected V view(V stored) { return stored; }

	@Override protected V write(V current,V value) {
		if (value==null) return null;
		try {
			return persister.persist(value);
		} catch (IOException e) {
			throw new StoreException("Unable to persist a written value",e);
		}
	}

	/** An explicit persist goes through the persister it names, not this view's own. */
	@Override protected V persistIn(V stored,Persister persister) throws IOException {
		return (stored==null)?null:persister.persist(stored);
	}
}
