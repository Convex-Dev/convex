package convex.lattice;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Index;
import convex.lattice.cursor.AForkableCursor;

/**
 * Experimental view of a hash map or Index as typed children. The factory
 * receives the requested key and a live entry cursor. Bind each child to
 * that cursor and rebuild the view when rebinding the parent. The parent
 * retains responsibility for transactions, publication and merge.
 *
 * @param <K> Lookup key
 * @param <V> Stored entry value
 * @param <C> Child component, whose working value may differ from V
 */
public final class ComponentMap<K extends ACell,V extends ACell,C extends ALatticeComponent<?>> {
	private final AMapComponent<K,V,?> entries;
	private final BiFunction<K,AForkableCursor<V>,C> factory;

	private ComponentMap(AMapComponent<K,V,?> entries,BiFunction<K,AForkableCursor<V>,C> factory) {
		this.entries=entries;
		this.factory=Objects.requireNonNull(factory);
	}

	/** Bind children at hash-map keys, including nil. */
	public static <K extends ACell,V extends ACell,C extends ALatticeComponent<?>> ComponentMap<K,V,C> hashMap(
			AForkableCursor<AHashMap<K,V>> cursor,BiFunction<K,AForkableCursor<V>,C> factory) {
		return new ComponentMap<>(new MapComponent<>(cursor),factory);
	}

	/** Bind children at blob-like Index keys. Equivalent byte sequences address the same child. */
	public static <K extends ABlobLike<?>,V extends ACell,C extends ALatticeComponent<?>> ComponentMap<K,V,C> index(
			AForkableCursor<Index<K,V>> cursor,BiFunction<K,AForkableCursor<V>,C> factory) {
		return new ComponentMap<>(new IndexComponent<>(cursor),factory);
	}

	/** Bind on demand. A missing entry stays absent until a changed write through the child. */
	public C get(K key) { return factory.apply(key,entries.entry(key)); }

	/** A stored nil counts as present. */
	public boolean containsKey(K key) { return entries.containsKey(key); }
	public long size() { return entries.size(); }
	public boolean isEmpty() { return entries.isEmpty(); }

	/** Visit the keys of one snapshot, binding a live child at each stored key. */
	public void forEach(BiConsumer<? super K,? super C> action) {
		Objects.requireNonNull(action);
		var map=entries.get();
		// Visit entries directly so binding a child need not load its value.
		if (map!=null) map.reduceEntries((ignored,entry) -> {
			K key=entry.getKey();
			action.accept(key,get(key));
			return null;
		},null);
	}
}
