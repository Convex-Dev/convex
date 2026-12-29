package convex.core.data;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Read-only, single-key snapshot of associations in a caller-specified order.
 * The comparator defines both lookup equivalence and traversal order.
 * This Java-side index has no CVM encoding.
 *
 * @param <K> Type of keys
 * @param <V> Type of matching values
 */
public final class OrderedIndex<K extends ACell,V extends ACell>
		implements IOrderedIndex<K,V>, ISingleIndex<K,V>, IUniqueIndex<K,V> {

	// Store singleton results so a nil value and a miss take one tree lookup each.
	private final TreeMap<K,List<V>> entries;

	private OrderedIndex(Map<? extends K,? extends V> source, Comparator<? super K> comparator) {
		entries=new TreeMap<>(Objects.requireNonNull(comparator));
		source.forEach((key,value)->{
			if (entries.put(key,Collections.singletonList(value))!=null) {
				throw new IllegalArgumentException("Duplicate key under index comparator");
			}
		});
	}

	/**
	 * Copies the source associations into a new index. The comparator must
	 * give consistent results for the lifetime of the index.
	 * @throws IllegalArgumentException if two source keys compare equal
	 */
	public static <K extends ACell,V extends ACell> OrderedIndex<K,V> create(
			Map<? extends K,? extends V> source, Comparator<? super K> comparator) {
		return new OrderedIndex<>(source,comparator);
	}

	@Override
	public Comparator<? super K> comparator() {
		return entries.comparator();
	}

	@Override
	public Iterable<V> getMatches(K key) {
		return entries.getOrDefault(key,Collections.emptyList());
	}

	@Override
	public void forEachMatch(K key, Consumer<? super V> visitor) {
		var match=entries.get(key);
		if (match!=null) visitor.accept(match.get(0));
	}

	@Override
	public void forEachRange(K lower, K upper, BiConsumer<? super K,? super V> visitor) {
		entries.subMap(lower,upper).forEach((key,match)->visitor.accept(key,match.get(0)));
	}
}
