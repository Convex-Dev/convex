package convex.lattice.cursor;

import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.Maps;

/**
 * The atomic update used by both a fork and a transaction. The supplied function
 * selects the value. Publication preserves the destination's representation and
 * records which changes the next attempt has already seen.
 */
final class Publication<V extends ACell> implements UnaryOperator<V> {
	private final ThreeWayMerge<V> policy;
	V base;
	V own;

	Publication(V base,V own,ThreeWayMerge<V> policy) {
		this.base=base;
		this.own=own;
		this.policy=policy;
	}

	@Override public V apply(V other) {
		if (own==base) return other;
		// Even an edit based on the exact destination can contain equal copies.
		V selected=(other==base)?own:policy.merge(base,own,other);
		own=Maps.preferRepresentation(other,selected);
		base=other;
		return own;
	}
}
