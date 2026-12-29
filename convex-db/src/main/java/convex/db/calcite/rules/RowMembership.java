package convex.db.calcite.rules;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.RelOptUtil.Logic;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rel.RelHomogeneousShuttle;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.core.CorrelationId;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.logical.LogicalAggregate;
import org.apache.calcite.rel.logical.LogicalFilter;
import org.apache.calcite.rel.logical.LogicalJoin;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.LogicVisitor;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.tools.Program;
import org.apache.calcite.util.ImmutableBitSet;

import com.google.common.collect.ImmutableSet;

/**
 * Restates {@code (a, b) IN (SELECT x, y ...)} over nullable columns before Calcite
 * turns it into joins. Calcite takes any NULL key as unknown, but another column that
 * differs makes the comparison false. The restated test is true for an exact match,
 * unknown when some row {@code EXISTS} with no column that differs, and false otherwise.
 */
public final class RowMembership extends RelHomogeneousShuttle {
	public static final Program PROGRAM = (planner, rel, traits, materializations, lattices) -> rel.accept(new RowMembership());

	private RowMembership() {}

	/** A right row blocks NOT IN unless at least one column definitely differs. */
	static RexNode possibleMatch(RexBuilder rex, List<RexNode> comparisons) {
		var terms = new ArrayList<RexNode>();
		for (var same : comparisons) {
			terms.add(same.getType().isNullable() ? rex.makeCall(SqlStdOperatorTable.IS_NOT_FALSE, same) : same);
		}
		return RexUtil.composeConjunction(rex, terms);
	}

	@Override
	public RelNode visit(RelNode node) {
		RelNode rel = super.visit(node).accept(new RexShuttle() {
			@Override public RexNode visitSubQuery(RexSubQuery query) {
				var inner = (RexSubQuery) super.visitSubQuery(query);
				var restated = inner.rel.accept(RowMembership.this);
				return restated == inner.rel ? inner : inner.clone(restated);
			}
		});
		return switch (rel) {
			case Filter filter -> {
				var anti = AntiJoins.rewrite(filter);
				if (anti != null) yield anti;
				var row = new Row(filter, filter.getInput().getRowType(), filter.getVariablesSet());
				var condition = row.restate(List.of(filter.getCondition()), Logic.TRUE);
				yield condition == null ? filter
						: LogicalFilter.create(filter.getInput(), condition.getFirst(), row.variables());
			}
			case Project project -> {
				var row = new Row(project, project.getInput().getRowType(), project.getVariablesSet());
				var projects = row.restate(project.getProjects(), Logic.TRUE_FALSE_UNKNOWN);
				yield projects == null ? project
						: LogicalProject.create(project.getInput(), project.getHints(), projects, project.getRowType(), row.variables());
			}
			case Join join -> {
				var type = join.getCluster().getTypeFactory().builder().addAll(join.getLeft().getRowType().getFieldList())
						.addAll(join.getRight().getRowType().getFieldList()).uniquify().build();
				var row = new Row(join, type, join.getVariablesSet());
				var condition = row.restate(List.of(join.getCondition()), Logic.TRUE);
				yield condition == null ? join : LogicalJoin.create(join.getLeft(), join.getRight(), join.getHints(),
						condition.getFirst(), row.variables(), join.getJoinType());
			}
			default -> rel;
		};
	}

	/** The row an operator evaluates its expressions on, and the variable that carries it into subqueries. */
	private static final class Row {
		final RelNode owner;
		final RelDataType type;
		final Set<CorrelationId> existing;
		final RexBuilder rex;
		CorrelationId id;

		Row(RelNode owner, RelDataType type, Set<CorrelationId> existing) {
			this.owner = owner;
			this.type = type;
			this.existing = existing;
			rex = owner.getCluster().getRexBuilder();
			if (!existing.isEmpty()) id = existing.iterator().next();
		}

