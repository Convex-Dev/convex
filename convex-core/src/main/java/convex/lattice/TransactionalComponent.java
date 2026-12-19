package convex.lattice;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.util.ThreadUtils;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Transactions;

/**
 * Typed, atomic operations on a component's lattice subtree.
 *
 * <p>Callbacks receive an isolated component view. They may run more than once,
 * must use that view for all lattice changes, and must not perform external side
 * effects. Descendants share the private working state. Exceptions discard the
 * attempt. Successful completion means committed into this component's bound
 * storage. Live storage publishes into its enclosing state directly; a fork keeps
 * the commit in its working state until sync reconciles it with its publication
 * destination. Neither implies replication or durability.
 * Complete all draft work before returning from the callback. Retained views and
 * their forks remain independent storage; later edits do not change live state.</p>
 *
 * <p>Execution produces a transaction value and a return value. Commit applies any
 * required reconciliation and authoring, then atomically installs the resulting
 * state. {@link #transact} returns the callback's result from the execution whose
 * transaction value was used for the successful commit. These additional
 * transformations do not change the execution's return value. The result
 * records what the execution produced; it does not promise that its changes
 * survive reconciliation or later updates. The component's merge policy determines
 * which changes survive and must preserve any invariants it promises across merges.
 * {@link #execute} returns nothing. {@link #exclusive()} holds the storage
 * claim throughout the transaction and never retries the callback.</p>
 *
 * <p>Only an {@link ALatticeComponent} can be transactional. It opts in by declaring
 * this interface and refining {@link ALatticeComponent#rebind} to return its own
 * type; its bound storage comes from the base class, and any root will do. Application subclasses can opt in without changing their base class or introducing a component
 * registry. The engine is
 * {@link Transactions}; this interface adds the typed component view. Rebinding
 * rebuilds the component's editing views over the draft, so a stamp the component
 * builds over its storage applies within the draft. Authoring within bound storage,
 * such as a signing view or a stamp bound there, applies at each commit attempt. Commit uses
 * bound storage so editing views are not applied twice.</p>
 *
 * <p>Transactions do not invoke incoming merge. A run commits by this component's
 * {@link ALatticeComponent#reconcile(ACell,ACell,ACell)}, with the value it started
 * from as {@code base}, its value as {@code own} and the value as held as
 * {@code other}, as described in {@link Transactions}. A run commits with a
 * concurrent change wherever that merge reconciles them, so its result is valid by the
 * component's own rules. Where the merge throws a
 * {@link MergeConflictException}, as by default for a change on both sides, the
 * transaction reruns once under the claim. A write that changes the component's value
 * under its claim without passing through the claimed boundary, such as a
 * whole-container commit over a region, goes through the same merge, and a conflict
 * there fails the transaction. No lattice definition is required. Choose a component containing every value the operation reads or
 * writes, and obtain children from the callback's view. A transaction on an
 * existing fork commits only to that fork; publishing it remains a separate sync.</p>
 *
 * <p>A transaction on a child is isolated to that child's storage. A transaction on
 * a parent spans its children: those made on the callback's view write into the
 * draft, and a parent that manages children in forks of their own has them synced
 * into the draft, through {@link ALatticeComponent#syncChildren()}, after the
 * callback returns and before the transaction value commits.</p>
 *
 * @param <V> Lattice value type
 * @param <C> Domain component type supplied to callbacks
 */
public interface TransactionalComponent<V extends ACell,C> {

	/**
	 * Makes this component's counterpart over one attempt's private draft. See
	 * {@link ALatticeComponent#rebind} for what it does with state outside the cursor.
	 * Do not fork the supplied cursor: the transaction engine reads its completed
	 * value directly.
	 */
	C rebind(AForkableCursor<V> cursor);

	/**
	 * Applies domain operations atomically and returns the result of the run that
	 * committed. Runs optimistically and commits by this component's merge; if that merge
	 * finds a conflict with a change made meanwhile, the transaction takes the claim
	 * beneath its storage and finishes under it, so the callback runs at most twice.
	 * Changes elsewhere under the root never rerun it. Equality,
	 * rather than Java object identity, determines whether an input has changed or an
	 * operation leaves that input unchanged.
	 *
	 * @param <R> Result type
	 * @param action Domain operations on a private view, returning their result
	 * @return Result of the run that committed, computed before any merge at commit
	 * @throws convex.lattice.cursor.MissingValueException If this component's storage does not exist, before the callback runs
	 */
	default <R> R transact(Function<? super C,? extends R> action) {
		Objects.requireNonNull(action);
		return Transactions.transact(ALatticeComponent.boundStorage(this),draft -> {
			C view=rebind(draft);
			R result=action.apply(view);
			ALatticeComponent.completeDraft(view);
			return result;
		},ALatticeComponent.reconciler(this));
	}

	/**
	 * Applies domain operations atomically with no result, as {@link #transact}.
	 *
	 * @param action Domain operations on a private view
	 */
	default void execute(Consumer<? super C> action) {
		Objects.requireNonNull(action);
		Transactions.execute(ALatticeComponent.boundStorage(this),draft -> {
			C view=rebind(draft);
			action.accept(view);
			ALatticeComponent.completeDraft(view);
		},ALatticeComponent.reconciler(this));
	}

	/**
	 * Returns a read-only component whose transactions target this one's bound
	 * storage. Each callback runs at most once under the storage claim.
	 * Commit can still fail after the callback returns.
	 *
	 * @return Exclusive transactions on this component's state
	 */
	default ExclusiveComponent<V,C> exclusive() {
		return new ExclusiveComponent<>(ALatticeComponent.boundStorage(this),this::rebind,ALatticeComponent.reconciler(this));
	}

	/**
	 * Schedules {@link #transact} on the shared virtual executor. The future completes
	 * with the result after commit into bound storage, or exceptionally on failure.
	 * Cancellation does not undo a commit or guarantee that a running callback stops.
	 * No component owns a thread.
	 */
	default <R> CompletableFuture<R> transactAsync(Function<? super C,? extends R> action) {
		return transactAsync(action,ThreadUtils.getVirtualExecutor());
	}

	/** Uses a caller-supplied executor, including a direct executor if desired. */
	default <R> CompletableFuture<R> transactAsync(Function<? super C,? extends R> action, Executor executor) {
		Objects.requireNonNull(action);
		return CompletableFuture.supplyAsync(() -> transact(action),executor);
	}

	/** Schedules {@link #execute} on the shared virtual executor, as {@link #transactAsync(Function)}. */
	default CompletableFuture<Void> executeAsync(Consumer<? super C> action) {
		return executeAsync(action,ThreadUtils.getVirtualExecutor());
	}

	/** Uses a caller-supplied executor, including a direct executor if desired. */
	default CompletableFuture<Void> executeAsync(Consumer<? super C> action, Executor executor) {
		Objects.requireNonNull(action);
		return CompletableFuture.runAsync(() -> execute(action),executor);
	}
}
