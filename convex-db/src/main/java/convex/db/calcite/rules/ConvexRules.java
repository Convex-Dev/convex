package convex.db.calcite.rules;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.apache.calcite.plan.Convention;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.convert.ConverterRule;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.logical.LogicalAggregate;
import org.apache.calcite.rel.logical.LogicalFilter;
import org.apache.calcite.rel.core.JoinInfo;
import org.apache.calcite.rel.logical.LogicalJoin;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.logical.LogicalSort;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexFieldAccess;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeName;

import convex.db.calcite.convention.ConvexConvention;
import convex.db.calcite.eval.ConvexExpressionEvaluator;
import convex.db.calcite.rel.ConvexAggregate;
import convex.db.calcite.rel.ConvexFilter;
import convex.db.calcite.rel.ConvexHashJoin;
import convex.db.calcite.rel.ConvexIndexScan;
import convex.db.calcite.rel.ConvexIndexJoin;
import convex.db.calcite.rel.ConvexJoin;
import convex.db.calcite.rel.ConvexMergeJoin;
import convex.db.calcite.rel.ConvexOrderedMergeJoin;
import convex.db.calcite.rel.ConvexProject;
import convex.db.calcite.rel.ConvexRangeScan;
import convex.db.calcite.rel.ConvexSort;
import convex.db.calcite.rel.ConvexTableScan;

/**
 * Planner rules to convert logical operators to CONVEX convention.
 *
 * <p>Table scans are handled by {@link convex.db.calcite.ConvexTable}'s
 * {@code TranslatableTable.toRel()} — no scan rule is needed here.
 */
public class ConvexRules {

	private ConvexRules() {}

	/** Rule to convert LogicalFilter to ConvexFilter. */
	public static final ConvexFilterRule FILTER = ConvexFilterRule.INSTANCE;

	/** Let the usual scan rules cost native conjuncts below a Calcite residual. */
	@SuppressWarnings("deprecation")
	private static final RelOptRule SPLIT_FILTER = new RelOptRule(
			RelOptRule.operand(LogicalFilter.class,
					RelOptRule.operand(ConvexTableScan.class, RelOptRule.none())), "ConvexSplitFilterRule") {
		@Override public void onMatch(RelOptRuleCall call) {
			LogicalFilter filter = call.rel(0);
			var condition = filter.getCondition();
			if (!condition.isA(SqlKind.AND) || !filter.getVariablesSet().isEmpty()) return;

			var pushed = new ArrayList<RexNode>();
			var residual = new ArrayList<RexNode>();
			for (var term : RelOptUtil.conjunctions(condition)) {
				(needsCalcite(term) ? residual : pushed).add(term);
			}
			if (pushed.isEmpty() || residual.isEmpty()) return;
			// Keep the original input for windows, volatile calls and subqueries.
			if (!RexUtil.isDeterministic(condition) || RexOver.containsOver(condition)
					|| RexUtil.containsCorrelation(condition) || RexUtil.SubQueryFinder.containsSubQuery(filter)) return;

			ConvexTableScan scan = call.rel(1);
			var builder = filter.getCluster().getRexBuilder();
			var input = new ConvexFilter(scan.getCluster(), scan.getTraitSet(), scan,
					RexUtil.composeConjunction(builder, pushed));
			call.transformTo(filter.copy(filter.getTraitSet(), input, RexUtil.composeConjunction(builder, residual)));
		}
	};

	/** Offer each provider lookup alongside the existing filter and scan. */
	@SuppressWarnings("deprecation")
	public static final RelOptRule INDEX_SCAN = new RelOptRule(
			RelOptRule.operand(ConvexFilter.class,
					RelOptRule.operand(ConvexTableScan.class, RelOptRule.none())), "ConvexIndexScanRule") {
		@Override public void onMatch(RelOptRuleCall call) {
			ConvexFilter filter = call.rel(0);
			ConvexTableScan scan = call.rel(1);
			for (var path : filter.accessPaths(scan)) {
				call.transformTo(new ConvexIndexScan(scan, filter, path));
			}
			ConvexRangeScan.offer(call, scan, filter, null, null);
		}
	};

	// Match the physical alternatives even when Calcite has pushed a
	// projection below the sort. Each replacement prices the entire scan.
	@SuppressWarnings("deprecation")
	private static RelOptRule orderedScan(boolean project, boolean filter) {
		var child = RelOptRule.operand(ConvexTableScan.class, RelOptRule.none());
		if (filter) child = RelOptRule.operand(ConvexFilter.class, child);
		if (project) child = RelOptRule.operand(ConvexProject.class, child);
		return new RelOptRule(RelOptRule.operand(ConvexSort.class, child),
				"ConvexOrderedScan" + (project ? "Project" : "") + (filter ? "Filter" : "")) {
			@Override public void onMatch(RelOptRuleCall call) {
				int i = 1;
				ConvexSort sort = call.rel(0);
				ConvexProject projection = project ? call.rel(i++) : null;
				ConvexFilter condition = filter ? call.rel(i++) : null;
				ConvexRangeScan.offer(call, call.rel(i), condition, projection, sort);
			}
		};
	}

