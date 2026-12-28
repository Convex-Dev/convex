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
 * Atomic transactions on a component's bound storage.
 *
 * <p>Choose a component containing everything the operation reads and writes.
 * Use the children of the supplied draft and finish all work before returning.
 * Optimistic callbacks can run twice and must have no external effects.
 * {@link #exclusive()} takes a local claim and never retries the callback.
 * Either form can fail at commit.</p>
 *
 * <p><strong>Commit.</strong> A successful transaction installs one result
 * after reconciliation and authoring. A live component commits into its
 * enclosing state. A fork commits into its working copy until a separate
 * sync publishes it. Commit implies neither replication nor durability.
 * Later edits to a retained draft stay private.</p>
 *
 * <p><strong>Policy.</strong> Commit uses
 * {@link ALatticeComponent#reconcile(ACell,ACell,ACell)}. The engine does
 * not track individual reads. If the policy combines concurrent edits, the
 * component must preserve its invariants across the combined result, even
 * when the edits affect different children. A conflict during optimistic
 * commit triggers the retry rules in {@link Transactions}.</p>
 *
 * <p><strong>Binding.</strong> Implement this interface on an
 * {@link ALatticeComponent} and refine {@link #rebind} to return its domain
 * type. Rebuild editing views on the draft. Authoring within bound storage
 * runs at commit. Before commit, {@link ALatticeComponent#syncChildren()}
 * gathers any managed child forks created on the draft. Unpublished work
 * in the original component's children remains separate.</p>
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
	 * Returns the result computed by the callback whose draft committed.
	 * Execution is optimistic by default. Reconciliation can change the installed
	 * value without recomputing this result. A change outside this component
	 * cannot by itself cause the callback to run again.
	 *
	 * @param <R> Result type
	 * @param action Domain operations on a private view, returning their result
	 * @return Callback result computed before reconciliation
	 * @throws convex.lattice.cursor.MissingValueException If the initial read finds no value
	 *         or a changed draft loses its lazy entry before commit
	 */
	default <R> R transact(Function<? super C,? extends R> action) {
		return runTransaction(false,action);
	}

	/**
	 * All transaction forms call this once on the original component. Override
	 * it to coordinate work around the whole transaction. A call to
	 * {@code TransactionalComponent.super.runTransaction(exclusive,action)}
	 * handles draft binding, completion and commit, including any retries.
	 *
	 * @param <R> Result type
	 * @param exclusive If true, the component must claim before reading and run
	 *        the callback at most once. If false, it may run optimistically.
	 * @param action Domain operations on a private view
	 * @return Result of the callback whose draft committed
	 */
	default <R> R runTransaction(boolean exclusive,Function<? super C,? extends R> action) {
		Objects.requireNonNull(action);
		var component=ALatticeComponent.boundComponent(this);
		Function<AForkableCursor<V>,R> attempt=draft -> {
			C view=rebind(draft);
			R result=action.apply(view);
			if (view instanceof ALatticeComponent<?> draftComponent) draftComponent.syncChildren();
			return result;
		};
		return exclusive
			? Transactions.transactExclusively(component.storage,attempt,component.reconciler())
			: Transactions.transact(component.storage,attempt,component.reconciler());
	}

	/**
	 * Applies domain operations atomically with no result, as {@link #transact}.
	 *
	 * @param action Domain operations on a private view
	 */
	default void execute(Consumer<? super C> action) {
		transact(ALatticeComponent.withoutResult(action));
	}

	/**
	 * Returns a read-only component whose transactions target this one's bound
	 * storage. Each callback runs at most once under the storage claim.
	 * Commit can still fail after the callback returns.
	 *
	 * @return Exclusive transactions on this component's state
	 */
	default ExclusiveComponent<V,C> exclusive() {
		return new ExclusiveComponent<>(this);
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
