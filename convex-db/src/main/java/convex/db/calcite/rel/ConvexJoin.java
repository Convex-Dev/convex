package convex.db.calcite.rel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.CorrelationId;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.validate.SqlValidatorUtil;

import convex.core.data.ACell;
import convex.core.data.prim.CVMBool;
import convex.db.calcite.Cancellation;
import convex.db.calcite.convention.ConvexConvention;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.calcite.eval.ConvexExpressionEvaluator;

/**
 * Join in CONVEX convention.
 *
 * <p>Performs join operations on ACell[] rows using CVM-native comparisons.
 * Supports INNER, LEFT, RIGHT and FULL OUTER joins, and the SEMI and ANTI
 * joins Calcite plans for IN and EXISTS subqueries and for a join whose right
 * side only filters: the left rows with a match on the right, or with none.
 */
public class ConvexJoin extends Join implements ConvexRel {

	public ConvexJoin(RelOptCluster cluster, RelTraitSet traitSet,
			RelNode left, RelNode right, RexNode condition,
			Set<CorrelationId> variablesSet, JoinRelType joinType) {
		super(cluster, traitSet, List.of(), left, right, condition, variablesSet, joinType);
		assert getConvention() == ConvexConvention.INSTANCE;
	}

	@Override
	public ConvexJoin copy(RelTraitSet traitSet, RexNode condition,
			RelNode left, RelNode right, JoinRelType joinType, boolean semiJoinDone) {
		return new ConvexJoin(getCluster(), traitSet, left, right, condition,
			variablesSet, joinType);
	}

