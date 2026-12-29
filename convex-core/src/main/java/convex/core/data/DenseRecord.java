package convex.core.data;

import java.util.Set;
import java.util.function.BiConsumer;

import convex.core.cvm.RecordFormat;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.data.type.AType;
import convex.core.data.type.Types;
import convex.core.exceptions.InvalidDataException;

/** Raw CAD3 fields keyed by their zero-based position in the encoded vector. */
public class DenseRecord extends ACAD3Record {

	protected final AVector<ACell> data;
	
	protected DenseRecord(byte tag, AVector<ACell> data) {
		super(tag,data.count());
		this.data=data;
	}
	
	@SuppressWarnings("unchecked")
	public static DenseRecord create(int tag,AVector<?> data) {
		if (data==null) return null;
		if (Tag.category(tag)!=Tag.DENSE_RECORD_BASE) return null; // not an extension value

		// The record is canonical, so it holds the canonical vector of its values
		return new DenseRecord((byte)tag,(AVector<ACell>) data.toVector());
	}
		
	@Override
	public int encodeRaw(byte[] bs, int pos) {
		return data.encodeRaw(bs, pos);
	}

	@Override
	public int calcHeaderLength() {
		// record tag stands in for the vector tag, then the raw data vector body
		return data.calcHeaderLength();
	}
	
	@Override
	public AType getType() {
		return Types.CAD3;
	}

	@Override
	public int getRefCount() {
		return data.getRefCount();
	}

	@Override
	public Ref<ACell> getRef(int i) {
		return data.getRef(i);
	}

	@Override
	public void validateStructure() throws InvalidDataException {
		// This cell's children are those of the vector it wraps
		data.validateStructure();
	}

	@Override
	public boolean equals(ACell a) {
		if (a==this) return true;
		if (a instanceof DenseRecord dr) {
			if (tag!=dr.tag) return false;
			return data.equals(dr.data); // same tag: equal exactly when the data vectors are
		}
		return super.equals(a); // another cell with a dense record tag
	}

	@Override
	protected ACell rebuildRefs(IRefFunction func) {
		AVector<ACell> newData=data.updateRefs(func);
		if (newData==data) return this;
		return new DenseRecord(tag,newData);
	}

	@Override
	public AVector<ACell> values() {
		return data;
	}
	
	@Override
	public ACell get(Keyword key) {
		// Field names belong to the application interpreting the record.
		return null;
	}

	@Override
	public RecordFormat getFormat() {
		// No format defined for dense records
		return null;
	}

	@Override
	public MapEntry<CVMLong, ACell> entryAt(long i) {
		if ((i<0)||(i>=count)) return null;
		return MapEntry.create(CVMLong.create(i), data.get(i));
	}

	@Override
	public MapEntry<CVMLong,ACell> getEntry(ACell key) {
		if (!AInteger.isLong(key)) return null;
		// Return the ordinal, even if the caller supplied an equal big integer.
		return entryAt(((AInteger)key).longValue());
	}

	@Override
	public AVector<CVMLong> getKeys() {
		AVector<CVMLong> keys=Vectors.empty();
		for (long i=0;i<count;i++) keys=keys.conj(CVMLong.create(i));
		return keys;
	}

	@Override
	public Set<CVMLong> keySet() {
		ASet<CVMLong> keys=Sets.empty();
		for (long i=0;i<count;i++) keys=keys.include(CVMLong.create(i));
		return keys;
	}

	@Override
	public void forEach(BiConsumer<? super CVMLong,? super ACell> action) {
		for (long i=0;i<count;i++) action.accept(CVMLong.create(i),data.get(i));
	}

	@Override
	public ACell get(ACell key) {
		return data.get(key);
	}

	@Override
	public boolean containsKey(ACell key) {
		return data.containsKey(key);
	}
}
