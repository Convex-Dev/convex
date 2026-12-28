package convex.lattice.cursor;

import convex.core.data.ACell;
import convex.core.data.Maps;
import convex.core.util.Utils;

/**
 * A prepared edit for a fork or transaction. Each attempt reconciles the same
 * edit with the current destination. Only a successful install publishes it.
 */
final class Publication<V extends ACell> implements ACursor.LocationUpdate<V> {
	private final ThreeWayMerge<V> policy;
	private final boolean creating;
	final V base;
	final V own;

	Publication(Object base,V own,ThreeWayMerge<V> policy) {
		this.creating=base==ACursor.MISSING;
		this.base=CursorValues.orNull(base);
		this.own=own;
		this.policy=policy;
	}

	@Override public V at(Object location) {
		if (location==ACursor.MISSING) {
			if (creating) return own;
			if (Utils.equals(own,base)) return null; // An unchanged draft leaves the deletion in place.
			throw new MissingValueException();
		}
		V other=CursorValues.require(location);
		if (own==base) return other;
		// Even an edit based on the exact destination can contain equal copies.
		// Two creations have no common entry, even if the destination now stores nil.
		V selected=(!creating && other==base)?own:policy.merge(base,own,other);
		return Maps.preferRepresentation(other,selected);
	}
}
