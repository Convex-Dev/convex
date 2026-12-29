package convex.core.data;

/**
 * An index with at most one match for each complete key, according to the
 * index's own key equivalence. A stored nil counts as one match. Shorter
 * prefixes may still match many values.
 *
 * <p>This is a read-only cardinality guarantee. It says nothing about how
 * writes handle duplicate keys or how many keys can share the same value.
 *
 * @param <K> Type of each key component
 * @param <V> Type of matching values
 */
public interface IUniqueIndex<K extends ACell,V extends ACell> extends IIndex<K,V> {
}
