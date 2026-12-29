package convex.db.calcite.rel;

import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.metadata.RelMetadataQuery;

import convex.db.calcite.ConvexTable;
import convex.db.calcite.ConvexTableEnumerator;
import convex.db.calcite.convention.ConvexConvention;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.lattice.TableView;

/**
 * Table scan in CONVEX convention.
 *
 * <p>Reads rows from the bound table view and returns them as ACell[] directly,
 * with no conversion to Java types.
 *
 * <p>The scan carries the binding (schema and format version) of the table it was
 * planned against, and reads rows only while the table still has it.
 */
public class ConvexTableScan extends TableScan implements ConvexRel {

	private final TableView.Binding binding;

	/**
	 * @param binding Binding of the table the plan is built for, from {@link ConvexTable#bind}
	 */
	public ConvexTableScan(RelOptCluster cluster, RelTraitSet traitSet, RelOptTable table, TableView.Binding binding) {
		super(cluster, traitSet, List.of(), table);
		assert getConvention() == ConvexConvention.INSTANCE;
		this.binding = binding;
	}

	/** The binding of the table this scan was planned against. */
	public TableView.Binding getBinding() {
		return binding;
	}

	/** A partial or undeclared key cannot justify a single-row lookup. */
	boolean hasFirstColumnKey() {
		return binding.primaryKey().equals(List.of(0));
	}

	@Override
	public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		// Simple cost model based on row count
		double rowCount = mq.getRowCount(this);
		return planner.getCostFactory().makeCost(rowCount, rowCount, 0);
	}

	private TableView view(DataContext ctx) {
		ConvexTable convexTable = table.unwrap(ConvexTable.class);
		return convexTable == null ? null : convexTable.executingTable(ctx).boundTable(binding);
	}

	long countRows(DataContext ctx) {
		var current = view(ctx);
		return current == null ? 0 : current.countRows();
	}

	@Override
	public ConvexEnumerable execute(DataContext ctx) {
		var current = view(ctx);
		return current == null ? ConvexEnumerable.empty() : ConvexEnumerable.of(ConvexTableEnumerator.collect(current));
	}
}
