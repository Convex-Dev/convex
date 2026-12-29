package convex.core.lang.impl;

import convex.core.cvm.AFn;
import convex.core.data.ACell;
import convex.core.data.IRefFunction;
import convex.core.data.ISingleIndex;
import convex.core.data.IUniqueIndex;
import convex.core.exceptions.InvalidDataException;
import convex.core.lang.RT;

/**
 * Abstract base wrapper class for data structure lookup functions.
 * 
 * A non-canonical wrapper for a data value interpreted as a function.
 * As an index it takes one key and returns at most one match, including a
 * stored nil. An invalid or absent key has no matches. Optional defaults
 * and CVM errors belong to invocation alone.
 * 
 * @param <T> Type of function return value
 */
public abstract class ADataFn<T extends ACell> extends AFn<T> implements ISingleIndex<ACell,T>, IUniqueIndex<ACell,T> {

	@Override
	protected AFn<T> rebuildRefs(IRefFunction func) {
		// Rebuild the wrapped data structure, then wrap it as a function again
		return RT.castFunction(getCanonical().updateRefs(func));
	}

	@Override
	public boolean hasArity(int n) {
		return (n==1)||(n==2);
	}

	@Override
	public void validateCell() throws InvalidDataException {
		// nothing to do?
	}

	@Override
	public int encode(byte[] bs, int pos) {
		return getCanonical().encode(bs, pos);
	}

	@Override
	public int encodeRaw(byte[] bs, int pos) {
		return getCanonical().encodeRaw(bs, pos);
	}

	@Override
	public int calcHeaderLength() {
		// non-canonical: the canonical data value encodes
		return getCanonical().calcHeaderLength();
	}

	@Override
	public boolean isCanonical() {
		return false;
	}
	
	@Override
	public abstract ACell toCanonical();
	
	@Override
	public byte getTag() {
		return getCanonical().getTag();
	}

	/** Compares as the wrapped data value; the other side may be a wrapper too. */
	@Override
	public boolean equals(ACell a) {
		if (a==this) return true;
		if (a==null) return false;
		return getCanonical().equals(a.getCanonical());
	}
}
