package convex.core.data;

import java.util.Collections;
import java.util.Comparator;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Read-only view of an {@link Index} with fixed-width, concatenated key components.
 * Matches follow byte order. Only stored keys of the specified total length
 * participate. A nil or wrong-width query component matches nothing.
 *
 * <p>Each view covers one radix tree. An outer {@link ISegmentedIndex} can
 * return this view as a child, with a separate key budget at each level.
 *
 * @param <V> Type of matching values
 */
public final class SegmentedIndex<V extends ACell> implements ISegmentedIndex<ABlobLike<?>,V>,
		IUniqueIndex<ABlobLike<?>,V>, IOrderedIndex<ABlobLike<?>,V> {
	private final Index<? extends ABlobLike<?>,V> data;
	private final int[] ends;
	private final int first;
	private final ABlob prefix;

	private SegmentedIndex(Index<? extends ABlobLike<?>,V> data, int[] ends, int first, ABlob prefix) {
		this.data=data;
		this.ends=ends;
		this.first=first;
		this.prefix=prefix;
	}

	/**
	 * Views an existing index without scanning its entries.
	 * @param data Index containing packed keys
	 * @param widths One or more positive component widths in bytes, totalling at most 255
	 * @throws IllegalArgumentException if the layout is invalid
	 */
	public static <V extends ACell> SegmentedIndex<V> create(Index<? extends ABlobLike<?>,V> data, int... widths) {
		if (widths.length==0) throw new IllegalArgumentException("Expected at least one component");
		int[] ends=new int[widths.length];
		int total=0;
		for (int i=0;i<widths.length;i++) {
			int width=widths[i];
			if (width<=0 || width>Index.MAX_DEPTH/2-total) throw new IllegalArgumentException("Invalid segment width: "+width);
			total+=width;
			ends[i]=total;
		}
		return new SegmentedIndex<>(Objects.requireNonNull(data),ends,0,Blob.EMPTY);
	}

	@Override
	public int getArity() {
		return ends.length-first;
	}

	@Override
	public Comparator<ABlobLike<?>> comparator() {
		return AIndex.KEY_ORDER;
	}

	/** Both bounds must be the width of the current component. Visits its raw bytes. */
	@Override
	public void forEachRange(ABlobLike<?> lower, ABlobLike<?> upper, BiConsumer<? super ABlobLike<?>,? super V> visitor) {
		ABlob lo=pack(lower), hi=pack(upper);
		if (lo==null || hi==null) throw new IllegalArgumentException("Invalid segment bounds");
		if (comparator().compare(lower,upper)>0) throw new IllegalArgumentException("Reversed key range");
		data.slice(data.seek(lo),data.seek(hi)).forEach((k,v)->{
			if (k.count()==keyLength()) visitor.accept(k.toBlob().slice(prefix.count(),ends[first]),v);
		});
	}

	private int keyLength() {
		return ends[ends.length-1];
	}

	private ABlob pack(ABlobLike<?> key) {
		if (key==null || key.count()!=ends[first]-prefix.count()) return null;
		return prefix.append(key.toBlob());
	}

	// Copy directly into one packed key, skipping intermediate sub-index lookups.
	private ABlob pack(long n, ASequence<? extends ABlobLike<?>> sequence, ABlobLike<?>[] array) {
		if (n>getArity()) throw new IllegalArgumentException("Too many key components");
		if (n==0) return prefix;
		if (n==1) return pack(array==null ? sequence.get(0) : array[0]);
		byte[] bytes=new byte[ends[first+(int)n-1]];
		int pos=prefix.getBytes(bytes,0);
		for (int i=0;i<n;i++) {
			ABlobLike<?> key=array==null ? sequence.get(i) : array[i];
			if (key==null || key.count()!=ends[first+i]-pos) return null;
			pos=key.getBytes(bytes,pos);
		}
		return Blob.wrap(bytes);
	}

	private Index<? extends ABlobLike<?>,V> range(ABlob start) {
		if (start==prefix) return data;
		long lo=data.seek(start);
		// Increment the last non-FF byte and discard trailing FFs. An all-FF
		// prefix extends to the end of the index.
		byte[] upper=start.getBytes();
		int n=upper.length;
		while (n>0 && upper[n-1]==-1) n--;
		if (n==0) return data.slice(lo);
		upper[n-1]++;
		return data.slice(lo,data.seek(Blob.wrap(upper,0,n)));
	}

	@Override
	public SegmentedIndex<V> getSubIndex(ABlobLike<?> key) {
		if (getArity()==1) throw new IllegalStateException("No further segments");
		ABlob start=pack(key);
		if (start==null) return null;
		var selected=range(start);
		for (var entry:selected.entrySet()) {
			if (entry.getKey().count()==keyLength()) return new SegmentedIndex<>(selected,ends,first+1,start);
		}
		return null;
	}

	@Override
	public Iterable<V> getAllMatches() {
		return values(data);
	}

	private Iterable<V> values(Index<? extends ABlobLike<?>,V> range) {
		return ()->range.entrySet().stream().filter(e->e.getKey().count()==keyLength())
				.map(e->e.getValue()).iterator();
	}

	private MapEntry<?,V> exact(ABlob key) {
		// Beyond 255 bytes a longer stored key can alias the full query.
		var entry=data.getEntry(key);
		return entry!=null && entry.getKey().count()==keyLength() ? entry : null;
	}

	private Iterable<V> matches(ABlob key) {
		if (key==null) return Collections.emptyList();
		if (key.count()<keyLength()) return values(range(key));
		var entry=exact(key);
		return entry==null ? Collections.emptyList() : Collections.singletonList(entry.getValue());
	}

	private void visit(ABlob key, Consumer<? super V> visitor) {
		if (key==null) return;
		if (key.count()==keyLength()) {
			var entry=exact(key);
			if (entry!=null) visitor.accept(entry.getValue());
			return;
		}
		range(key).forEach((k,v)->{
			if (k.count()==keyLength()) visitor.accept(v);
		});
	}

	@Override
	public Iterable<V> getMatches(ABlobLike<?> key) {
		return matches(pack(key));
	}

	@Override
	public Iterable<V> getMatchesForKeys(ASequence<? extends ABlobLike<?>> keys) {
		return matches(pack(keys.count(),keys,null));
	}

	@Override
	public Iterable<V> getMatchesForKeys(ABlobLike<?>[] keys) {
		return matches(pack(keys.length,null,keys));
	}

	@Override
	public void forEachMatch(ABlobLike<?> key, Consumer<? super V> visitor) {
		visit(pack(key),visitor);
	}

	@Override
	public void forEachMatchKeys(ASequence<? extends ABlobLike<?>> keys, Consumer<? super V> visitor) {
		visit(pack(keys.count(),keys,null),visitor);
	}

	@Override
	public void forEachMatchKeys(ABlobLike<?>[] keys, Consumer<? super V> visitor) {
		visit(pack(keys.length,null,keys),visitor);
	}
}
