package convex.lattice;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.MapEntry;
import convex.core.util.Utils;
import convex.lattice.cursor.AForkableCursor;

/**
 * Atomic map operations for components to extend, without replication, signing or
 * timestamp policy. The operations are protected, so a subclass chooses which to
 * expose; {@link MapComponent} and {@link IndexComponent} expose them all.
 * Missing storage reads as null. Subclasses choose the container representation
 * and creation policy. Reads and no-op removals leave absent storage absent.
 * Direct puts and child edits use the same creation policy, preserving siblings.
 *
 * @param <K> Key type
 * @param <V> Entry value type
 * @param <M> Map representation
 */
public abstract class AMapComponent<K extends ACell,V extends ACell,M extends AMap<K,V>>
		extends AIndexComponent<K,V,M> {

	protected AMapComponent(AForkableCursor<M> cursor) { super(cursor); }

	/** Returns the map, including null for absent storage; rejects incompatible storage. */
	protected abstract M requireMap(ACell value);

	// Keep the AMap return types in the bytecode for existing compiled subclasses.
	@Override protected abstract M createContainer();
	@Override protected M get() { return super.get(); }

	@Override protected M requireContainer(ACell stored) { return requireMap(stored); }
	@Override protected MapEntry<K,V> findEntry(M map,K key) { return map.getEntry(key); }
	@Override protected long entryCount(M map) { return map.count(); }
	@Override protected AMap<K,V> emptyContainer(M map) { return map.empty(); }
	@Override protected AMap<K,V> dissoc(M map,K key) { return map.dissoc(key); }
	@Override protected AMap<K,V> assoc(M map,K key,V value) { return map.assoc(key,value); }

	@Override protected AMap<K,V> putValue(M map,K key,V value) {
		return map.update(key,(current,v) -> Utils.equals(current,v)?current:v,value);
	}
}
