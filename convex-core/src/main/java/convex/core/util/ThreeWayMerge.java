package convex.core.util;

/**
 * Selects a result given a common ancestor, a prepared edit and the current
 * destination. The caller defines when the function runs and what null means.
 *
 * @param <V> Value type
 */
@FunctionalInterface
public interface ThreeWayMerge<V> {
	V merge(V base,V own,V other);
}
