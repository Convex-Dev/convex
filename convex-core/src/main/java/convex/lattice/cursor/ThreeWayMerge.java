package convex.lattice.cursor;

import convex.core.data.ACell;

/**
 * Experimental. Reconciles a prepared value with the destination, given their common base.
 *
 * <p>The function handles all three cases. If own equals base, take other.
 * If other equals base, take own. If both changed, the policy decides, even
 * when both produced the same object. Publication can skip the function when
 * either input is the base by identity. Equal copies can reach the function.</p>
 *
 * <p>The function may run again on contention. It selects a value. Publication
 * then prefers the destination's cells at unchanged locations.</p>
 *
 * @param <V> Value type
 */
@FunctionalInterface
public interface ThreeWayMerge<V extends ACell> {

	/**
	 * @param base Value both sides last agreed on, or null if there was none
	 * @param own This side's value, built from base
	 * @param other The other side's value, which is held
	 * @return Reconciled value
	 */
	V merge(V base,V own,V other);
}
