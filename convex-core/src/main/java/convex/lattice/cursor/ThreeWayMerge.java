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
 * <p>The enclosing container handles removal. A destination of null means
 * stored nil. Two independently created entries have no common base, so
 * publication passes null for the base in that case.</p>
 *
 * <p>If installation fails, the function may run again with the same base and
 * own values and a new destination. The previous result is discarded.
 * Publication prefers the current destination's cells at unchanged locations.</p>
 *
 * @param <V> Value type
 */
@FunctionalInterface
public interface ThreeWayMerge<V extends ACell> extends convex.core.util.ThreeWayMerge<V> {

	/**
	 * @param base Value both sides last agreed on, or null if there was none
	 * @param own This side's value, built from base
	 * @param other The other side's value, which is held
	 * @return Reconciled value
	 */
	V merge(V base,V own,V other);
}
