package convex.lattice.cursor;

import java.util.ArrayList;
import java.util.Arrays;

import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.ADataStructure;
import convex.core.data.AHashMap;
import convex.core.data.AVector;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.util.Utils;
import convex.lattice.PathWriteException;

/** Read and write functions for a small, fixed selection of paths in one value. */
final class PathSelection {
	private final AVector<?>[] routes;
	private final ACell[][] keys;
	private final ArrayList<Alias> aliases=new ArrayList<>();

	/** Different keys can address the same Index slot, depending on the container in this snapshot. */
	private record Alias(ACell[] a,ACell[] b) {
		boolean overlaps(ACell source) {
			for (int i=0;i<Math.min(a.length,b.length);i++) {
				if (!(source instanceof ADataStructure<?> data)) return false;
				if (!Utils.equals(a[i],b[i]) && !(data instanceof Index<?,?> && sameSlot(a[i],b[i]))) return false;
				source=data.get(a[i]);
			}
			return true;
		}
	}

	private static boolean sameSlot(ACell a,ACell b) {
		return a instanceof ABlobLike<?> x && b instanceof ABlobLike<?> y && Index.keyMatch(x,y);
	}

	PathSelection(AVector<?>[] routes) {
		int n=routes.length;
		if (n==0) throw new IllegalArgumentException("Select at least one path");
		this.routes=routes.clone();
		keys=new ACell[n][];
		for (int i=0;i<n;i++) {
			ACell[] path=this.routes[i].toCellArray();
			if (path.length==0) throw new IllegalArgumentException("An empty path selects the whole value");
			for (int j=0;j<i;j++) {
				int length=Math.min(path.length,keys[j].length);
				int k=Arrays.mismatch(path,0,length,keys[j],0,length);
				if (k<0) throw new IllegalArgumentException("Selected paths must be disjoint");
				if (sameSlot(path[k],keys[j][k])) aliases.add(new Alias(path,keys[j]));
			}
			keys[i]=path;
		}
	}

	AHashMap<AVector<ACell>,ACell> read(ACell source) {
		for (int i=0;i<aliases.size();i++) {
			if (aliases.get(i).overlaps(source)) throw new IllegalArgumentException("Selected paths overlap in an Index");
		}
		AHashMap<AVector<ACell>,ACell> selected=Maps.empty();
		for (int i=0;i<routes.length;i++) {
			Object value=CursorValues.at(source,keys[i]);
			if (value!=ACursor.MISSING) selected=selected.assoc(routes[i],(ACell)value);
		}
		return selected;
	}

	<S extends ACell> S write(S source,AHashMap<AVector<ACell>,ACell> selected) {
		if (selected==null) throw new IllegalArgumentException("Expected a map of selected paths");
		S result=source;
		int present=0;
		for (int i=0;i<routes.length;i++) {
			var entry=selected.getEntry(routes[i]);
			Object old=CursorValues.at(source,keys[i]);
			if (old==ACursor.MISSING) {
				if (entry==null) continue;
				throw new PathWriteException("Cannot write an absent path",keys[i],keys[i].length-1);
			}
			if (entry==null) throw new IllegalArgumentException("Cannot remove a selected path");
			present++;
			ACell value=entry.getValue();
			if (Utils.equals(old,value)) continue;
			result=PathCursor.assocExisting(result,value,keys[i]);
			// A set membership write, for example, can remove the path.
			if (!Utils.equals(value,CursorValues.at(result,keys[i]))) {
				throw new IllegalArgumentException("Cannot represent the requested value at this path");
			}
		}
		if (selected.count()!=present) throw new IllegalArgumentException("Cannot write an unselected path");
		return result;
	}
}
