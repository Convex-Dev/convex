package convex.core.data;

import java.util.Collections;
import java.util.function.Consumer;

/**
 * Associative data structures are single-key indexes with at most one match.
 * Membership determines presence, even for a stored nil or false. A set
 * matches true for a member and has no match for a non-member.
 *
 * @param <K> Type of associative keys
 * @param <V> Type of associative values
 */
public interface IAssociative<K extends ACell,V extends ACell> extends ISingleIndex<K,V>, IUniqueIndex<K,V> {

	/** Gets the associated value, or the structure's missing value (nil or false). */
	V get(ACell key);

	/** Tests whether the key has an associated value. */
	boolean containsKey(ACell key);

	@Override
	default Iterable<V> getMatches(K key) {
		return containsKey(key) ? Collections.singletonList(get(key)) : Collections.emptyList();
	}

	@Override
	default void forEachMatch(K key, Consumer<? super V> visitor) {
		if (containsKey(key)) visitor.accept(get(key));
	}
}
