package convex.lattice.cursor;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.util.Utils;
import convex.lattice.MergeConflictException;

/**
 * Atomic subtree transactions over a cursor: run a callback against a private draft
 * of the cursor's value, then commit into that cursor's storage. A commit into a
 * fork updates its working state; syncing the fork to its destination is separate.
 *
 * <p>The callback receives a cursor instead of a bare value, so it can navigate, wrap
 * boundaries and write through descendants exactly as it would against the live
 * tree. A transaction starts with a required read of the cursor, so its location
 * must exist. If the entry disappears before commit, an edit fails without
 * invoking the value merge. A lazy view with a default still has a value.
 * The draft uses independent, thread-safe root storage. Complete all work contributing to the transaction before
 * returning from the callback; later edits only change the retained draft.
 * Typed domain transactions build on this in
 * {@code TransactionalComponent}.</p>
 *
 * <p>Execution produces a transaction value and a return value. Commit applies any
 * required reconciliation and authoring, then atomically installs the resulting
 * state. {@code transact} returns the callback's result from the execution whose
 * transaction value was used for the successful commit; {@code execute} returns
 * nothing. These additional transformations do not change the execution's return
 * value. The transaction value need not be separately visible in storage before
 * these transformations. The result records what the execution produced, without
 * promising that its changes survive reconciliation or later updates.</p>
 *
 * <p>Optimistic execution is the fast path for transactions that do not collide. A
 * change elsewhere under the root never reruns a callback: its finished result is
 * applied to the new root. A commit is a three-way merge of the value the run started
 * from, the run's value and the value as held, which may be persisted since, as
 * {@code base}, {@code own} and {@code other}. Given a {@link ThreeWayMerge}, the run
 * commits with a concurrent change wherever that merge reconciles them. Without one the
 * merge is strict: the run commits if the held value is unchanged, and a run that
 * changed nothing commits whatever changed meanwhile, as of the value it read. When the merge throws {@link MergeConflictException}, the
 * transaction takes the {@link Claim} beneath its cursor (see {@link ACursor#claim})
 * and finishes under it. Claims on the same boundary run one at a time, and a callback
 * runs at most twice.</p>
 *
 * <p>{@link #transactExclusively} takes the claim before the initial read and
 * never retries the callback. A failed read prevents the callback from running.
 * If a read-only cursor holds a value, the callback runs and the cursor then
 * refuses the commit, even for an unchanged draft. A failed commit cannot undo
 * effects outside the draft.</p>
 *
 * <p>Under a {@link BoundaryCursor}, a write that does not pass through the boundary
 * can still change the value while it is claimed, and so can the claiming thread, as
 * an exclusive callback may. The transaction then commits by the same merge, and
 * fails if that merge refuses the change. Without a merge, it fails rather than
 * overwrite the change.</p>
 */
public final class Transactions {

	private Transactions() {}

	/**
	 * Runs an isolated subtree transaction and returns the committed run's result. An
	 * equal input reuses the computed run; a no-op commits as a write that changes
	 * nothing. The callback may repeat; external side effects and
	 * writes outside the supplied draft are not permitted. Exceptions discard the
	 * private state. A change under the claim that did not pass through it makes the
	 * transaction fail.
	 *
	 * @param <V> Value type
	 * @param <R> Result type
	 * @param cursor Cursor whose value the transaction updates
	 * @param action Operations on a private draft, completed before the callback returns
	 * @return Result of the run that committed
	 * @throws MissingValueException If the initial read finds no value or a changed draft loses its lazy entry
	 */
	public static <V extends ACell,R> R transact(AForkableCursor<V> cursor, Function<? super AForkableCursor<V>,? extends R> action) {
		return transact(cursor,action,null);
	}

	/**
	 * Runs an isolated subtree transaction as {@link #transact(AForkableCursor,Function)},
	 * committing its run by a merge with any concurrent change, including a change under
	 * the claim that did not pass through it, and returns the committed run's result.
	 *
	 * @param <V> Value type
	 * @param <R> Result type
	 * @param cursor Cursor whose value the transaction updates
	 * @param action Operations on a private draft, completed before the callback returns
	 * @param merge Reconciliation of the value the run started from, its value and the changed value, as base, own and other, throwing {@link MergeConflictException} where they conflict; or null for the strict merge
	 * @return Result of the run that committed, computed before any merge at commit
	 * @throws MissingValueException If the initial read finds no value or a changed draft loses its lazy entry
	 */
	public static <V extends ACell,R> R transact(AForkableCursor<V> cursor, Function<? super AForkableCursor<V>,? extends R> action, ThreeWayMerge<V> merge) {
		Objects.requireNonNull(cursor);
		Objects.requireNonNull(action);
		V base=cursor.get();
		var draft=Root.create(base);
		R output=action.apply(draft);
		Publication<V> edit=new Publication<>(base,draft.get(),merge!=null?merge:(b,o,d) -> strict(b,o,d,false));
		try {
			// Even a no-op must be refused on a cursor that cannot be written.
			cursor.updateLocation(edit);
			return output;
		} catch (MergeConflictException e) {
			return commitClaimed(cursor,action,merge,edit,output);
		}
	}

