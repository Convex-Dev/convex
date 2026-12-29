package convex.db.calcite.rules;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelHomogeneousShuttle;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.Correlate;
import org.apache.calcite.rel.core.CorrelationId;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.RelFactories;
import org.apache.calcite.rel.core.Sort;
import org.apache.calcite.rel.metadata.DefaultRelMetadataProvider;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql2rel.RelDecorrelator;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.tools.RelBuilder;

/**
 * Turns correlated subqueries, which use a column of an enclosing query's row, into joins.
 * Calcite's {@link RelDecorrelator} does the work, but version 1.42 returns wrong rows for
 * some queries. This program avoids those faults, and leaves the few shapes it cannot make
 * safe to run once for each outer row, which is slower but follows SQL's definition.
 *
 * <p>TODO: a workaround, to be removed once a Calcite release passes {@code SubqueryFuzzTest}
 * without it. Then drop this class, its use in {@code ConvexPrepare} and the
 * {@code forceDecorrelate} setting in {@code ConvexDriver}.
 */
public final class SubqueryJoins {
	public static final Program PROGRAM = Programs.sequence(
			Programs.subQuery(DefaultRelMetadataProvider.INSTANCE),
			(planner, rel, traits, materializations, lattices) -> unsafe(rel, false)
					? rel.accept(new FilterFirst())
					: RelDecorrelator.decorrelateQuery(rel.accept(new AnyRow()), new NullSafeBuilder(rel.getCluster())));

	private SubqueryJoins() {}

	/**
	 * Lets NULL meet NULL when a subquery's result is joined back to the outer rows. The
	 * decorrelator calls {@link #equals(RexNode, RexNode)} only for that, on keys it takes for
	 * non-null, and it wrongly takes the left key of an earlier LEFT JOIN for one.
	 */
	private static final class NullSafeBuilder extends RelBuilder {
		NullSafeBuilder(RelOptCluster cluster) {
			super(null, cluster, null);
		}

		@Override
		public RexNode equals(RexNode a, RexNode b) {
			return a.getType().isNullable() && b.getType().isNullable() ? isNotDistinctFrom(a, b) : super.equals(a, b);
		}
	}

	/** Filters an outer query's rows before running a subquery for each of them. */
	private static final class FilterFirst extends RelHomogeneousShuttle {
		@Override
		public RelNode visit(RelNode node) {
			if (!(node instanceof Filter filter) || !(filter.getInput() instanceof Correlate join)) return super.visit(node);
			int width = join.getLeft().getRowType().getFieldCount();
			var terms = RelOptUtil.conjunctions(filter.getCondition()).stream()
					.collect(Collectors.partitioningBy(term -> RelOptUtil.InputFinder.bits(term).length() <= width));
			if (terms.get(true).isEmpty()) return super.visit(node);
			var builder = RelFactories.LOGICAL_BUILDER.create(node.getCluster(), null);
			var left = builder.push(join.getLeft()).filter(terms.get(true)).build();
			var joined = join.copy(join.getTraitSet(), List.of(left, join.getRight()));
			return super.visit(builder.push(joined).filter(terms.get(false)).build());
		}
	}

	/**
	 * Tests an uncorrelated EXISTS by counting rows. Calcite groups them by a constant, which
	 * the decorrelator drops, and an aggregate with no groups has a row even for no input.
	 */
	private static final class AnyRow extends RelHomogeneousShuttle {
		@Override
		public RelNode visit(RelNode node) {
			var rel = super.visit(node);
			if (!(rel instanceof Aggregate exists) || !exists.getAggCallList().isEmpty() || exists.getGroupCount() != 1
					|| !(exists.getInput() instanceof Project project) || project.getProjects().size() != 1
					|| !(project.getProjects().getFirst() instanceof RexLiteral)
					|| !RelOptUtil.getVariablesUsed(project).isEmpty()) return rel;
			var builder = RelFactories.LOGICAL_BUILDER.create(rel.getCluster(), null).push(project.getInput());
			builder.aggregate(builder.groupKey(), builder.countStar("n"));
			return builder.filter(builder.greaterThan(builder.field(0), builder.literal(0)))
					.project(project.getProjects(), project.getRowType().getFieldNames(), true).build();
		}
	}

	/** Whether the decorrelator could lose a condition or produce an unusable plan. */
	private static boolean unsafe(RelNode rel, boolean correlated) {
		// Calcite rewrites a per-row LIMIT/OFFSET to ROW_NUMBER. Its logical
		// window can inherit CONVEX without implementing ConvexRel.
		if (correlated && rel instanceof Sort sort && (sort.fetch != null || sort.offset != null)) return true;
		if (rel instanceof Correlate || rel instanceof Join) {
			// A value from further out would be read from the side that is NULL when nothing matches.
			var outer = RelOptUtil.getVariablesUsed(rel.getInput(1));
			if (rel instanceof Correlate correlate) {
				outer.remove(correlate.getCorrelationId());
				// Only one of several conditions on the same outer row is sure to survive.
				if (conditionsUsing(correlate.getCorrelationId(), correlate.getRight()) > 1) return true;
			}
			if (!outer.isEmpty()) return true;
		}
		if (rel instanceof Filter filter) {
			// So is only one of several outer columns compared with the same inner column.
			Set<RexNode> matched = new HashSet<>();
			for (var term : RelOptUtil.conjunctions(filter.getCondition())) {
				if (term.getKind() != SqlKind.EQUALS || !RexUtil.containsCorrelation(term)) continue;
				for (var side : ((RexCall) term).getOperands()) {
					if (!RexUtil.containsCorrelation(side) && !matched.add(side)) return true;
				}
			}
		}
		if (rel instanceof Correlate join) return unsafe(join.getLeft(), correlated) || unsafe(join.getRight(), true);
		for (var input : rel.getInputs()) if (unsafe(input, correlated)) return true;
		return false;
	}

	private static int conditionsUsing(CorrelationId id, RelNode rel) {
		int count = 0;
		if (rel instanceof Filter || rel instanceof Join) {
			var own = new RelOptUtil.VariableUsedVisitor(null);
			rel.accept(own);
			if (own.variables.contains(id)) count++;
		}
		for (var input : rel.getInputs()) count += conditionsUsing(id, input);
		return count;
	}
}
