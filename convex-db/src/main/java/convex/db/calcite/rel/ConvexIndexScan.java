package convex.db.calcite.rel;

import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.rel.RelWriter;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rex.RexNode;

import convex.db.calcite.ConvexTable;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.lattice.TableView;

/**
 * One physical alternative for a filter directly over a scan. A leaf so
 * Calcite does not charge for reading the whole table as well as the probe.
 * Keep only a hint and estimates. The executing snapshot owns the actual path.
 */
public final class ConvexIndexScan extends TableScan implements ConvexRel {
	private final TableView.Binding binding;
	private final RexNode condition;
	private final TableView.AccessPath path;

	public ConvexIndexScan(ConvexTableScan scan, ConvexFilter filter, TableView.AccessPath path) {
		super(scan.getCluster(), scan.getTraitSet(), List.of(), scan.getTable());
		this.binding = scan.getBinding();
		this.condition = filter.getCondition();
		this.path = path;
	}

	@Override public double estimateRowCount(RelMetadataQuery mq) {
		return path.rows();
	}

	@Override public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		// Volcano compares the rows component. Express work in scanned-row units,
		// independently of the output cardinality used by downstream operators.
		return planner.getCostFactory().makeCost(path.cost(), path.cost(), 0);
	}

	@Override public RelWriter explainTerms(RelWriter writer) {
		return super.explainTerms(writer).item("access", path.name()).item("condition", condition)
				.item("candidates", path.rows()).item("cost", path.cost());
	}

	@Override public ConvexEnumerable execute(DataContext ctx) {
		var adapter = table.unwrap(ConvexTable.class);
		var view = adapter.executingTable(ctx).boundTable(binding);
		return ConvexFilter.filterTable(ctx, view, condition, getRowType(),
				ConvexFilter.equalities(condition, ctx, null), path.name());
	}
}
