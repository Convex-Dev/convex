package convex.db.calcite.rules;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.logical.LogicalFilter;
import org.apache.calcite.rel.logical.LogicalJoin;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexCorrelVariable;
import org.apache.calcite.rex.RexFieldAccess;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;

/** Direct anti-joins for negative membership tests that must be TRUE to admit a row. */
final class AntiJoins {
	private AntiJoins() {}

	/**
	 * Split only top-level conjuncts. Keep the original filter and its correlation
	 * scope intact if any subquery needs Calcite's general rewrite.
	 */
	static RelNode rewrite(Filter filter) {
		if (!RexUtil.SubQueryFinder.containsSubQuery(filter)) return null;
		var predicates = new ArrayList<RexNode>();
		var tests = new ArrayList<RexSubQuery>();
		for (var term : RelOptUtil.conjunctions(filter.getCondition())) {
			if (term instanceof RexCall call && call.getKind() == SqlKind.NOT
					&& call.getOperands().getFirst() instanceof RexSubQuery query) {
				tests.add(query);
			} else {
				predicates.add(term);
			}
		}
		if (tests.isEmpty() || RexUtil.SubQueryFinder.find(predicates) != null) return null;
		var rex = filter.getCluster().getRexBuilder();
		RelNode left = filter.getInput();
		if (!predicates.isEmpty()) left = LogicalFilter.create(left, RexUtil.composeConjunction(rex, predicates));
		for (var query : tests) {
			left = switch (query.getKind()) {
				case EXISTS -> notExists(left, query.rel, filter);
				case IN -> notIn(left, query);
				default -> null;
			};
			if (left == null) return null;
		}
		return left;
	}

	private static RelNode notIn(RelNode left, RexSubQuery query) {
		// Keep Calcite's counts and equi-join for nullable scalar NOT IN.
		if (query.getOperands().size() == 1 && query.getType().isNullable()) return null;
		if (!RelOptUtil.getVariablesUsed(query.rel).isEmpty()) return null;
		var rex = left.getCluster().getRexBuilder();
		var comparisons = new ArrayList<RexNode>();
		for (int i = 0; i < query.getOperands().size(); i++) {
			var key = query.getOperands().get(i);
			if (!RexUtil.isDeterministic(key) || RexUtil.containsCorrelation(key)
					|| RexUtil.SubQueryFinder.find(key) != null) return null;
			var value = RexUtil.shift(rex.makeInputRef(query.rel, i), left.getRowType().getFieldCount());
			comparisons.add(rex.makeCall(SqlStdOperatorTable.EQUALS, key, value));
		}
		return LogicalJoin.create(left, query.rel, List.of(), RowMembership.possibleMatch(rex, comparisons),
				Set.of(), JoinRelType.ANTI);
	}

	private static RelNode notExists(RelNode left, RelNode right, Filter outer) {
		var rex = left.getCluster().getRexBuilder();
		var variables = RelOptUtil.getVariablesUsed(right);
		if (variables.isEmpty()) {
			return LogicalJoin.create(left, right, List.of(), rex.makeLiteral(true), Set.of(), JoinRelType.ANTI);
		}
		// Lift only the immediate filter. Moving a condition through a limit,
		// aggregate or nested correlation can change which rows match.
		if (!(right instanceof Filter inner) || !outer.getVariablesSet().containsAll(variables)
				|| !inner.getVariablesSet().isEmpty() || RexUtil.SubQueryFinder.containsSubQuery(inner)
				|| !RelOptUtil.getVariablesUsed(inner.getInput()).isEmpty()
				|| !RexUtil.isDeterministic(inner.getCondition())) return null;

		// Shift inner fields before replacing references to the outer row.
		var shifted = RexUtil.shift(inner.getCondition(), left.getRowType().getFieldCount());
		var condition = shifted.accept(new RexShuttle() {
			@Override public RexNode visitFieldAccess(RexFieldAccess field) {
				if (field.getReferenceExpr() instanceof RexCorrelVariable row && outer.getVariablesSet().contains(row.id)) {
					return rex.makeInputRef(left, field.getField().getIndex());
				}
				return super.visitFieldAccess(field);
			}
		});
		if (RexUtil.containsCorrelation(condition)) return null;
		return LogicalJoin.create(left, inner.getInput(), List.of(), condition, Set.of(), JoinRelType.ANTI);
	}
}
