package convex.db.calcite.rel;

import java.util.ArrayList;
import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelWriter;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rex.RexNode;

import convex.db.calcite.ConvexSchemaFactory;
import convex.db.calcite.ConvexTable;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.lattice.TableView;

/** A merge over compatible ordered snapshot scans. No iterator is retained by the plan. */
public final class ConvexOrderedMergeJoin extends ConvexMergeJoin {
	private record Source(ConvexTableScan scan, List<Integer> columns, List<TableView.Ordering> order,
			TableView.AccessPath path) {
		static Source plan(ConvexTableScan scan, ConvexProject project, List<Integer> keys) {
			var columns = project == null ? null : project.columns();
			if (project != null && columns == null) return null;
			var order = new ArrayList<TableView.Ordering>();
			for (int key : keys) {
				order.add(new TableView.Ordering(columns == null ? key : columns.get(key), false, false));
			}
			var table = scan.getTable().unwrap(ConvexTable.class);
			if (table == null || !(table.boundTable(scan.getBinding()) instanceof TableView.Scannable provider)) return null;
			var required = List.copyOf(order);
			var rows = provider.orderedRows(required, columns);
			return rows == null ? null : new Source(scan, columns, required, rows.path());
		}

		TableView.OrderedRows open(DataContext ctx) {
			return scan.view(ctx) instanceof TableView.Scannable provider ? provider.orderedRows(order, columns) : null;
		}
	}

	private final Source first, second;

	private ConvexOrderedMergeJoin(RelTraitSet traits, RelNode left, RelNode right, RexNode condition,
			JoinRelType type, Source first, Source second) {
		super(left.getCluster(), traits, left, right, condition, java.util.Set.of(), type);
		this.first = first;
		this.second = second;
	}

	public static void offer(RelOptRuleCall call, ConvexTableScan l, ConvexProject lp, ConvexTableScan r, ConvexProject rp) {
		ConvexJoin join = call.rel(0);
		var info = join.analyzeCondition();
		if (info.leftKeys.isEmpty() || !join.getVariablesSet().isEmpty()) return;
		var leftFields = join.getLeft().getRowType().getFieldList();
		var rightFields = join.getRight().getRowType().getFieldList();
		for (int i = 0; i < info.leftKeys.size(); i++) {
			var a = leftFields.get(info.leftKeys.getInt(i)).getType();
			var b = rightFields.get(info.rightKeys.getInt(i)).getType();
			if (a.getSqlTypeName() != b.getSqlTypeName()) return;
		}
		var first = Source.plan(l, lp, info.leftKeys);
		if (first == null) return;
		var second = Source.plan(r, rp, info.rightKeys);
		if (second == null) return;
		call.transformTo(new ConvexOrderedMergeJoin(join.getTraitSet().replace(RelCollations.EMPTY),
				join.getLeft(), join.getRight(), join.getCondition(), join.getJoinType(), first, second));
	}

	@Override public ConvexOrderedMergeJoin copy(RelTraitSet traits, RexNode condition,
			RelNode left, RelNode right, JoinRelType type, boolean semiJoinDone) {
		return new ConvexOrderedMergeJoin(traits, left, right, condition, type, first, second);
	}

	@Override public RelWriter explainTerms(RelWriter writer) {
		return super.explainTerms(writer).item("leftAccess", first.path.name()).item("rightAccess", second.path.name());
	}

	@Override public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		double work = first.path.cost() + second.path.cost();
		return planner.getCostFactory().makeCost(work, work, 0);
	}

	@Override public ConvexEnumerable execute(DataContext ctx) {
		var l = first.open(ctx);
		var r = second.open(ctx);
		if (l == null || r == null) {
			ConvexSchemaFactory.unavailablePath(ctx);
			return super.execute(ctx);
		}
		return () -> new Cursor(ctx, EquiJoinCursor.cells(l, ctx).iterator(), EquiJoinCursor.cells(r, ctx).iterator(), true);
	}
}