	@Override
	public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		double leftRows = mq.getRowCount(getLeft());
		double rightRows = mq.getRowCount(getRight());
		// Nested loop join cost: O(n * m)
		double joinCost = leftRows * rightRows;
		return planner.getCostFactory().makeCost(joinCost, joinCost, 0);
	}

	@Override
	public ConvexEnumerable execute(DataContext ctx) {
		ConvexRel leftRel = (ConvexRel) getLeft();
		ConvexRel rightRel = (ConvexRel) getRight();

		// An uncorrelated WHERE [NOT] EXISTS is a constant test for the
		// whole left input. Calcite may project a dummy literal.
		if ((joinType == JoinRelType.SEMI || joinType == JoinRelType.ANTI) && condition.isAlwaysTrue()) {
			var source = rightRel instanceof ConvexProject project && project.getProjects().stream()
					.allMatch(p -> p instanceof RexInputRef || p instanceof RexLiteral)
					? (ConvexRel) project.getInput() : rightRel;
			var exact = ExactScan.from(source, ctx);
			var range = exact == null ? null : exact.rows();
			boolean exists = range != null ? range.count() != 0 : source.execute(ctx).iterator().hasNext();
			return exists == (joinType == JoinRelType.SEMI) ? leftRel.execute(ctx) : ConvexEnumerable.empty();
		}
		ConvexEnumerable leftInput = leftRel.execute(ctx);
		ConvexEnumerable rightInput = rightRel.execute(ctx);

		List<ACell[]> rightRows = new ArrayList<>();
		for (ACell[] row : rightInput) {
			rightRows.add(row);
		}

		int leftWidth = getLeft().getRowType().getFieldCount();
		int rightWidth = getRight().getRowType().getFieldCount();
		// The condition is evaluated over a left row and a right row side by side. For SEMI
		// and ANTI that is not this join's own row type, which is the left row alone.
		RelDataType combinedRowType = joinType.projectsRight() ? getRowType()
			: SqlValidatorUtil.createJoinType(getCluster().getTypeFactory(),
				getLeft().getRowType(), getRight().getRowType(), null, List.of());

		List<ACell[]> result = new ArrayList<>();

		if (joinType == JoinRelType.SEMI || joinType == JoinRelType.ANTI) {
			executeSemiJoin(leftInput, rightRows, leftWidth, rightWidth, combinedRowType, ctx, result);
			return ConvexEnumerable.of(result);
		}

		List<ACell[]> leftRows = new ArrayList<>();
		for (ACell[] row : leftInput) leftRows.add(row);
		switch (joinType) {
			case INNER -> executeInnerJoin(leftRows, rightRows, leftWidth, rightWidth, combinedRowType, ctx, result);
			case LEFT -> executeLeftJoin(leftRows, rightRows, leftWidth, rightWidth, combinedRowType, ctx, result);
			case RIGHT -> executeRightJoin(leftRows, rightRows, leftWidth, rightWidth, combinedRowType, ctx, result);
			case FULL -> executeFullJoin(leftRows, rightRows, leftWidth, rightWidth, combinedRowType, ctx, result);
			default -> throw new UnsupportedOperationException("Join type not supported: " + joinType);
		}

		return ConvexEnumerable.of(result);
	}

	/**
	 * INNER JOIN: only matching rows from both sides.
	 */
	private void executeInnerJoin(List<ACell[]> leftRows, List<ACell[]> rightRows,
			int leftWidth, int rightWidth, RelDataType rowType, DataContext ctx, List<ACell[]> result) {
		for (ACell[] leftRow : leftRows) {
			for (ACell[] rightRow : rightRows) {
				ACell[] combined = combineRows(leftRow, rightRow, leftWidth, rightWidth);
				if (matchesCondition(combined, rowType, ctx)) {
					result.add(combined);
				}
			}
		}
	}

	/**
	 * LEFT JOIN: all left rows, with matching right rows or nulls.
	 */
	private void executeLeftJoin(List<ACell[]> leftRows, List<ACell[]> rightRows,
			int leftWidth, int rightWidth, RelDataType rowType, DataContext ctx, List<ACell[]> result) {
		for (ACell[] leftRow : leftRows) {
			boolean matched = false;
			for (ACell[] rightRow : rightRows) {
				ACell[] combined = combineRows(leftRow, rightRow, leftWidth, rightWidth);
				if (matchesCondition(combined, rowType, ctx)) {
					result.add(combined);
					matched = true;
				}
			}
			if (!matched) {
				// Add left row with nulls for right side
				result.add(combineRows(leftRow, nullRow(rightWidth), leftWidth, rightWidth));
			}
		}
	}

	/**
	 * RIGHT JOIN: all right rows, with matching left rows or nulls.
	 */
	private void executeRightJoin(List<ACell[]> leftRows, List<ACell[]> rightRows,
			int leftWidth, int rightWidth, RelDataType rowType, DataContext ctx, List<ACell[]> result) {
		for (ACell[] rightRow : rightRows) {
			boolean matched = false;
			for (ACell[] leftRow : leftRows) {
				ACell[] combined = combineRows(leftRow, rightRow, leftWidth, rightWidth);
				if (matchesCondition(combined, rowType, ctx)) {
					result.add(combined);
					matched = true;
				}
			}
			if (!matched) {
				// Add null left side with right row
				result.add(combineRows(nullRow(leftWidth), rightRow, leftWidth, rightWidth));
			}
		}
	}

	/**
	 * FULL OUTER JOIN: all rows from both sides.
	 */
	private void executeFullJoin(List<ACell[]> leftRows, List<ACell[]> rightRows,
			int leftWidth, int rightWidth, RelDataType rowType, DataContext ctx, List<ACell[]> result) {
		boolean[] rightMatched = new boolean[rightRows.size()];

		for (ACell[] leftRow : leftRows) {
			boolean leftMatched = false;
			for (int i = 0; i < rightRows.size(); i++) {
				ACell[] rightRow = rightRows.get(i);
				ACell[] combined = combineRows(leftRow, rightRow, leftWidth, rightWidth);
				if (matchesCondition(combined, rowType, ctx)) {
					result.add(combined);
					leftMatched = true;
					rightMatched[i] = true;
				}
			}
			if (!leftMatched) {
				result.add(combineRows(leftRow, nullRow(rightWidth), leftWidth, rightWidth));
			}
		}

		// Add unmatched right rows
		for (int i = 0; i < rightRows.size(); i++) {
			if (!rightMatched[i]) {
				result.add(combineRows(nullRow(leftWidth), rightRows.get(i), leftWidth, rightWidth));
			}
		}
	}

	/**
	 * SEMI JOIN: the left rows that match at least one right row, each once, as the
	 * left row alone. ANTI JOIN returns the left rows that match none.
	 */
	private void executeSemiJoin(ConvexEnumerable leftRows, List<ACell[]> rightRows,
			int leftWidth, int rightWidth, RelDataType rowType, DataContext ctx, List<ACell[]> result) {
		// Only the left row escapes. Reuse one evaluation buffer across all candidate pairs.
		ACell[] pair = new ACell[leftWidth + rightWidth];
		for (ACell[] leftRow : leftRows) {
			System.arraycopy(leftRow, 0, pair, 0, leftWidth);
			boolean matched = false;
			for (ACell[] rightRow : rightRows) {
				System.arraycopy(rightRow, 0, pair, leftWidth, rightWidth);
				if (matchesCondition(pair, rowType, ctx)) {
					matched = true;
					break;
				}
			}
			if (matched == (joinType == JoinRelType.SEMI)) {
				result.add(Arrays.copyOf(leftRow, leftWidth));
			}
		}
	}

	/**
	 * Combines left and right rows into a single row.
	 */
	private ACell[] combineRows(ACell[] left, ACell[] right, int leftWidth, int rightWidth) {
		ACell[] combined = new ACell[leftWidth + rightWidth];
		System.arraycopy(left, 0, combined, 0, Math.min(left.length, leftWidth));
		System.arraycopy(right, 0, combined, leftWidth, Math.min(right.length, rightWidth));
		return combined;
	}

	/**
	 * Creates a null row of the given width.
	 */
	private ACell[] nullRow(int width) {
		return new ACell[width]; // All nulls
	}

	/**
	 * Evaluates the join condition against a combined row.
	 */
	private boolean matchesCondition(ACell[] row, RelDataType rowType, DataContext ctx) {
		Cancellation.check(ctx);
		if (condition.isAlwaysTrue()) {
			return true;
		}
		ACell result = ConvexExpressionEvaluator.evaluate(condition, row, rowType, ctx);
		return result instanceof CVMBool b && b.booleanValue();
	}
}
