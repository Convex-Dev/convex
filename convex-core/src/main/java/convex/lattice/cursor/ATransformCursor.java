package convex.lattice.cursor;

import java.io.IOException;
import java.util.Objects;
import java.util.function.BinaryOperator;
import java.util.function.UnaryOperator;

import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.ADataStructure;
import convex.core.data.Index;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.Watch;

/**
 * Atomic mutable view over another cursor. Subclasses read a view value and
 * rebuild source storage on a changed write; this class supplies the operations.
 * Unchanged writes preserve the source, including absent storage.
 *
 * <p>A transform behaves as any cursor does for its consumers. It is absent where it
 * finds no value: where its source is absent, or where its view finds nothing in a
 * stored value. A view that should hold a value when nothing is stored is a lazy
 * cursor with a default ({@link ALazyCursor}). A transform
 * creates no storage by default: its write receives null for absent storage, and
 * a navigating view refuses a missing entry or container with
 * {@link convex.lattice.PathWriteException}. A subclass whose definition knows how
 * to build its storage, as a default, an authoring view, a lazy cursor or a
 * component's projection does, builds it in its write.</p>
 *
 * <p>Read and write functions must be side-effect free and may run again on a
 * conflict. The read function must accept values produced by both this view and
 * its source's write policy. Writes must preserve unrelated source state.</p>
 *
 * @param <V> Viewed value type
 * @param <S> Source value type
 */
public abstract class ATransformCursor<V extends ACell,S extends ACell> extends AForkableCursor<V> {

	protected final ACursor<S> base;

	@Override public boolean isReadOnly() { return base.isReadOnly(); }

	protected ATransformCursor(ACursor<S> base) {
		this.base=Objects.requireNonNull(base);
	}

	/** Reads the view from source storage, including nil. */
	protected abstract V view(S stored);

	/**
	 * Reads presence and value from one stored source value; an absent source is
	 * absent here without this being called. A view that finds nothing at its place
	 * in the stored value returns {@link #MISSING}; otherwise it returns its value,
	 * including nil. Updates use {@link #readForUpdate} for their old value.
	 */
	protected Object viewValue(S stored) { return view(stored); }

	/**
	 * Rebuilds source storage for a changed view value, including nil.
	 * Reject invalid input here, before returning a replacement to the source.
	 * The result must be readable by {@link #view}, which can run after installation.
	 */
	protected abstract S write(S current,V value);

	@Override protected Claim claim() {
		return base.claim();
	}

	@Override public V get() { return CursorValues.require(readValue()); }

	@Override protected Object readValue() { return fromSource(base.readValue()); }

	@Override Watch onChange(WatchRoute route) {
		return base.onChange(WatchRoute.Step.project(this,route));
	}

	// All weak registrations through this cursor can share one projection read.
	private WatchRoute.WeakView weakView;

	final synchronized WatchRoute.WeakView weakView() {
		if (weakView==null) weakView=new WatchRoute.WeakView(this);
		return weakView;
	}

	/** Views of the same key with the same binding identity must read identically. */
	protected record WatchKey(ACell key,Object binding) {
		public WatchKey { Objects.requireNonNull(binding); }
	}

	/**
	 * The one map key this view reads, or null for a general projection.
	 * Use this cursor as the binding unless several views share a read policy.
	 * A key lets watches skip unrelated edits without bypassing validation.
	 */
	protected WatchKey watchKey() { return null; }

	@SuppressWarnings("unchecked")
	Object fromSource(Object stored) {
		return stored==MISSING?MISSING:viewValue((S)stored);
	}

	/** Propagate absence through views without projecting a fictitious nil. */
	@Override final Object updateLocation(LocationUpdate<V> edit,boolean readBack) {
		Object installed=base.updateLocation(stored -> updateIn(stored,edit),readBack);
		return readBack?fromSource(installed):null;
	}

	S updateIn(Object stored,LocationUpdate<V> edit) {
		if (stored==MISSING) {
			requireWritable(null);
			V next=edit.at(MISSING);
			return next==null?null:write(null,next);
		}
		S current=CursorValues.require(stored);
		V previous=checkedRead(current);
		return writeIfChanged(current,previous,edit.apply(previous));
	}

	final S writeIfChanged(S current,V previous,V next) {
		return matches(previous,next)?current:write(current,next);
	}

	/**
	 * @deprecated Override {@link #readForUpdate} to validate while reading the old value.
	 */
	@Deprecated(since="0.8.21")
	protected void requireWritable(S stored) {}

