package convex.lattice;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.SignedData;
import convex.core.data.prim.CVMLong;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.cursor.ACursor;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.cursor.SignedCursor;
import convex.lattice.generic.SignedLattice;

/**
 * A child editing a private working value. Sync reconciles the child first,
 * then publishes a complete timestamped record through the destination's
 * optional signing boundary. Deliver incoming records to the containing
 * component. Only the owner of the draft should have access to its child.
 *
 * @param <R> Published record
 * @param <V> Working value
 * @param <C> Component editing the working value
 */
public final class TimestampedDraft<R extends ACell,V extends ACell,C extends ALatticeComponent<V>>
		extends ALatticeComponent<V> implements TransactionalComponent<V,TimestampedDraft<R,V,C>> {
	private final Publication<R,V> publication;
	private final Function<AForkableCursor<V>,C> factory;
	private final C component;

	/** An unsigned draft. */
	public TimestampedDraft(AForkableCursor<R> destination,TimestampedFormat<R,V> format,
			Supplier<CVMLong> clock,Function<AForkableCursor<V>,C> factory) {
		this(new Publication<>(destination,format,clock,null,null),factory);
	}

	/** A signed draft. Use the same record format for delivery and local publication. */
	public TimestampedDraft(SignedLattice<R> rule,ACursor<SignedData<R>> destination,
			Function<R,SignedData<R>> signer,TimestampedFormat<R,V> format,Supplier<CVMLong> clock,
			Function<AForkableCursor<V>,C> factory) {
		this(signed(rule,destination,signer,format,clock),factory);
	}

	private static <R extends ACell,V extends ACell> Publication<R,V> signed(SignedLattice<R> rule,
			ACursor<SignedData<R>> destination,Function<R,SignedData<R>> signer,
			TimestampedFormat<R,V> format,Supplier<CVMLong> clock) {
		var signing=new LazySignature<>(rule,signer);
		return new Publication<>(SignedCursor.create(destination,signing),format,clock,destination,signing);
	}

	private TimestampedDraft(Publication<R,V> publication,Function<AForkableCursor<V>,C> factory) {
		this(publication,publication.fork(),factory);
	}

	private TimestampedDraft(Publication<R,V> publication,AForkableCursor<V> storage,Function<AForkableCursor<V>,C> factory) {
		super(storage);
		this.publication=publication;
		this.factory=factory;
		var local=storage.workingView();
		component=Objects.requireNonNull(factory.apply(local));
		if (component.storage()!=local) throw new IllegalArgumentException("Bind the component directly to the supplied cursor");
	}

	/** Local edits to this child do not rebuild, stamp or sign a publication. */
	public C component() { return component; }

	/** Prepare a private record without publishing it or advancing the baseline. */
	public R record() {
		return publication.snapshot(storage.getOrDefault(null));
	}

	/** Sign the prepared record privately. A subsequent sync can reuse it. */
	public SignedData<R> signedValue() {
		if (publication.signing==null) throw new IllegalStateException("Unsigned draft");
		R record=record();
		if (record==null) return null;
		var held=publication.destination.getOrDefault(null);
		if (held!=null && Utils.equals(record,held.getValue()) && publication.signing.lattice.merge(null,held)!=null) return held;
		var signed=publication.signing.apply(record);
		if (signed==null) throw new IllegalStateException("No authorised signer available");
		return signed;
	}

	@Override public TimestampedDraft<R,V,C> rebind(AForkableCursor<V> cursor) {
		return new TimestampedDraft<>(publication,cursor,factory);
	}

	@Override public TimestampedDraft<R,V,C> fork() { return rebind(storage.fork()); }

	@Override protected V reconcile(V base,V own,V other) {
		return component.reconciler().merge(base,own,other);
	}

	@Override protected void syncChildren() { component.sync(); }

	@Override protected void persistChildren(Persister persister) throws IOException {
		component.persistChildren(persister);
	}

	// Only snapshots and publication touch this view. The child edits a plain working root.
	private static final class Publication<R extends ACell,V extends ACell> extends ATransformCursor<V,R> {
		private final TimestampedFormat<R,V> format;
		private final Supplier<CVMLong> clock;
		private final ACursor<SignedData<R>> destination;
		private final LazySignature<R> signing;
		private volatile R baseline;
		private volatile Prepared<R,V> prepared;

		Publication(ACursor<R> base,TimestampedFormat<R,V> format,Supplier<CVMLong> clock,
				ACursor<SignedData<R>> destination,LazySignature<R> signing) {
			super(base);
			this.format=Objects.requireNonNull(format);
			this.clock=format.selfStamped()?null:Objects.requireNonNull(clock);
			this.destination=destination;
			this.signing=signing;
		}

		@Override protected V view(R record) { return format.value(record); }

		// This cursor is private to one fork. It reads only at construction and on
		// successful installation. Retry attempts go through readForUpdate/view.
		// Keep the corresponding full record for snapshots of the private edits.
		@Override protected Object viewValue(R record) {
			V value=view(record);
			baseline=record;
			prepared=null;
			return value;
		}

		R snapshot(V value) {
			R previous=baseline;
			return Utils.equals(value,view(previous))?previous:write(previous,value);
		}

		@Override protected R write(R current,V value) {
			if (value==null) return null;
			if (format.selfStamped()) return format.publish(current,value,null);
			var last=prepared;
			if (last!=null && Utils.equals(last.previous,current) && Utils.equals(last.value,value)) return last.record;
			R result=format.publish(current,value,clock.get());
			prepared=new Prepared<>(current,value,result);
			return result;
		}
	}

	private record Prepared<R,V>(R previous,V value,R record) {}
}
