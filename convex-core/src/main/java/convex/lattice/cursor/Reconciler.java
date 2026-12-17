package convex.lattice.cursor;

import java.util.function.UnaryOperator;

import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Cells;
import convex.core.data.Index;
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

	/**
	 * Reconciles a local change ({@code base} → {@code own}) with the destination's
	 * current value ({@code other}).
	 *
	 * <ul>
	 *   <li>If {@code other == base}, returns {@code own} directly (fast path).</li>
	 *   <li>If {@code own} equals {@code base}, keeps {@code other}'s cells.</li>
	 *   <li>If {@code other} equals {@code base} (e.g. a persist swapped in soft cells),
	 *       rebuilds {@code own}'s differences onto {@code other}'s cells (#841).</li>
	 *   <li>Otherwise delegates to {@code merge}.</li>
	 * </ul>
	 */
	static <V extends ACell> V reconcile(V base,V own,V other,ThreeWayMerge<V> merge) {
		if (other==base) return own;
		if (own==base || Utils.equals(own,base)) return other;
		if (Utils.equals(other,base)) return reapply(other,own);
		return merge.merge(base,own,other);
	}

	/**
	 * Rebuilds {@code target} over {@code held} wherever both are structural maps
	 * ({@link AHashMap} or {@link Index}), skipping hash-equal branches in O(1) so
	 * unchanged subtrees keep {@code held}'s (persisted) cells. Always returns a
	 * value equal to {@code target}.
	 */
	@SuppressWarnings("unchecked")
	private static <V extends ACell> V reapply(V held,V target) {
		if (held==target) return held;
		if (held==null || target==null) return target;
		if (Cells.equals(held,target)) return held;
		if (held instanceof AHashMap<?,?> heldMap && target instanceof AHashMap<?,?> targetMap) {
			AHashMap<ACell,ACell> rebased=((AHashMap<ACell,ACell>)heldMap).mergeDifferences(
				(AHashMap<ACell,ACell>)targetMap,Reconciler::reapply);
			return Cells.equals(rebased,target)?(V)rebased:target;
		}
		if (held instanceof Index<?,?> heldIndex && target instanceof Index<?,?> targetIndex) {
			Index<ABlobLike<?>,ACell> rebased=((Index<ABlobLike<?>,ACell>)heldIndex).mergeDifferences(
				(Index<ABlobLike<?>,ACell>)targetIndex,Reconciler::reapply);
			return Cells.equals(rebased,target)?(V)rebased:target;
		}
		return target;
	}
}