	/** Checks writability and reads the old value from one snapshot before user code runs. */
	protected V readForUpdate(S stored) { return view(stored); }

	private V checkedRead(S stored) {
		requireWritable(stored); // Preserve guards in subclasses compiled against 0.8.20.
		return readForUpdate(stored);
	}

	/**
	 * An Index lookup key can differ from the stored key. Switching an equal
	 * child to persisted cells must preserve the entire enclosing value.
	 */
	@SuppressWarnings("unchecked")
	protected static ACell assocChild(ADataStructure<?> parent,ACell key,ACell value) {
		if (parent instanceof Index<?,?> index) {
			var entries=(Index<ABlobLike<?>,ACell>)index;
			var entry=entries.getEntry(key);
			if (entry!=null) {
				ACell previous=entry.getValue();
				if (previous==value) return parent;
				if (Utils.equals(entry.getKey(),key) || Utils.equals(previous,value)) return entries.assocEntry(entry.withValue(value));
			}
		}
		return parent.assoc(key,value);
	}

	// A view can compute a fresh object on each read. Equal results must not
	// create lazy storage, sign again or acquire a new timestamp.
	@Override protected boolean matches(ACell actual,ACell expected) {
		return Utils.equals(actual,expected);
	}

	/** A path into the source uses the same matching rule as the source. */
	protected final boolean sourceMatches(ACell actual,ACell expected) {
		return base.matches(actual,expected);
	}

	/**
	 * Retain the object seen by the last attempt. Reading the old source again
	 * after publication can reload a soft ancestor and return an equal copy,
	 * making an identity CAS report failure after it actually wrote.
	 */
	private abstract class SourceUpdate implements UnaryOperator<S> {
		private V previous;

		abstract V next(V value);

		@Override public final S apply(S current) {
			previous=checkedRead(current);
			return writeIfChanged(current,previous,next(previous));
		}

		final V applyToSource() {
			base.getAndUpdate(this);
			return previous;
		}
	}

	private SourceUpdate sourceUpdate(UnaryOperator<V> action) {
		return new SourceUpdate() {
			@Override V next(V value) { return action.apply(value); }
		};
	}

	@Override public void set(V value) { getAndSet(value); }

	@Override public V getAndSet(V value) {
		return new SourceUpdate() {
			@Override V next(V ignored) { return value; }
		}.applyToSource();
	}

	@Override public V getAndUpdate(UnaryOperator<V> action) {
		return sourceUpdate(action).applyToSource();
	}

	@Override public V updateAndGet(UnaryOperator<V> action) {
		return view(base.updateAndGet(sourceUpdate(action)));
	}

	/**
	 * Persists the value this view reads, where it is: the cursor holding the source
	 * value switches to the persisted cells at this view's place and keeps the cells
	 * it holds everywhere else. No value changes and no claim is waited for. A view
	 * over a read-only cursor refuses.
	 *
	 * @param persister Writes cells and returns the equal, persisted value
	 * @return Value this view then reads, or null if it reads none
	 * @throws IOException If the persister fails
	 */
	@Override public V persist(Persister persister) throws IOException {
		S stored=base.persist(new Persister() {
			@SuppressWarnings("unchecked")
			@Override public <T extends ACell> T persist(T held) throws IOException {
				return (T)persistIn((S)held,persister);
			}
		});
		return (stored==null)?null:view(stored);
	}

	/**
	 * Returns source storage with the value this view reads from it replaced by the
	 * equal value the persister returns, or the storage as given where the view finds
	 * no value in it. The result equals the storage given: an implementation signs,
	 * stamps and constructs nothing.
	 *
	 * @param stored Source storage, or null
	 * @param persister Writes cells and returns the equal, persisted value
	 * @return Equal source storage holding the persisted cells
	 * @throws IOException If the persister fails
	 */
	protected S persistIn(S stored,Persister persister) throws IOException {
		if (stored==null || viewValue(stored)==MISSING) return stored;
		V value=checkedRead(stored);
		if (value==null) return stored;
		V persisted=persister.persist(value);
		return (persisted==value)?stored:write(stored,persisted);
	}

	@Override public V getAndAccumulate(V value,BinaryOperator<V> action) {
		return getAndUpdate(current -> action.apply(current,value));
	}

	@Override public V accumulateAndGet(V value,BinaryOperator<V> action) {
		return updateAndGet(current -> action.apply(current,value));
	}
}
