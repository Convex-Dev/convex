package convex.db.calcite.rules;

import java.util.List;

import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.rules.CoreRules;
import org.apache.calcite.rel.rules.SemiJoinRule.JoinToSemiJoinRule;
import org.apache.calcite.rel.rules.SemiJoinRule.ProjectToSemiJoinRule;

/**
 * Calcite's rules that turn a join with an aggregate into a semi join, limited to aggregates
 * with a GROUP BY. Without one, an aggregate has a row even when its input has none, so
 * {@code a CROSS JOIN (SELECT COUNT(*) FROM b)} must keep the rows of {@code a}.
 *
 * <p>TODO: remove this class once Calcite's {@code SemiJoinRule} checks this itself (1.42 does not).
 */
public final class SemiJoinRules {
	private static final List<RelOptRule> GUARDED = List.of(
			new ProjectToSemiJoinRule(ProjectToSemiJoinRule.ProjectToSemiJoinRuleConfig.DEFAULT) {
				@Override public boolean matches(RelOptRuleCall call) { return isGrouped(call); }
			},
			new JoinToSemiJoinRule(JoinToSemiJoinRule.JoinToSemiJoinRuleConfig.DEFAULT) {
				@Override public boolean matches(RelOptRuleCall call) { return isGrouped(call); }
			});

	private SemiJoinRules() {}

	public static void install(RelOptPlanner planner) {
		planner.removeRule(CoreRules.PROJECT_TO_SEMI_JOIN);
		planner.removeRule(CoreRules.JOIN_TO_SEMI_JOIN);
		GUARDED.forEach(planner::addRule);
	}

	private static boolean isGrouped(RelOptRuleCall call) {
		return !((Aggregate) call.getRelList().getLast()).getGroupSet().isEmpty();
	}
}
