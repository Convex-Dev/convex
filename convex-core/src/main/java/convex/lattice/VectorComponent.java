package convex.lattice;

import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.lattice.cursor.AForkableCursor;

/**
 * Vector with one factory for all positions. The factory binds a live child
 * to the supplied cursor. It is shared across rebindings and must not retain
 * children or capture the original storage.
 *
 * @param <V> Stored element type
 * @param <C> Child component type
 */
public final class VectorComponent<V extends ACell,C extends ALatticeComponent<?>>
		extends AVectorComponent<V,C> implements TransactionalComponent<AVector<V>,VectorComponent<V,C>> {

	private final Function<AForkableCursor<V>,C> factory;

	public VectorComponent(AForkableCursor<AVector<V>> cursor,Function<AForkableCursor<V>,C> factory) {
		super(cursor);
		this.factory=Objects.requireNonNull(factory);
	}

	@Override public C get(long index) { return factory.apply(entry(index)); }
	@Override public V getValue(long index) { return super.getValue(index); }
	@Override public V setValue(long index,V value) { return super.setValue(index,value); }
	@Override public long append(V value) { return super.append(value); }
	@Override public void insert(long index,V value) { super.insert(index,value); }
	@Override public V remove(long index) { return super.remove(index); }
	@Override public void clear() { super.clear(); }

	@Override public VectorComponent<V,C> rebind(AForkableCursor<AVector<V>> cursor) {
		return new VectorComponent<>(cursor,factory);
	}

	@Override public VectorComponent<V,C> snapshot() { return rebind(storage.snapshot()); }
	@Override public VectorComponent<V,C> fork() { return rebind(storage.fork()); }
}
