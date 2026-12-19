package convex.lattice.cursor;

import java.io.IOException;

import convex.core.data.ACell;
import convex.core.store.Persister;

/**
 * A cursor at a location that its first changed write constructs, with the
 * construction supplied by whoever makes it. While the location does not exist it
 * reads as its default value, or as absent where the default is null, including
 * where its source is absent; a stored nil is present. A changed write constructs
 * the location and anything missing on the way to it. A write that leaves the value
 * unchanged constructs nothing. Where the location cannot be constructed, every
 * write is refused, whatever its value. Reads never construct.
 *
 * <p>A component that supports lazily created children binds each child to one of
 * these within its own value, and keeps it internal.</p>
 *
 * @param <V> Value type at the location
 */
public abstract class ALazyCursor<V extends ACell> extends ATransformCursor<V,ACell> {

	private final V defaultValue;

	/**
	 * @param source Cursor holding the location
	 * @param defaultValue Value read while the location does not exist, or null to read as absent
	 */
	@SuppressWarnings("unchecked")
	protected ALazyCursor(ACursor<? extends ACell> source,V defaultValue) {
		super((ACursor<ACell>)source);
		this.defaultValue=defaultValue;
	}

	/**
	 * Finds this location in a source value. Never constructs.
	 *
	 * @param stored Source value, or null where the source is absent
	 * @return The location's value, including nil, or {@link #MISSING} where it does not exist
	 * @throws IllegalStateException If the source value cannot hold this location
	 */
	protected abstract Object locate(ACell stored);

	/**
	 * Places a value at this location, constructing what is missing on the way to it.
	 * Must be pure: atomic updates may retry it.
	 *
	 * @param stored Source value, or null where the source is absent
	 * @param value Value for the location, including nil
	 * @return Source value holding the value at this location
	 * @throws RuntimeException Where the location cannot be constructed
	 */
	protected abstract ACell construct(ACell stored,V value);

	@SuppressWarnings("unchecked")
	@Override protected final V view(ACell stored) {
		Object found=locate(stored);
		return (found==MISSING)?defaultValue:(V)found;
	}

	@Override protected final Object viewValue(ACell stored) {
		Object found=locate(stored);
		if (found!=MISSING) return found;
		return (defaultValue==null)?MISSING:defaultValue;
	}

	/** An absent source is a location that does not exist, so it reads as the default. */
	@Override final Object fromSource(Object stored) {
		return viewValue(CursorValues.orNull(stored));
	}

	/** Decide whether a missing entry can be created in this very container snapshot. */
	@SuppressWarnings("deprecation")
	@Override final ACell updateIn(Object stored,LocationUpdate<V> edit) {
		ACell current=CursorValues.orNull(stored);
		requireWritable(current);
		Object found=locateForWrite(current);
		if (found==MISSING) {
			V next=edit.at(defaultValue==null?MISSING:defaultValue);
			// Even a no-op must be refused if the location cannot be constructed.
			ACell replacement=construct(current,next);
			return matches(defaultValue,next)?current:replacement;
		}
		V previous=CursorValues.require(found);
		return writeIfChanged(current,previous,edit.apply(previous));
	}

	/** A readable field need not support a write through its container. */
	Object locateForWrite(ACell stored) { return locate(stored); }

	/** A location that cannot be constructed leaves nowhere to write, whatever the value. */
	@SuppressWarnings("unchecked")
	@Override protected final V readForUpdate(ACell stored) {
		Object found=locateForWrite(stored);
		if (found!=MISSING) return (V)found;
		construct(stored,defaultValue);
		return defaultValue;
	}

	@Override protected final ACell write(ACell current,V value) {
		return construct(current,value);
	}

	/**
	 * A location that does not exist holds nothing to persist, and persisting constructs
	 * none. A subclass whose {@link #construct} keeps the value held when given an equal
	 * one overrides this, to hold the persisted cells.
	 */
	@SuppressWarnings("unchecked")
	@Override protected ACell persistIn(ACell stored,Persister persister) throws IOException {
		Object found=locateForWrite(stored);
		if (found==MISSING || found==null) return stored;
		V value=(V)found;
		V persisted=persister.persist(value);
		return (persisted==value)?stored:construct(stored,persisted);
	}
}
