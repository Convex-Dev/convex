package convex.lattice.cursor;

import convex.core.data.ACell;
import convex.core.data.ADataStructure;
import convex.core.data.ASequence;
import convex.core.data.ASet;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBool;

/** Presence-aware reads of one immutable snapshot, without allocating result objects. */
final class CursorValues {
	private CursorValues() {}

	@SuppressWarnings("unchecked")
	static <V extends ACell> V require(Object value) {
		if (value==ACursor.MISSING) throw new MissingValueException();
		return (V)value;
	}

	/** An absent location has no cell to put in working storage. */
	@SuppressWarnings("unchecked")
	static <V extends ACell> V orNull(Object value) {
		return value==ACursor.MISSING?null:(V)value;
	}

	static Object at(Object value,ACell[] path) {
		for (int i=0; i<path.length; i++) {
			if (!(value instanceof ADataStructure<?> data)) return ACursor.MISSING;
			value=child(data,path[i]);
		}
		return value;
	}

	static Object child(ADataStructure<?> data,ACell key) {
		if (data instanceof ASequence<?> sequence) {
			if (!AInteger.isLong(key)) return ACursor.MISSING;
			long index=((AInteger)key).longValue();
			if (index<0 || index>=sequence.count()) return ACursor.MISSING;
			return sequence.get(index);
		}
		ACell child=data.get(key);
		if (data instanceof ASet<?>) return CVMBool.FALSE.equals(child)?ACursor.MISSING:child;
		return (child==null && !data.containsKey(key))?ACursor.MISSING:child;
	}
}
