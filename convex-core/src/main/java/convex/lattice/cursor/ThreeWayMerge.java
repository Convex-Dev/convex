package convex.lattice.cursor;

import convex.core.data.ACell;

/**
 * Experimental. Local reconciliation policy for transaction commits and fork
 * publication. The three inputs describe a common starting point and two edits.
 *
 * <p>If one side equals {@code base} by value, take the other side. If both
 * changed, decide how to combine them or throw
 * {@link convex.lattice.MergeConflictException}. Even identical results can
 * represent two independent edits, such as two increments. Publication may
 * skip the function when a side is the base by identity. Equal copies can
 * reach the function.</p>
 *
 * <p>The container handles deletion. A null destination value represents
 * stored nil. Two independent creations have no common entry and receive
 * a null base.</p>
 *
 * <p>Use only the supplied snapshots and preserve the component's invariants.
 * A lost CAS discards the proposal and may call the function again with
 * the same base and working value. Publication prefers the destination's
 * cells at unchanged locations.</p>
 *
 * @param <V> Value type
 */
@FunctionalInterface
public interface ThreeWayMerge<V extends ACell> extends convex.core.util.ThreeWayMerge<V> {

	/**
	 * @param base Initial transaction value or fork baseline, or null if absent
	 * @param own Completed transaction draft or fork's working value
	 * @param other Current destination value
	 * @return Reconciled value
	 * @throws convex.lattice.MergeConflictException If the policy cannot combine the edits
	 */
	V merge(V base,V own,V other);
}