	/** Rule to convert LogicalProject to ConvexProject. */
	public static final ConvexProjectRule PROJECT = ConvexProjectRule.INSTANCE;

	/** Rule to convert LogicalSort to ConvexSort. */
	public static final ConvexSortRule SORT = ConvexSortRule.INSTANCE;

	/** Rule to convert LogicalAggregate to ConvexAggregate. */
	public static final ConvexAggregateRule AGGREGATE = ConvexAggregateRule.INSTANCE;

	/** Rule to convert LogicalJoin to ConvexJoin (nested loop, any condition). */
	public static final ConvexJoinRule JOIN = ConvexJoinRule.INSTANCE;

	/** Rule to convert LogicalJoin to ConvexMergeJoin (equi-joins only). */
	public static final ConvexMergeJoinRule MERGE_JOIN = ConvexMergeJoinRule.INSTANCE;

	/** Cost both build directions. Only the smaller hash table normally wins. */
	@SuppressWarnings("deprecation")
	public static final RelOptRule HASH_JOIN = new RelOptRule(
			RelOptRule.operand(ConvexJoin.class, RelOptRule.any()), "ConvexHashJoinRule") {
		@Override public void onMatch(RelOptRuleCall call) {
			ConvexJoin join = call.rel(0);
			if (join.analyzeCondition().leftKeys.isEmpty() || !join.getVariablesSet().isEmpty()) return;
			var traits = join.getTraitSet().replace(org.apache.calcite.rel.RelCollations.EMPTY);
			for (boolean buildLeft : List.of(false, true)) {
				call.transformTo(new ConvexHashJoin(join.getCluster(), traits, join.getLeft(), join.getRight(),
						join.getCondition(), join.getVariablesSet(), join.getJoinType(), buildLeft));
			}
		}
	};

	@SuppressWarnings("deprecation")
	private static RelOptRule orderedMerge(boolean projectLeft, boolean projectRight) {
		var left = RelOptRule.operand(ConvexTableScan.class, RelOptRule.none());
		var right = RelOptRule.operand(ConvexTableScan.class, RelOptRule.none());
		if (projectLeft) left = RelOptRule.operand(ConvexProject.class, left);
		if (projectRight) right = RelOptRule.operand(ConvexProject.class, right);
		return new RelOptRule(RelOptRule.operand(ConvexJoin.class, left, right),
				"ConvexOrderedMerge" + (projectLeft ? "Left" : "") + (projectRight ? "Right" : "")) {
			@Override public void onMatch(RelOptRuleCall call) {
				int i = 1;
				ConvexProject lp = projectLeft ? call.rel(i++) : null;
				ConvexTableScan l = call.rel(i++);
				ConvexProject rp = projectRight ? call.rel(i++) : null;
				ConvexOrderedMergeJoin.offer(call, l, lp, call.rel(i), rp);
			}
		};
	}

	// Calcite trims unused fields on either side, and can insert a null
	// filter below the projection. Keep the driving input free for Volcano.
	@SuppressWarnings("deprecation")
	private static RelOptRule indexJoin(boolean probeLeft, boolean project, boolean filter) {
		var probe = RelOptRule.operand(ConvexTableScan.class, RelOptRule.none());
		if (filter) probe = RelOptRule.operand(ConvexFilter.class, probe);
		if (project) probe = RelOptRule.operand(ConvexProject.class, probe);
		var driver = RelOptRule.operand(org.apache.calcite.plan.volcano.RelSubset.class, RelOptRule.any());
		return new RelOptRule(RelOptRule.operand(ConvexJoin.class, probeLeft ? probe : driver, probeLeft ? driver : probe),
				"ConvexIndexJoin" + (probeLeft ? "Left" : "Right") + (project ? "Project" : "") + (filter ? "Filter" : "")) {
			@Override public void onMatch(RelOptRuleCall call) {
				int i = probeLeft ? 1 : 2;
				ConvexProject projection = project ? call.rel(i++) : null;
				ConvexFilter predicate = filter ? call.rel(i++) : null;
				ConvexIndexJoin.offer(call, probeLeft, call.rel(i), projection, predicate);
			}
		};
	}

	/** Rule to convert ConvexConvention to EnumerableConvention. */
	public static final ConvexToEnumerableConverterRule TO_ENUMERABLE =
		ConvexToEnumerableConverterRule.INSTANCE;

