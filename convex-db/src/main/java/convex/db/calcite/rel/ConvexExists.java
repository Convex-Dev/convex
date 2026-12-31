package convex.db.calcite.rel;

import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelWriter;
import org.apache.calcite.rel.SingleRel;
import org.apache.calcite.rel.logical.LogicalFilter;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.logical.LogicalValues;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.sql.SqlKind;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.prim.CVMBool;
import convex.db.calcite.Cancellation;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.calcite.eval.ConvexExpressionEvaluator;
import convex.db.lattice.TableView;

/** A standalone scalar EXISTS over a scan, after Calcite validation. */
public final class ConvexExists extends SingleRel implements ConvexRel {
	private final RexNode condition;
	private final boolean negate;

	private ConvexExists(LogicalProject project, ConvexTableScan scan, RexNode condition, boolean negate) {
		super(scan.getCluster(), scan.getTraitSet(), scan);
		rowType = project.getRowType();
		this.condition = condition;
		this.negate = negate;
	}

	public static ConvexRel direct(RelNode root) {
		if (!(root instanceof LogicalProject project) || project.getProjects().size() != 1
				|| !(project.getInput() instanceof LogicalValues values) || values.getTuples().size() != 1) return null;
		var expression = project.getProjects().getFirst();
		boolean negate = expression.getKind() == SqlKind.NOT;
		if (negate) expression = ((RexCall) expression).getOperands().getFirst();
		if (!(expression instanceof RexSubQuery query) || query.getKind() != SqlKind.EXISTS) return null;
		RelNode source = query.rel;
		RexNode condition = null;
		if (source instanceof LogicalFilter filter) {
			condition = filter.getCondition();
			for (var term : RelOptUtil.conjunctions(condition)) {
				if (!(term instanceof RexCall call)) return null;
				switch (call.getKind()) {
					case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_OR_EQUAL, GREATER_THAN, GREATER_THAN_OR_EQUAL,
							IS_NULL, IS_NOT_NULL -> {}
					default -> { return null; }
				}
				for (var arg : call.getOperands()) {
					if (!(arg instanceof RexInputRef || arg instanceof RexLiteral || arg instanceof RexDynamicParam)) return null;
				}
			}
			source = filter.getInput();
		}
		return source instanceof ConvexTableScan scan ? new ConvexExists(project, scan, condition, negate) : null;
	}

	@Override public RelWriter explainTerms(RelWriter writer) {
		return super.explainTerms(writer).itemIf("condition", condition, condition != null).item("negate", negate);
	}

	@Override public ConvexEnumerable execute(DataContext ctx) {
		var scan = (ConvexTableScan) getInput();
		var view = scan.view(ctx);
		var exact = ExactScan.bind(view, condition, ctx);
		var range = exact == null ? null : exact.rows();
		boolean found = range != null ? range.count() != 0 : matches(view, scan, ctx);
		return ConvexEnumerable.of(List.<ACell[]>of(new ACell[] {CVMBool.create(found != negate)}));
	}

	private boolean matches(TableView view, ConvexTableScan scan, DataContext ctx) {
		// Keep direct key lookups on providers without exact ordered ranges.
		if (condition != null && view instanceof TableView.Keyed keyed && ConvexFilter.isPrimaryLookup(view, condition)) {
			var value = ConvexFilter.equalities(condition, ctx, null).get(0);
			if (value == null) return false;
			var probe = ConvexFilter.probeCell(view.getBinding().columnTypes()[0], value);
			if (probe != null) {
				var row = keyed.selectByKey(probe);
				return row != null && matches(row, scan, ctx);
			}
		}
		return view.anyRow(row -> matches(row, scan, ctx));
	}

	private boolean matches(AVector<ACell> row, ConvexTableScan scan, DataContext ctx) {
		Cancellation.check(ctx);
		return condition == null || CVMBool.TRUE.equals(
				ConvexExpressionEvaluator.evaluate(condition, row.toCellArray(), scan.getRowType(), ctx));
	}
}
