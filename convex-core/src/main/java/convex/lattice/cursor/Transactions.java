package convex.lattice.cursor;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AVector;
import convex.core.util.Utils;
import convex.lattice.MergeConflictException;

/**
 * Atomic transactions on a cursor. Each run starts with a required read
 * and supplies a private, thread-safe {@link Root} to the callback. Finish
 * all draft work before returning. Later edits to the draft stay private.
 *
 * <p><strong>Commit.</strong> The transaction atomically installs the
 * reconciled and authored result into the original cursor. A commit on a
 * fork changes only its working state. {@code transact} returns the callback
 * result of the run that committed. Reconciliation does not recompute that
 * result. {@code execute} returns nothing.</p>
 *
 * <p><strong>Policy.</strong> A {@link ThreeWayMerge} receives the initial
 * value, completed draft and current destination. The default strict policy
 * accepts a change on one side and refuses changes on both sides. The engine
 * records no read set. A policy that accepts concurrent edits must preserve
 * any invariants the callback relies on.</p>
 *
 * <p><strong>Retries.</strong> Losing a CAS retries publication with a fresh
 * destination and the same draft. An optimistic commit that encounters
 * {@link MergeConflictException} takes the nearest {@link Claim} and reads
 * again. It reuses the run for an equal input or runs the callback once more
 * for a changed input. Optimistic callbacks must have no external effects.</p>
 *
 * <p><strong>Exclusive execution.</strong> {@link #transactExclusively}
 * claims before reading and never retries the callback. A parent write can
 * bypass a {@link BoundaryCursor}, and the claiming thread can write outside
 * the draft. A conflict under the claim fails the transaction. Failure cannot
 * undo effects outside the draft.</p>
 *
 * <p><strong>Presence.</strong> A failed initial read prevents the callback.
 * A read-only cursor holding a value lets the callback run and rejects the
 * commit, even for an unchanged draft. If a lazy entry without a default
 * disappears, a changed draft fails before invoking the value policy.</p>
 */
public final class Transactions {

	private Transactions() {}

	/** An independent edit over an existing path, prepared by {@link #at}. */
	public record PathAction<V extends ACell>(AVector<?> path,Consumer<? super AForkableCursor<V>> action) {
		public PathAction {
			Objects.requireNonNull(path);
			Objects.requireNonNull(action);
		}

		private void run(AForkableCursor<?> draft) {
			action.accept(draft.<V>path(path));
		}
	}

	/**
	 * Describes one path and its retry-safe callback for {@link #executeAll}.
	 * @param <V> Value type expected by the callback
	 * @param path Keys from the ancestor to an existing location
	 * @param action Operations on that location's private draft
	 * @return An independent edit that can be used in multiple transactions
	 */
	public static <V extends ACell> PathAction<V> at(AVector<?> path,Consumer<? super AForkableCursor<V>> action) {
		return new PathAction<>(path,action);
	}

	/**
	 * Experimental. Runs independent edits on disjoint paths and commits them
	 * in one transaction. Each callback must depend only on its own draft and
	 * immutable inputs. On a retry only changed inputs need another callback.
	 * For a decision spanning paths use {@link #transact} on the
	 * {@link AForkableCursor#paths} view instead.
	 *
	 * @param ancestor The cursor through which all edits commit
	 * @param actions One or more independent path edits
	 * @throws MissingValueException If any selected path is absent on an attempt
	 */
	public static void executeAll(AForkableCursor<?> ancestor,PathAction<?>... actions) {
		var edits=actions.clone();
		AVector<?>[] paths=new AVector<?>[edits.length];
		for (int i=0;i<edits.length;i++) paths[i]=edits[i].path();
		execute(ancestor.paths(paths),new Consumer<>() {
			// Private to this invocation. Only immutable snapshots survive an attempt.
			private AHashMap<AVector<ACell>,ACell> before,after;

			@Override public void accept(AForkableCursor<AHashMap<AVector<ACell>,ACell>> draft) {
				var input=draft.get();
				if (input.count()!=edits.length) throw new MissingValueException();
				for (var edit:edits) {
					var path=edit.path();
					if (before!=null && Utils.equals(input.get(path),before.get(path))) {
						draft.assoc(path,after.get(path));
					} else {
						edit.run(draft);
					}
				}
				before=input;
				after=draft.get();
			}
		});
	}

	/**
	 * Runs an optimistic transaction with strict reconciliation. Use only the
	 * supplied draft for writes. A conflict can cause the callback to run a
	 * second time. An unchanged draft still requires a writable cursor.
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
	 * Runs an optimistic transaction as in {@link #transact(AForkableCursor,Function)}
	 * with a supplied reconciliation policy. A concurrent change accepted by
	 * the policy commits with the draft without repeating the callback.
	 *
	 * @param <V> Value type
	 * @param <R> Result type
	 * @param cursor Cursor whose value the transaction updates
	 * @param action Operations on a private draft, completed before the callback returns
	 * @param merge Local reconciliation policy, or null for strict reconciliation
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
			cursor.updateLocation(edit,false);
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
	 * @param merge Local reconciliation policy, or null for strict reconciliation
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
	 * Runs the callback at most once as in {@link #transactExclusively(AForkableCursor,Function)}.
	 * The supplied policy reconciles changes made outside the draft under the claim.
	 *
	 * @param <V> Value type
	 * @param <R> Result type
	 * @param cursor Cursor whose value the transaction updates
	 * @param action Operations on a private draft, completed before the callback returns
	 * @param merge Local reconciliation policy, or null for strict reconciliation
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
	 * @param merge Local reconciliation policy, or null for strict reconciliation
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
			cursor.updateLocation(new Publication<>(base,own,merge),false);
			return output;
		}
	}
}