	/** Returns all Convex query rules for SELECT operations.
	 * TABLE_SCAN is not needed here — TranslatableTable.toRel() creates
	 * ConvexTableScan directly. */
	public static List<RelOptRule> rules() {
		return RULES;
	}

	/** Indexed join alternatives for the possible input shapes. */
	public static final List<RelOptRule> INDEX_JOINS = List.of(
			indexJoin(false, false, false), indexJoin(false, true, false),
			indexJoin(false, false, true), indexJoin(false, true, true),
			indexJoin(true, false, false), indexJoin(true, true, false),
			indexJoin(true, false, true), indexJoin(true, true, true));

	private static final List<RelOptRule> RULES = Stream.concat(Stream.of(FILTER, SPLIT_FILTER, INDEX_SCAN, PROJECT, SORT,
			orderedScan(false, false), orderedScan(false, true), orderedScan(true, false),
			orderedScan(true, true), AGGREGATE, JOIN, MERGE_JOIN, HASH_JOIN,
			orderedMerge(false, false), orderedMerge(true, false), orderedMerge(false, true), orderedMerge(true, true),
			TO_ENUMERABLE), INDEX_JOINS.stream()).toList();

	/** Alias for rules() - returns query rules. */
	public static List<RelOptRule> queryRules() {
		return rules();
	}

	/**
	 * Leave to Calcite the calls our evaluator does not support, and values of an outer
	 * query's row, which exist only in Calcite's generated code. Epoch days support direct
	 * comparison, but not calendar operations or casts.
	 */
	private static boolean needsCalcite(RexNode expression) {
		if (expression instanceof RexFieldAccess) return true;
		if (!(expression instanceof RexCall call)) return false;
		if (!ConvexExpressionEvaluator.supports(call)) return true;
		if (call.getType().getSqlTypeName() == SqlTypeName.DATE) return true;
		for (RexNode operand : call.getOperands()) {
			if (needsCalcite(operand)) return true;
			if (operand.getType().getSqlTypeName() == SqlTypeName.DATE) {
				switch (call.getKind()) {
					case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_OR_EQUAL,
							GREATER_THAN, GREATER_THAN_OR_EQUAL, IS_NULL, IS_NOT_NULL -> {}
					default -> { return true; }
				}
			}
		}
		return false;
	}

	// ========== Filter Rule ==========

	public static class ConvexFilterRule extends ConverterRule {
		public static final ConvexFilterRule INSTANCE = new ConvexFilterRule();

		private ConvexFilterRule() {
			super(Config.INSTANCE
				.withConversion(LogicalFilter.class, Convention.NONE,
					ConvexConvention.INSTANCE, "ConvexFilterRule")
				.withRuleFactory(ConvexFilterRule::new));
		}

		private ConvexFilterRule(Config config) {
			super(config);
		}

		@Override
		public RelNode convert(RelNode rel) {
			LogicalFilter filter = (LogicalFilter) rel;
			if (needsCalcite(filter.getCondition())) return null;
			RelTraitSet traitSet = filter.getTraitSet().replace(ConvexConvention.INSTANCE);
			RelNode input = convert(filter.getInput(),
				filter.getInput().getTraitSet().replace(ConvexConvention.INSTANCE));
			return new ConvexFilter(filter.getCluster(), traitSet, input, filter.getCondition());
		}
	}

	// ========== Project Rule ==========

	public static class ConvexProjectRule extends ConverterRule {
		public static final ConvexProjectRule INSTANCE = new ConvexProjectRule();

		private ConvexProjectRule() {
			super(Config.INSTANCE
				.withConversion(LogicalProject.class, Convention.NONE,
					ConvexConvention.INSTANCE, "ConvexProjectRule")
				.withRuleFactory(ConvexProjectRule::new));
		}

		private ConvexProjectRule(Config config) {
			super(config);
		}

		@Override
		public RelNode convert(RelNode rel) {
			LogicalProject project = (LogicalProject) rel;
			// Calcite must split OVER expressions into a Window before physical conversion.
			if (project.containsOver()) return null;
			if (project.getProjects().stream().anyMatch(ConvexRules::needsCalcite)) return null;
			RelTraitSet traitSet = project.getTraitSet().replace(ConvexConvention.INSTANCE);
			RelNode input = convert(project.getInput(),
				project.getInput().getTraitSet().replace(ConvexConvention.INSTANCE));
			return new ConvexProject(project.getCluster(), traitSet, input,
				project.getProjects(), project.getRowType());
		}
	}

	// ========== Sort Rule ==========

	public static class ConvexSortRule extends ConverterRule {
		public static final ConvexSortRule INSTANCE = new ConvexSortRule();

		private ConvexSortRule() {
			super(Config.INSTANCE
				.withConversion(LogicalSort.class, Convention.NONE,
					ConvexConvention.INSTANCE, "ConvexSortRule")
				.withRuleFactory(ConvexSortRule::new));
		}

