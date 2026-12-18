package convex.lattice.cursor;

import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.Maps;

/**
 * A prepared edit for a fork or transaction. Each attempt reconciles the same
 * edit with the current destination. Only a successful install publishes it.
 */
final class Publication<V extends ACell> implements UnaryOperator<V> {
	private final ThreeWayMerge<V> policy;
	final V base;
	final V own;

	Publication(V base,V own,ThreeWayMerge<V> policy) {
		this.base=base;
		this.own=own;
		this.policy=policy;
	}

	@Override public V apply(V other) {
		if (own==base) return other;
		// Even an edit based on the exact destination can contain equal copies.
		V selected=(other==base)?own:policy.merge(base,own,other);
		return Maps.preferRepresentation(other,selected);
	}
}
