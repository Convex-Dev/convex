package convex.lattice;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.SignedData;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.cursor.ACursor;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.cursor.SignedCursor;
import convex.lattice.generic.SignedLattice;

/**
 * A child editing a complete private record. Sync reconciles the child first,
 * then publishes a complete timestamped record through the destination's
 * optional signing boundary. Deliver incoming records to the containing
 * component. Only the owner of the draft should have access to its child.
 *
 * @param <R> Published record
 * @param <C> Component editing the working value
 */
public final class TimestampedDraft<R extends ACell,C extends ALatticeComponent<R>>
		extends ALatticeComponent<R> implements TransactionalComponent<R,TimestampedDraft<R,C>> {
	private final Publication<R> publication;
	private final Function<AForkableCursor<R>,C> factory;
	private final C component;

	/** An unsigned draft. Use a checked stamp function or TimestampOrder::requireTimestamp. */
	public TimestampedDraft(AForkableCursor<R> destination,UnaryOperator<R> stamp,Function<AForkableCursor<R>,C> factory) {
		this(new Publication<>(destination,stamp,null,null),factory);
	}

	/** Stamps local changes before signing. The signed lattice handles delivery. */
	public TimestampedDraft(SignedLattice<R> rule,ACursor<SignedData<R>> destination,
			Function<R,SignedData<R>> signer,UnaryOperator<R> stamp,
			Function<AForkableCursor<R>,C> factory) {
		this(signed(rule,destination,signer,stamp),factory);
	}

	private static <R extends ACell> Publication<R> signed(SignedLattice<R> rule,
			ACursor<SignedData<R>> destination,Function<R,SignedData<R>> signer,
			UnaryOperator<R> stamp) {
		var signing=new LazySignature<>(rule,signer);
		return new Publication<>(SignedCursor.create(destination,signing),stamp,destination,signing);
	}

	private TimestampedDraft(Publication<R> publication,Function<AForkableCursor<R>,C> factory) {
		this(publication,publication.fork(),factory);
	}

	private TimestampedDraft(Publication<R> publication,AForkableCursor<R> storage,Function<AForkableCursor<R>,C> factory) {
		super(storage);
		this.publication=publication;
		this.factory=factory;
		component=bind(storage.workingView());
	}

	private C bind(AForkableCursor<R> local) {
		C component=Objects.requireNonNull(factory.apply(local));
		if (component.storage()!=local) throw new IllegalArgumentException("Bind the component directly to the supplied cursor");
		return component;
	}

	/**
	 * Capture the working component alone. The publication baseline, prepared
	 * record and signing destination belong to the live draft. Rebinding the
	 * draft itself would let subsequent syncs change the snapshot's record.
	 */
	@Override public C snapshot() { return bind(storage.snapshot()); }

	/** Edits to the private record do not invoke the publication clock or signer. */
	public C component() { return component; }

	/** Prepare a private record without publishing it or advancing the baseline. */
	public R record() {
		return publication.snapshot(storage.getOrDefault(null));
	}

	/** Sign the prepared record privately. A subsequent sync can reuse it. */
	public SignedData<R> signedValue() {
		if (publication.signing==null) throw new IllegalStateException("Unsigned draft");
		return publication.signing.snapshot(record(),publication.destination);
	}

	@Override public TimestampedDraft<R,C> rebind(AForkableCursor<R> cursor) {
		return new TimestampedDraft<>(publication,cursor,factory);
	}

	@Override public TimestampedDraft<R,C> fork() { return rebind(storage.fork()); }

	@Override protected R reconcile(R base,R own,R other) {
		return component.reconciler().merge(base,own,other);
	}

	@Override protected void syncChildren() { component.sync(); }

	@Override protected void persistChildren(Persister persister) throws IOException {
		component.persistChildren(persister);
	}

	// Only snapshots and publication touch this view. The child edits a plain working root.
	private static final class Publication<R extends ACell> extends ATransformCursor<R,R> {
		private final UnaryOperator<R> stamp;
		private final ACursor<SignedData<R>> destination;
		private final LazySignature<R> signing;
		private volatile R baseline;
		private volatile Prepared<R> prepared;

		Publication(ACursor<R> base,UnaryOperator<R> stamp,
				ACursor<SignedData<R>> destination,LazySignature<R> signing) {
			super(base);
			this.stamp=Objects.requireNonNull(stamp);
			this.destination=destination;
			this.signing=signing;
		}

		@Override protected R view(R record) { return record; }

		// This cursor is private to one fork. It reads only at construction and on
		// successful installation. Retry attempts go through readForUpdate/view.
		// Keep the corresponding full record for snapshots of the private edits.
		@Override protected Object viewValue(R record) {
			baseline=record;
			prepared=null;
			return record;
		}

		R snapshot(R value) {
			R previous=baseline;
			return Utils.equals(value,previous)?previous:write(previous,value);
		}

		@Override protected R write(R current,R value) {
			if (value==null) return null;
			var last=prepared;
			if (last!=null && Utils.equals(last.previous,current) && Utils.equals(last.value,value)) return last.record;
			R result=Objects.requireNonNull(stamp.apply(value),"Missing stamped record");
			prepared=new Prepared<>(current,value,result);
			return result;
		}
	}

	private record Prepared<R>(R previous,R value,R record) {}
}
