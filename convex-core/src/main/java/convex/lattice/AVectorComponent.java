package convex.lattice;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.lattice.cursor.AForkableCursor;

/**
 * Vector of child components. Implement {@link #get} using {@link #entry}
 * and expose the edits the domain permits. Use {@link VectorComponent} to
 * supply a child factory and expose all edits.
 */
public abstract class AVectorComponent<V extends ACell,C extends ALatticeComponent<?>>
		extends ASequenceComponent<V,AVector<V>,C> {

	protected AVectorComponent(AForkableCursor<AVector<V>> cursor) { super(cursor,AVector.class); }

	@Override protected AVector<V> createContainer() { return Vectors.empty(); }

	/** Append atomically and return the position assigned by the successful edit. */
	protected long append(V value) { return conj(value)-1; }

	@Override protected AVector<V> insertAt(AVector<V> data,long index,V value) {
		return insertInto(data,index,value);
	}

	static <V extends ACell> AVector<V> insertInto(AVector<V> data,long index,V value) {
		if (index==data.count()) return data.append(value);
		return data.slice(0,index).append(value).concat(data.slice(index));
	}

	@Override protected AVector<V> removeAt(AVector<V> data,long index) {
		// Normalise array slices before dissocAt, which indexes from the array start.
		return data.toVector().dissocAt(index);
	}
}