		ImmutableSet<CorrelationId> variables() {
			return id == null ? ImmutableSet.copyOf(existing) : ImmutableSet.<CorrelationId>builder().addAll(existing).add(id).build();
		}

		/** Returns null if no expression needs a change. */
		List<RexNode> restate(List<RexNode> expressions, Logic logic) {
			var changed = new boolean[1];
			var result = new RexShuttle() {
				@Override public RexNode visitSubQuery(RexSubQuery query) {
					if (!affected(query)) return query;
					var needed = LogicVisitor.find(logic, expressions, query);
					if (needed != Logic.TRUE_FALSE_UNKNOWN && needed != Logic.UNKNOWN_AS_TRUE) return query;
					changed[0] = true;
					return needed == Logic.UNKNOWN_AS_TRUE ? RexSubQuery.exists(possible(query)) : test(query);
				}
			}.visitList(expressions);
			return changed[0] ? result : null;
		}

		private static boolean affected(RexSubQuery query) {
			return query.getKind() == SqlKind.IN && query.getOperands().size() > 1 && query.getType().isNullable();
		}

		/** The rows with no column known to differ from its key. */
		private RelNode possible(RexSubQuery query) {
			var condition = possibleMatch(rex, comparisons(query));
			// Calcite loses a condition when two stacked filters use the outer row, so join an existing one.
			if (query.rel instanceof LogicalProject project && project.getInput() instanceof LogicalFilter filter
					&& project.getVariablesSet().isEmpty() && !project.containsOver()) {
				condition = RexUtil.composeConjunction(rex, List.of(filter.getCondition(), RelOptUtil.pushPastProject(condition, project)));
				var rows = LogicalFilter.create(filter.getInput(), condition, ImmutableSet.copyOf(filter.getVariablesSet()));
				return project.copy(project.getTraitSet(), List.of(rows));
			}
			return LogicalFilter.create(query.rel, condition);
		}

		/** One subquery gives all three answers: its best match is exact, possible or absent. */
		private RexNode test(RexSubQuery query) {
			var types = query.rel.getCluster().getTypeFactory();
			var integer = types.createSqlType(SqlTypeName.INTEGER);
			RexNode exact = rex.makeExactLiteral(BigDecimal.TWO, integer);
			var match = rex.makeCall(SqlStdOperatorTable.CASE, RexUtil.composeConjunction(rex, comparisons(query)),
					exact, rex.makeExactLiteral(BigDecimal.ONE, integer));
			var matches = LogicalProject.create(possible(query), List.of(), List.of(match), List.of("match"), Set.of());
			var best = RexSubQuery.scalar(LogicalAggregate.create(matches, List.of(), ImmutableBitSet.of(), null,
					List.of(AggregateCall.create(SqlStdOperatorTable.MAX, false, false, false, List.of(), List.of(0), -1, null,
							RelCollations.EMPTY, types.createTypeWithNullability(integer, true), "best"))));
			return rex.makeCall(query.getType(), SqlStdOperatorTable.CASE, List.of(
					rex.makeCall(SqlStdOperatorTable.IS_NULL, best), rex.makeLiteral(false),
					rex.makeCall(SqlStdOperatorTable.EQUALS, best, exact), rex.makeLiteral(true),
					rex.makeNullLiteral(query.getType())));
		}

		private List<RexNode> comparisons(RexSubQuery query) {
			var result = new ArrayList<RexNode>();
			for (int i = 0; i < query.getOperands().size(); i++) {
				result.add(rex.makeCall(SqlStdOperatorTable.EQUALS, rex.makeInputRef(query.rel, i), outer(query.getOperands().get(i))));
			}
			return result;
		}

		private RexNode outer(RexNode key) {
			return key.accept(new RexShuttle() {
				@Override public RexNode visitInputRef(RexInputRef ref) {
					if (id == null) id = owner.getCluster().createCorrel();
					return rex.makeFieldAccess(rex.makeCorrel(type, id), ref.getIndex());
				}
			});
		}
	}
}
