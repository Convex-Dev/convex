package convex.lattice;

import java.io.IOException;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ProjectionCursor;

/**
 * Gives a child a writable projection of a record. Only the projected value
 * is editable here. For concurrent edits the child reconciles that value and
 * the writer places it back into the current destination record.
 *
 * <p>The read and write functions follow {@link ProjectionCursor}'s contract,
 * including construction from nil. Both may run on each edit. Fork the child
 * to batch several operations into one write to the record.</p>
 *
 * @param <R> Complete record
 * @param <V> Projected value
 * @param <C> Component editing the projection
 */
public final class ProjectedComponent<R extends ACell,V extends ACell,C extends ALatticeComponent<V>>
		extends ALatticeComponent<R> {
	private final Function<R,V> read;
	private final BiFunction<R,V,R> write;
	private final Function<AForkableCursor<V>,C> factory;
	private final C child;

	public ProjectedComponent(AForkableCursor<R> storage,Function<R,V> read,BiFunction<R,V,R> write,
			Function<AForkableCursor<V>,C> factory) {
		super(storage);
		this.read=Objects.requireNonNull(read);
		this.write=Objects.requireNonNull(write);
		this.factory=Objects.requireNonNull(factory);
		var view=ProjectionCursor.create(storage.workingView(),read,this::replace);
		child=Objects.requireNonNull(factory.apply(view));
		if (child.storage()!=view) throw new IllegalArgumentException("Bind the component directly to the supplied cursor");
	}

	/** Returns the child bound to this record's projection. */
	public C component() { return child; }

	private R replace(R record,V value) {
		R result=write.apply(record,value);
		if (!Utils.equals(value,read.apply(result))) throw new IllegalArgumentException("Projection did not retain its value");
		return result;
	}

	@Override protected R reconcile(R base,R own,R other) {
		V current=read.apply(other);
		V merged=child.reconciler().merge(read.apply(base),read.apply(own),current);
		return Utils.equals(current,merged)?other:replace(other,merged);
	}

	@Override public ProjectedComponent<R,V,C> rebind(AForkableCursor<R> cursor) {
		return new ProjectedComponent<>(cursor,read,write,factory);
	}

	@Override public ProjectedComponent<R,V,C> fork() { return rebind(storage.fork()); }

	@Override protected void syncChildren() { child.sync(); }

	@Override protected void persistChildren(Persister persister) throws IOException {
		child.persistChildren(persister);
	}
}
