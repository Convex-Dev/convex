package convex.lattice;

import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AList;
import convex.lattice.cursor.AForkableCursor;

/**
 * List with one factory for all positions. The factory binds a live child
 * to the supplied cursor. It is shared across rebindings and must not retain
 * children or capture the original storage.
 *
 * @param <V> Stored element type
 * @param <C> Child component type
 */
public final class ListComponent<V extends ACell,C extends ALatticeComponent<?>>
		extends AListComponent<V,C> implements TransactionalComponent<AList<V>,ListComponent<V,C>> {

	private final Function<AForkableCursor<V>,C> factory;

	public ListComponent(AForkableCursor<AList<V>> cursor,Function<AForkableCursor<V>,C> factory) {
		super(cursor);
		this.factory=Objects.requireNonNull(factory);
	}

	@Override public C get(long index) { return factory.apply(entry(index)); }
	@Override public V getValue(long index) { return super.getValue(index); }
	@Override public V setValue(long index,V value) { return super.setValue(index,value); }
	@Override public void prepend(V value) { super.prepend(value); }
	@Override public void insert(long index,V value) { super.insert(index,value); }
	@Override public V remove(long index) { return super.remove(index); }
	@Override public void clear() { super.clear(); }

	@Override public ListComponent<V,C> rebind(AForkableCursor<AList<V>> cursor) {
		return new ListComponent<>(cursor,factory);
	}

	@Override public ListComponent<V,C> snapshot() { return rebind(storage.snapshot()); }
	@Override public ListComponent<V,C> fork() { return rebind(storage.fork()); }
}
