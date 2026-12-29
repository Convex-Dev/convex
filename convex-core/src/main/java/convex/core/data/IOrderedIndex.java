package convex.core.data;

import java.util.Comparator;
import java.util.function.BiConsumer;

/**
 * An index ordered by its first key component. For a segmented index,
 * fixing a component with {@link ISegmentedIndex#getSubIndex} can expose an
 * ordered child with its own comparator for the next component.
 *
 * @param <K> Type of each key component
 * @param <V> Type of matching values
 */
public interface IOrderedIndex<K extends ACell,V extends ACell> extends IIndex<K,V> {

	/**
	 * The stable order of valid keys at this level. Comparison returns zero
	 * exactly when two keys select the same logical key or segment. The
	 * comparator may differ from natural ordering and Java equality.
	 */
	Comparator<? super K> comparator();

	/**
	 * Visits each match with its first key component in comparator order,
	 * including the lower bound and excluding the upper bound. Within each
	 * equivalent key, visits matches in the order of {@link #getMatches}.
	 * Bounds are keys, including nil if the index supports it. The visitor
	 * runs synchronously and exceptions propagate.
	 *
	 * @throws IllegalArgumentException if the lower bound follows the upper bound
	 */
	void forEachRange(K lower, K upper, BiConsumer<? super K,? super V> visitor);
}