		private ConvexSortRule(Config config) {
			super(config);
		}

		@Override
		public RelNode convert(RelNode rel) {
			LogicalSort sort = (LogicalSort) rel;
			RelTraitSet traitSet = sort.getTraitSet().replace(ConvexConvention.INSTANCE);
			RelNode input = convert(sort.getInput(),
				sort.getInput().getTraitSet().replace(ConvexConvention.INSTANCE));
			return new ConvexSort(sort.getCluster(), traitSet, input,
				sort.getCollation(), sort.offset, sort.fetch);
		}
	}

	// ========== Aggregate Rule ==========

	public static class ConvexAggregateRule extends ConverterRule {
		public static final ConvexAggregateRule INSTANCE = new ConvexAggregateRule();

		private ConvexAggregateRule() {
			super(Config.INSTANCE
				.withConversion(LogicalAggregate.class, Convention.NONE,
					ConvexConvention.INSTANCE, "ConvexAggregateRule")
				.withRuleFactory(ConvexAggregateRule::new));
		}

		private ConvexAggregateRule(Config config) {
			super(config);
		}

		@Override
		public RelNode convert(RelNode rel) {
			LogicalAggregate agg = (LogicalAggregate) rel;
			// ConvexAggregate has one grouping: Calcite does ROLLUP, CUBE and GROUPING SETS
			if (!Aggregate.isSimple(agg)) return null;
			RelTraitSet traitSet = agg.getTraitSet().replace(ConvexConvention.INSTANCE);
			RelNode input = convert(agg.getInput(),
				agg.getInput().getTraitSet().replace(ConvexConvention.INSTANCE));
			return new ConvexAggregate(agg.getCluster(), traitSet, input,
				agg.getGroupSet(), agg.getGroupSets(), agg.getAggCallList());
		}
	}

	// ========== Join Rule ==========

	public static class ConvexJoinRule extends ConverterRule {
		public static final ConvexJoinRule INSTANCE = new ConvexJoinRule();

		private ConvexJoinRule() {
			super(Config.INSTANCE
				.withConversion(LogicalJoin.class, Convention.NONE,
					ConvexConvention.INSTANCE, "ConvexJoinRule")
				.withRuleFactory(ConvexJoinRule::new));
		}

		private ConvexJoinRule(Config config) {
			super(config);
		}

		@Override
		public RelNode convert(RelNode rel) {
			LogicalJoin join = (LogicalJoin) rel;
			if (needsCalcite(join.getCondition())) return null;
			RelTraitSet traitSet = join.getTraitSet().replace(ConvexConvention.INSTANCE);
			RelNode left = convert(join.getLeft(),
				join.getLeft().getTraitSet().replace(ConvexConvention.INSTANCE));
			RelNode right = convert(join.getRight(),
				join.getRight().getTraitSet().replace(ConvexConvention.INSTANCE));
			return new ConvexJoin(join.getCluster(), traitSet, left, right,
				join.getCondition(), join.getVariablesSet(), join.getJoinType());
		}
	}

	// ========== Merge Join Rule ==========

	/**
	 * Rule that converts LogicalJoin to ConvexMergeJoin for equi-joins.
	 * Only fires when the join condition has at least one equality pair.
	 * The planner picks merge join over nested-loop due to lower cost.
	 */
	public static class ConvexMergeJoinRule extends ConverterRule {
		public static final ConvexMergeJoinRule INSTANCE = new ConvexMergeJoinRule();

		private ConvexMergeJoinRule() {
			super(Config.INSTANCE
				.withConversion(LogicalJoin.class, Convention.NONE,
					ConvexConvention.INSTANCE, "ConvexMergeJoinRule")
				.withRuleFactory(ConvexMergeJoinRule::new));
		}

		private ConvexMergeJoinRule(Config config) {
			super(config);
		}

		@Override
		public RelNode convert(RelNode rel) {
			LogicalJoin join = (LogicalJoin) rel;
			if (needsCalcite(join.getCondition())) return null;
			// Only use merge join for equi-joins
			JoinInfo info = join.analyzeCondition();
			if (info.leftKeys.isEmpty()) return null;

			RelTraitSet traitSet = join.getTraitSet().replace(ConvexConvention.INSTANCE);
			RelNode left = convert(join.getLeft(),
				join.getLeft().getTraitSet().replace(ConvexConvention.INSTANCE));
			RelNode right = convert(join.getRight(),
				join.getRight().getTraitSet().replace(ConvexConvention.INSTANCE));
			return new ConvexMergeJoin(join.getCluster(), traitSet, left, right,
				join.getCondition(), join.getVariablesSet(), join.getJoinType());
		}
	}
}