	/**
	 * Runs an isolated subtree transaction with no result, as {@link #transact(AForkableCursor,Function)}.
	 *
	 * @param <V> Value type
	 * @param cursor Cursor whose value the transaction updates
	 * @param action Operations on a private draft, completed before the callback returns
	 */
	public static <V extends ACell> void execute(AForkableCursor<V> cursor, Consumer<? super AForkableCursor<V>> action) {
		execute(cursor,action,null);
	}

	/**
	 * Runs an isolated subtree transaction with no result, as {@link #transact(AForkableCursor,Function,ThreeWayMerge)}.
	 *
	 * @param <V> Value type
	 * @param cursor Cursor whose value the transaction updates
	 * @param action Operations on a private draft, completed before the callback returns
	 * @param merge Reconciliation of the value the run started from, its value and the changed value, as base, own and other, throwing {@link MergeConflictException} where they conflict; or null for the strict merge
	 */
	public static <V extends ACell> void execute(AForkableCursor<V> cursor, Consumer<? super AForkableCursor<V>> action, ThreeWayMerge<V> merge) {
		Objects.requireNonNull(action);
		transact(cursor,draft -> {
			action.accept(draft);
			return null;
		},merge);
	}

	/**
	 * Runs the callback at most once under the claim beneath this cursor (see
	 * {@link ACursor#claim}) and returns its result only after a successful commit.
	 * Other threads wait for the claim to be released before they can change the
	 * value through that boundary or claim it. A conflicting change outside the
	 * draft can prevent commit.
	 *
	 * @param <V> Value type
	 * @param <R> Result type
	 * @param cursor Cursor whose value the transaction updates
	 * @param action Operations on a private draft, completed before the callback returns
	 * @return Result of the callback, which ran once
	 * @throws MissingValueException If the initial read finds no value or a changed draft loses its lazy entry
	 */
	public static <V extends ACell,R> R transactExclusively(AForkableCursor<V> cursor, Function<? super AForkableCursor<V>,? extends R> action) {
		return transactExclusively(cursor,action,null);
	}

	/**
	 * Runs the callback at most once, as {@link #transactExclusively(AForkableCursor,Function)},
	 * merging a change under the claim made outside the draft with the callback's run.
	 *
	 * @param <V> Value type
	 * @param <R> Result type
	 * @param cursor Cursor whose value the transaction updates
	 * @param action Operations on a private draft, completed before the callback returns
	 * @param merge Reconciliation of the value the run started from, its value and the changed value, as base, own and other; or null to fail instead
	 * @return Result of the callback, which ran once, computed before any merge at commit
	 * @throws MissingValueException If the initial read finds no value or a changed draft loses its lazy entry
	 */
	public static <V extends ACell,R> R transactExclusively(AForkableCursor<V> cursor, Function<? super AForkableCursor<V>,? extends R> action, ThreeWayMerge<V> merge) {
		Objects.requireNonNull(cursor);
		Objects.requireNonNull(action);
		return commitClaimed(cursor,action,merge,null,null);
	}

	/**
	 * Runs the callback at most once with no result, as {@link #transactExclusively(AForkableCursor,Function)}.
	 *
	 * @param <V> Value type
	 * @param cursor Cursor whose value the transaction updates
	 * @param action Operations on a private draft, completed before the callback returns
	 */
	public static <V extends ACell> void executeExclusively(AForkableCursor<V> cursor, Consumer<? super AForkableCursor<V>> action) {
		executeExclusively(cursor,action,null);
	}

	/**
	 * Runs the callback at most once with no result, as {@link #transactExclusively(AForkableCursor,Function,ThreeWayMerge)}.
	 *
	 * @param <V> Value type
	 * @param cursor Cursor whose value the transaction updates
	 * @param action Operations on a private draft, completed before the callback returns
	 * @param merge Reconciliation of the value the run started from, its value and the changed value, as base, own and other; or null to fail instead
	 */
	public static <V extends ACell> void executeExclusively(AForkableCursor<V> cursor, Consumer<? super AForkableCursor<V>> action, ThreeWayMerge<V> merge) {
		Objects.requireNonNull(action);
		transactExclusively(cursor,draft -> {
			action.accept(draft);
			return null;
		},merge);
	}

	/** A strict commit can reuse a run if either side left the value unchanged. */
	private static <V extends ACell> V strict(V base,V own,V other,boolean claimed) {
		if (Utils.equals(other,base)) return own;
		if (Utils.equals(own,base)) return other;
		if (!claimed) throw new MergeConflictException();
		throw new IllegalStateException("Value changed under a transaction's claim, by this thread or by a write that did not pass through the claimed boundary");
	}

	/** An exclusive transaction starts here. After a conflict, reuse the run if its input still holds. */
	private static <V extends ACell,R> R commitClaimed(AForkableCursor<V> cursor,
			Function<? super AForkableCursor<V>,? extends R> action,ThreeWayMerge<V> merge,
			Publication<V> previous,R output) {
		try (Claim claim=cursor.claim()) {
			V base=cursor.get();
			V own;
			if (previous!=null && Utils.equals(base,previous.base)) {
				own=previous.own;
			} else {
				var draft=Root.create(base);
				output=action.apply(draft);
				own=draft.get();
			}
			if (merge==null) merge=(b,o,d) -> strict(b,o,d,true);
			cursor.updateLocation(new Publication<>(base,own,merge));
			return output;
		}
	}
}
