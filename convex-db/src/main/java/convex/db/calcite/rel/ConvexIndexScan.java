package convex.db.calcite.rel;

import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelWriter;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.logical.LogicalFilter;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlKind;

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
	private final boolean primaryLookup;

	/** Bind a single selective probe. Estimates affect cost only, never
	 * uniqueness or correctness. Execution still tests every candidate. */
	public static ConvexRel direct(RelNode root) {
		var project = root instanceof LogicalProject p ? p : null;
		if (project != null && project.getProjects().stream().anyMatch(p -> !(p instanceof RexInputRef))) return null;
		var input = project == null ? root : project.getInput();
		if (!(input instanceof LogicalFilter filter) || !(filter.getInput() instanceof ConvexTableScan scan)) return null;
		var condition = filter.getCondition();
		for (var term : RelOptUtil.conjunctions(condition)) {
			if (!(term instanceof RexCall call) || call.getKind() != SqlKind.EQUALS) return null;
			var operands = call.getOperands();
			int column = operands.get(0) instanceof RexInputRef ? 0 : 1;
			var value = operands.get(1 - column);
			if (!(operands.get(column) instanceof RexInputRef)
					|| !(value instanceof RexLiteral || value instanceof RexDynamicParam)) return null;
		}
		var probe = new ConvexFilter(scan.getCluster(), scan.getTraitSet(), scan, condition);
		var paths = probe.accessPaths(scan);
		if (paths.size() != 1) return null;
		var path = paths.getFirst();
		if (path.rows() > 1 || path.cost() > scan.getTable().getRowCount()) return null;
		var lookup = new ConvexIndexScan(scan, probe, path);
		return project == null ? lookup : new ConvexProject(scan.getCluster(), scan.getTraitSet(),
				lookup, project.getProjects(), project.getRowType());
	}

	public ConvexIndexScan(ConvexTableScan scan, ConvexFilter filter, TableView.AccessPath path) {
		super(scan.getCluster(), scan.getTraitSet(), List.of(), scan.getTable());
		this.binding = scan.getBinding();
		this.condition = filter.getCondition();
		this.path = path;
		var columns = new java.util.HashSet<Integer>();
		var literals = ConvexFilter.equalities(condition, null, columns);
		columns.addAll(literals.keySet());
		primaryLookup = !binding.primaryKey().isEmpty() && columns.containsAll(binding.primaryKey());
	}

	// A full primary key already fetches a single complete row in one descent.
	boolean primaryLookup() { return primaryLookup; }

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

	ExactScan exact(DataContext ctx) {
		var view = table.unwrap(ConvexTable.class).executingTable(ctx).boundTable(binding);
		return ExactScan.bind(view, condition, ctx);
	}

	@Override public ConvexEnumerable execute(DataContext ctx) {
		var adapter = table.unwrap(ConvexTable.class);
		var view = adapter.executingTable(ctx).boundTable(binding);
		return ConvexFilter.filterTable(ctx, view, condition, getRowType(),
				ConvexFilter.equalities(condition, ctx, null), path.name());
	}
}
