package convex.lattice.cursor;

import convex.core.data.ACell;
import convex.core.data.ADataStructure;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.ASequence;
import convex.core.data.ASet;
import convex.core.data.Cells;
import convex.core.data.Index;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBool;

/** Reads and comparisons of immutable cursor snapshots. */
final class CursorValues {
	private CursorValues() {}

	/**
	 * A differing child proves two maps unequal. Follow one edited path,
	 * skipping shared refs, to avoid hashing successive versions of a draft.
	 * If that path doesn't prove a change, compare the original values: the
	 * nodes also encode metadata and other branches may differ.
	 */
	static boolean sameValue(ACell held,ACell next) {
		if (held==next) return true;
		if (held instanceof AMap<?,?> a && next instanceof AMap<?,?> b && differentBranch(a,b)) return false;
		return Cells.equals(held,next);
	}

	private static boolean differentBranch(AMap<?,?> a,AMap<?,?> b) {
		path: while (a.getClass()==b.getClass() && (a instanceof Index<?,?> || a instanceof AHashMap<?,?>)) {
			if (a.count()!=b.count()) return true;
			if (Cells.cachedHash(a)!=null && Cells.cachedHash(b)!=null) return !a.equals(b);
			int n=a.getRefCount();
			if (n!=b.getRefCount()) return true;
			for (int i=0;i<n;i++) {
				var x=a.getRef(i);
				var y=b.getRef(i);
				if (x==y) continue;
				if (!x.isDirect() || !y.isDirect()) {
					// A soft ref can be compared by hash without reading the store.
					if (!x.equals(y)) return true;
					continue;
				}
				var left=x.getValue();
				var right=y.getValue();
				if (left==right) continue;
				if (left instanceof AMap<?,?> l && right instanceof AMap<?,?> r) {
					a=l;
					b=r;
					continue path;
				}
				if (!Cells.equals(left,right)) return true;
			}
			break;
		}
		return false;
	}

	@SuppressWarnings("unchecked")
	static <V extends ACell> V require(Object value) {
		if (value==ACursor.MISSING) throw new MissingValueException();
		return (V)value;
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
