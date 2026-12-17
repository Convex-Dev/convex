package convex.lattice.cursor;

import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.Cells;
import convex.core.data.Index;
import convex.core.util.MergeFunction;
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
		if (!(held instanceof AHashMap<?,?> && target instanceof AHashMap<?,?>)
				&& !(held instanceof Index<?,?> && target instanceof Index<?,?>)) return target;
		AMap<ACell,ACell> from=(AMap<ACell,ACell>)held;
		AMap<ACell,ACell> to=(AMap<ACell,ACell>)target;
		var result=from.mergeDifferences(to,Reconciler::reapply);
		if (Cells.equals(result,to)) return (V)result;

		// mergeDifferences treats a null result as deletion. A changed leaf can
		// therefore lose even an unchanged nil entry. Walk only the remaining
		// differences, restoring explicit nils by key on the already rebased map.
		class RestoreNils implements MergeFunction<ACell> {
			AMap<ACell,ACell> repaired=result;
			@Override public ACell merge(ACell a,ACell b) { return a; }
			@Override public ACell merge(Object key,ACell a,ACell b) {
				ACell k=(ACell)key;
				if (b==null && to.containsKey(k)) {
					var existing=from.getEntry(k);
					repaired=(existing==null) ? repaired.assoc(k,null) : repaired.assocEntry(existing.withValue(null));
				}
				return a;
			}
		}
		var nils=new RestoreNils();
		result.mergeDifferences(to,nils);
		// Distinct Index keys may address the same slot without a value difference.
		return Cells.equals(nils.repaired,to)?(V)nils.repaired:target;
	}
}
