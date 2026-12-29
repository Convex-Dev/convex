package convex.lattice;

import convex.core.data.ACell;
import convex.core.data.AList;
import convex.core.data.Lists;
import convex.lattice.cursor.AForkableCursor;

/**
 * List of child components. Implement {@link #get} using {@link #entry}
 * and expose the edits the domain permits. Use {@link ListComponent} to
 * supply a child factory and expose all edits.
 */
public abstract class AListComponent<V extends ACell,C extends ALatticeComponent<?>>
		extends ASequenceComponent<V,AList<V>,C> {

	protected AListComponent(AForkableCursor<AList<V>> cursor) { super(cursor,AList.class); }

	@Override protected AList<V> createContainer() { return Lists.empty(); }

	/** Insert at the head, shifting all existing positions right. */
	protected void prepend(V value) { conj(value); }

	@Override protected AList<V> insertAt(AList<V> data,long index,V value) {
		if (index==0) return data.cons(value);
		return AVectorComponent.insertInto(data.reversed(),data.count()-index,value).reversed();
	}

	@Override protected AList<V> removeAt(AList<V> data,long index) {
		if (index==0) return data.drop(1);
		return data.reversed().toVector().dissocAt(data.count()-1-index).reversed();
	}
}
