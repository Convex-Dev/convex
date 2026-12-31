package convex.db.calcite.rel;

import java.util.ArrayList;
import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexNode;

import convex.core.data.ACell;
import convex.db.calcite.convention.ConvexConvention;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.calcite.eval.ConvexExpressionEvaluator;

/**
 * Project in CONVEX convention.
 *
 * <p>Projects columns from ACell[] rows, evaluating expressions as needed.
 */
public class ConvexProject extends Project implements ConvexRel {
	private final List<Integer> columns;

	public ConvexProject(RelOptCluster cluster, RelTraitSet traitSet,
			RelNode input, List<? extends RexNode> projects, RelDataType rowType) {
		super(cluster, traitSet, List.of(), input, projects, rowType);
		assert getConvention() == ConvexConvention.INSTANCE;
		columns = projects.stream().allMatch(RexInputRef.class::isInstance)
				? projects.stream().map(p -> ((RexInputRef) p).getIndex()).toList() : null;
	}

	List<Integer> columns() { return columns; }

	@Override
	public ConvexProject copy(RelTraitSet traitSet, RelNode input,
			List<RexNode> projects, RelDataType rowType) {
		return new ConvexProject(getCluster(), traitSet, input, projects, rowType);
	}

	@Override
	public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		double rowCount = mq.getRowCount(this);
		// Copying cells avoids expression evaluation and can fuse with a scan.
		if (columns != null) return planner.getCostFactory().makeCost(rowCount * 0.5, rowCount * columns.size(), 0);
		return planner.getCostFactory().makeCost(rowCount, rowCount * getProjects().size(), 0);
	}

	@Override
	public ConvexEnumerable execute(DataContext ctx) {
		ConvexRel inputRel = (ConvexRel) getInput();
		if (columns != null) {
			if (inputRel instanceof ConvexRangeScan scan) return scan.execute(ctx, columns);
			if (inputRel instanceof ConvexSort sort) return sort.execute(ctx, columns);
			if ((inputRel instanceof ConvexIndexScan scan && !scan.primaryLookup()) || inputRel instanceof ConvexFilter) {
				var exact = ExactScan.from(inputRel, ctx);
				var range = exact == null ? null : exact.rows();
				if (range != null) return ExactScan.page(range, 0, Long.MAX_VALUE, columns, ctx);
			}
			return ExactScan.project(inputRel.execute(ctx), columns);
		}
		ConvexEnumerable input = inputRel.execute(ctx);
		List<RexNode> projects = getProjects();
		RelDataType inputRowType = getInput().getRowType();

		List<ACell[]> result = new ArrayList<>();
		for (ACell[] row : input) {
			ACell[] projected = new ACell[projects.size()];
			for (int i = 0; i < projects.size(); i++) {
				projected[i] = ConvexExpressionEvaluator.evaluate(projects.get(i), row, inputRowType, ctx);
			}
			result.add(projected);
		}

		return ConvexEnumerable.of(result);
	}
}
