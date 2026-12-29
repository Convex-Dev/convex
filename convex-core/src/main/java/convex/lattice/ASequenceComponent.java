package convex.lattice;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;

import convex.core.data.ACell;
import convex.core.data.ADataStructure;
import convex.core.data.ASequence;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.PathCursor;

/**
 * Children at zero-based positions in one sequence. A child follows its
 * position, including when insertion or removal changes the value there.
 * Bind it on demand to {@link #entry}, so it shares the editing view of
 * this instance, including on a fork, snapshot or transaction draft.
 *
 * <p>Absent or nil storage has size zero. Only explicit growth constructs
 * storage. Subclasses choose which structural edits to expose and supply
 * any merge, reconciliation or external path policy.</p>
 *
 * @param <V> Stored element type
 * @param <S> Sequence representation
 * @param <C> Child component type, whose working value may differ from V
 */
public abstract class ASequenceComponent<V extends ACell,S extends ASequence<V>,C extends ALatticeComponent<?>>
		extends ALatticeComponent<S> implements Iterable<C> {

	private final Class<? super S> representation;

	protected ASequenceComponent(AForkableCursor<S> cursor,Class<? super S> representation) {
		super(cursor);
		this.representation=representation;
	}

	/** Initial sequence for a growth operation, or throw to require explicit initialisation. May retry. */
	protected abstract S createContainer();

	/** Bind a child to this position. The position may currently be absent. */
	public abstract C get(long index);

	/**
	 * Live editing cursor for an existing or future position. A missing
	 * position reads as absent and refuses writes, including at the end.
	 * For mixed sequences the caller declares the expected element type.
	 */
	protected <T extends V> AForkableCursor<T> entry(long index) {
		if (index<0) throw new IndexOutOfBoundsException(index);
		return new PathCursor<T>(cursor(),CVMLong.create(index)) {
			@Override protected boolean acceptsContainer(ADataStructure<?> container,int i) {
				return representation.isInstance(container);
			}

			@SuppressWarnings("unchecked")
			@Override protected T view(ACell stored) {
				Object found=viewValue(stored);
				return found==MISSING?null:(T)found;
			}
		};
	}

	// Check the actual storage before generic cursor access can cast it to S.
	@SuppressWarnings("unchecked")
	private AForkableCursor<ACell> values() {
		return (AForkableCursor<ACell>)(AForkableCursor<?>)cursor();
	}

	@SuppressWarnings("unchecked")
	private S sequence(ACell stored) {
		if (stored==null) return null;
		if (!representation.isInstance(stored)) throw new IllegalStateException("Expected "+representation.getSimpleName()+" at this path");
		return (S)stored;
	}

	public long size() {
		S data=sequence(values().getOrDefault(null));
		return data==null?0:data.count();
	}

	public boolean isEmpty() { return size()==0; }

	/** Read a required position, including stored nil. */
	protected V getValue(long index) { return entry(index).get(); }

	/** Replace an existing position atomically and return its previous value. */
	protected V setValue(long index,V value) { return entry(index).getAndSet(value); }

	private S forGrowth(ACell stored) {
		S data=sequence(stored);
		return data==null?createContainer():data;
	}

	/** Add at the sequence's natural end and return the resulting size. */
	protected long conj(V value) {
		return sequence(values().updateAndGet(stored -> forGrowth(stored).conj(value))).count();
	}

	/** Insert before a position or at the end, shifting later positions right. */
	protected void insert(long index,V value) {
		values().update(stored -> {
			S data=forGrowth(stored);
			if (index<0 || index>data.count()) throw new IndexOutOfBoundsException(index);
			return insertAt(data,index,value);
		});
	}

	/** Insert into one checked snapshot. May retry. */
	protected abstract S insertAt(S data,long index,V value);

	/** Remove an existing position and return its value, shifting later positions left. */
	protected V remove(long index) {
		ACell before=values().getAndUpdate(stored -> {
			S data=sequence(stored);
			Objects.checkIndex(index,data==null?0:data.count());
			return removeAt(data,index);
		});
		return sequence(before).get(index);
	}

	/** Remove from one checked snapshot. May retry. */
	protected abstract S removeAt(S data,long index);

	/** Empty an existing sequence without creating absent storage. */
	protected void clear() {
		values().update(stored -> {
			S data=sequence(stored);
			return data==null || data.isEmpty()?stored:data.empty();
		});
	}

	/**
	 * Visit the positions in range when iteration starts, binding each child
	 * on demand. Children stay live. Iterate a snapshot for a consistent read.
	 */
	@Override public Iterator<C> iterator() {
		long end=size();
		return new Iterator<>() {
			private long index;
			@Override public boolean hasNext() { return index<end; }
			@Override public C next() {
				if (!hasNext()) throw new NoSuchElementException();
				return get(index++);
			}
		};
	}
}
