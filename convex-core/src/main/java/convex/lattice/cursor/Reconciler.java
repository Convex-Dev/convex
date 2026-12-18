package convex.lattice.cursor;

import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.Maps;
import convex.core.util.Utils;

/**
 * One side's change, reconciled with a destination that may have changed since the
 * base, as an update function the destination can retry. Each application is given
 * the destination's current value as {@code other}.
 *
 * @param <V> Value type
 */
final class Reconciler<V extends ACell> implements UnaryOperator<V> {
	private final ThreeWayMerge<V> merge;
	/** Destination value this side's change applies to: at first the one it started from, then the last one reconciled. */
	private V base;
	/** This side's value, then the last value reconciled for the destination. */
	private V own;

	/**
	 * @param base Destination value this side started from
	 * @param own This side's value
	 * @param merge Reconciliation where both sides changed
	 */
	Reconciler(V base,V own,ThreeWayMerge<V> merge) {
		this.base=base;
		this.own=own;
		this.merge=merge;
	}

	@Override public V apply(V other) {
		own=reconcile(base,own,other,merge);
		base=other;
		return own;
	}

	/** Select the value first. Even a proposal made against the exact base may contain equal copies. */
	static <V extends ACell> V reconcile(V base,V own,V other,ThreeWayMerge<V> merge) {
		if (own==base) return other;
		if (!Utils.equals(other,base)) {
			if (Utils.equals(own,base)) return other;
			// Both sides changed, even if they now agree. Only the policy can resolve this.
			own=merge.merge(base,own,other);
		}
		return Maps.preferRepresentation(other,own);
	}
}
