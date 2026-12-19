package convex.lattice;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ThreeWayMerge;
import convex.lattice.cursor.Transactions;

/**
 * Exclusive transactions on the storage of a {@link TransactionalComponent}.
 * Obtain this view with {@link TransactionalComponent#exclusive()}.
 *
 * <p>The transaction takes a local claim, reads the initial value, binds a
 * private draft and runs the callback before attempting commit. A failed
 * read or binding prevents execution. The callback runs at most once.
 * A failed commit cannot undo effects outside the draft.</p>
 *
 * <p><strong>Access.</strong> The view reads the source's bound value before
 * editing policies. Direct writes and sync throw
 * {@link convex.lattice.cursor.ReadOnlyCursorException}. The view also refuses
 * incoming merges, forks, persistence and non-empty paths. To change state
 * through this view, use a transaction. On a staged component it commits to
 * the working copy. Publishing it requires a separate sync.</p>
 *
 * <p><strong>Scope.</strong> The claim covers the nearest
 * {@link convex.lattice.cursor.BoundaryCursor} or root. Other threads must
 * wait to change the value through that boundary. Separate region claims
 * can run concurrently. A parent write may bypass a region claim. The source
 * component must reconcile such a change at commit or fail the transaction.</p>
 *
 * <p><strong>Claim order.</strong> Never wait for work that needs your claim.
 * Before a callback writes through another boundary, its thread must hold
 * the necessary claims. Claim a fork before its destination and a region
 * before its container. A thread may reacquire its own claim. Syncing a
 * captured fork publishes its current working value immediately. The draft
 * remains private and a later failure cannot undo that sync.</p>
 *
 * @param <V> Lattice value type
 * @param <C> Domain component type supplied to callbacks
 */
public final class ExclusiveComponent<V extends ACell,C> extends ALatticeComponent<V> {

	/** Bound storage of the source component, where commits go. */
	private final AForkableCursor<V> target;

	/** Binds the source's domain operations to each draft. */
	private final Function<? super AForkableCursor<V>,? extends C> binder;

	/** Reconciles a change under the claim made outside the draft, or null to fail instead. */
	private final ThreeWayMerge<V> merge;

	ExclusiveComponent(AForkableCursor<V> target,Function<? super AForkableCursor<V>,? extends C> binder,ThreeWayMerge<V> merge) {
		super(target.readOnly());
		this.target=target;
		this.binder=Objects.requireNonNull(binder);
		this.merge=merge;
	}

	/**
	 * Runs domain operations at most once on a private view under the storage
	 * claim and returns the callback's result only after a successful commit.
	 * Reconciliation does not recompute that result or guarantee that the transaction's
	 * changes survive; see {@link TransactionalComponent}.
	 *
	 * @param <R> Result type
	 * @param action Domain operations on a private view, returning their result
	 * @return Result of the callback, computed before any merge at commit
	 */
	public <R> R transact(Function<? super C,? extends R> action) {
		Objects.requireNonNull(action);
		return Transactions.transactExclusively(target,draft -> {
			C view=binder.apply(draft);
			R result=action.apply(view);
			completeDraft(view);
			return result;
		},merge);
	}

	/**
	 * Runs domain operations at most once with no result, as {@link #transact}.
	 *
	 * @param action Domain operations on a private view
	 */
	public void execute(Consumer<? super C> action) {
		Objects.requireNonNull(action);
		Transactions.executeExclusively(target,draft -> {
			C view=binder.apply(draft);
			action.accept(view);
			completeDraft(view);
		},merge);
	}
}
