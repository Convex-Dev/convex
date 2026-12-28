package convex.lattice.cursor;

import java.util.Arrays;
import java.util.Objects;

import convex.core.data.ACell;
import convex.core.data.ADataStructure;
import convex.core.data.ARecord;
import convex.core.data.SignedData;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.PathWriteException;
import convex.lattice.Watch;

/**
 * A cursor that navigates to a path within a base cursor's value.
 *
 * <p>Required reads throw for absence, including unresolvable paths; a stored nil remains
 * nil. Optional reads handle absence explicitly. Changed writes rebuild existing ancestors.
 * Any write where the entry does not exist, or to a container that cannot hold its key,
 * throws {@link convex.lattice.PathWriteException} at that key.
 * Generic record fields are read-only. Use a typed projection to rebuild a record.
 * Update functions receive the actual value, including null.
 * Atomic operations, unchanged-write handling and claims come from
 * {@link ATransformCursor}.</p>
 *
 * @param <V> Type of cursor values at the path location
 */
public class PathCursor<V extends ACell> extends ATransformCursor<V,ACell> {

	private final ACell[] path;

	public PathCursor(ACursor<?> base, ACell... path) {
		this(base,path,0,path.length);
	}

	/** Creates a view owning a copy of the keys in {@code [start,end)}. */
	@SuppressWarnings("unchecked")
	public PathCursor(ACursor<?> base,ACell[] path,int start,int end) {
		super((ACursor<ACell>)base);
		Objects.checkFromToIndex(start,end,path.length);
		this.path=Arrays.copyOfRange(path,start,end);
	}

	public static <T extends ACell,V extends ACell> PathCursor<T> create(ACursor<V> base,ACell[] path) {
		return new PathCursor<>(base,path);
	}

	@Override Watch onChange(WatchRoute route,WatchRoute.Delivery delivery) {
		// Subclasses can restrict containers or supply their own read semantics.
		if (getClass()!=PathCursor.class) return super.onChange(route,delivery);
		for (int i=path.length-1;i>=0;i--) {
			route=WatchRoute.Step.path(path[i],route);
		}
		return base.onChange(route,delivery);
	}

	@Override protected boolean matches(ACell actual,ACell expected) {
		return sourceMatches(actual,expected);
	}

	/** A resolved path may bind a key to a particular kind of container. */
	protected boolean acceptsContainer(ADataStructure<?> container,int i) {
		return true;
	}

	@Override protected Object viewValue(ACell stored) {
		return readPath(stored,false);
	}

	/** After publication a write may have removed the entry, e.g. a set membership. */
	@Override protected V view(ACell stored) {
		return RT.getIn(stored,path);
	}

	@SuppressWarnings("unchecked")
	@Override protected V readForUpdate(ACell stored) {
		return (V)readPath(stored,true);
	}

	/** A plain path still requires its first container when a lazy source disappears. */
	@Override ACell updateIn(Object stored,LocationUpdate<V> edit) {
		if (stored==MISSING && path.length>0) throw missingSource(path);
		return super.updateIn(stored,edit);
	}

	/** Validate on the way down. Only a changed write needs to rebuild the path. */
	private Object readPath(ACell current,boolean writing) {
		for (int i=0; i<path.length; i++) {
			ADataStructure<?> container;
			if (writing) container=writableContainer(current,path,i);
			else if (current instanceof ADataStructure<?> data) container=data;
			else return MISSING;
			if (!acceptsContainer(container,i)) {
				if (!writing) return MISSING;
				throw new PathWriteException("Cannot write the key: its container is no longer the kind it was resolved against",path,i);
			}
			Object found=CursorValues.child(container,path[i]);
			if (found==MISSING) {
				if (!writing) return MISSING;
				if (i==path.length-1) throw new PathWriteException("Cannot write an entry that does not exist",path,i);
				// The next key identifies the absent container in the error.
				current=null;
			} else {
				current=(ACell)found;
			}
		}
		return current;
	}

	/** Associates through existing containers, preserving sibling values. */
	@Override protected ACell write(ACell current,V value) {
		return assocExisting(current,value,path);
	}

	/**
	 * Writes a value at a path through existing containers, creating none. An empty
	 * path returns the value; a write that changes nothing returns {@code data} itself.
	 *
	 * @param <T> Return type
	 * @param data Value holding the path
	 * @param value Value to write at the end of the path
	 * @param keys Path of keys to navigate
	 * @return Updated value
	 * @throws PathWriteException If a container is absent, is not a data structure or
	 *         cannot hold its key
	 * @throws IllegalArgumentException If a container is a signed envelope
	 * @throws ReadOnlyCursorException If a container is another record
	 */
	@SuppressWarnings("unchecked")
	public static <T extends ACell> T assocExisting(ACell data,ACell value,ACell... keys) {
		return (T)((keys.length==0)?value:assocExisting(data,value,keys,0));
	}

	/**
	 * Descends to depth {@code i}, then rebuilds on the way back up. Each level's
	 * {@link #assocChild} returns the existing structure when the child below it did not
	 * change, so a no-op write allocates nothing.
	 */
	private static ACell assocExisting(ACell data,ACell value,ACell[] keys,int i) {
		ADataStructure<?> struct=writableContainer(data,keys,i);
		ACell key=keys[i];
		ACell child=(i==keys.length-1)?value:assocExisting(struct.get(key),value,keys,i+1);
		ACell updated=assocChild(struct,key,child);
		// A container refuses an unsupported key with null. Never install that null in its parent.
		if (updated==null) throw new PathWriteException(
			"Cannot write the key: "+Utils.getClassName(struct)+" cannot hold it",keys,i);
		return updated;
	}

	private static PathWriteException missingSource(ACell[] keys) {
		return new PathWriteException("Cannot write through an absent value: no empty value is known for this position",keys,0);
	}

	private static ADataStructure<?> writableContainer(ACell data,ACell[] keys,int i) {
		if (data==null) {
			if (i==0) throw missingSource(keys);
			throw new PathWriteException(
				"Cannot write through an absent container: its type is unknown here; supply component construction logic",keys,i);
		}
		if (data instanceof SignedData) {
			// A signed envelope is a record, so it would otherwise degrade to a plain map
			// with the signature lost. Writes below an owner's slot go through the
			// SignedCursor the owning component wraps around it, never through here.
			throw new IllegalArgumentException(
				"Cannot write through a signed envelope at depth "+i+": wrap the owner's slot with SignedCursor.create");
		}
		// ARecord.assoc converts the record to a map. Only a type-specific
		// write can rebuild it while preserving the record's invariants.
		if (data instanceof ARecord<?,?>) throw new ReadOnlyCursorException();
		if (!(data instanceof ADataStructure<?> struct)) {
			throw new PathWriteException(
				"Cannot write a key into "+Utils.getClassName(data)+", which is not a data structure",keys,i);
		}
		return struct;
	}
}
