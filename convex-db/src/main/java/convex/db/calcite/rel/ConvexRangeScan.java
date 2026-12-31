package convex.db.calcite.rel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelCollation;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rel.RelFieldCollation;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelWriter;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlKind;

import convex.core.data.ACell;
import convex.core.data.prim.CVMBool;
import convex.db.calcite.Cancellation;
import convex.db.calcite.ConvexSchemaFactory;
import convex.db.calcite.ConvexTable;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.calcite.eval.ConvexExpressionEvaluator;
import convex.db.lattice.TableView;

/** A bounded or ordered scan, including the residual predicate and optional page. */
public final class ConvexRangeScan extends TableScan implements ConvexRel {
	private final TableView.Binding binding;
	private final TableView.AccessPath path;
	private final RexNode condition, expanded, offset, fetch;
	private final RelCollation order;

	private ConvexRangeScan(ConvexTableScan scan, TableView.AccessPath path, RexNode condition,
			RexNode expanded, RelCollation order, RexNode offset, RexNode fetch) {
		super(scan.getCluster(), scan.getTraitSet().replace(order), List.of(), scan.getTable());
		this.binding = scan.getBinding();
		this.path = path;
		this.condition = condition;
		this.expanded = expanded;
		this.order = order;
		this.offset = offset;
		this.fetch = fetch;
	}

	/** Request physical alternatives from the provider, leaving their selection to Calcite. */
	public static void offer(RelOptRuleCall call, ConvexTableScan scan, ConvexFilter filter,
			ConvexProject project, ConvexSort sort) {
		var adapter = scan.getTable().unwrap(ConvexTable.class);
		if (adapter == null || !(adapter.boundTable(scan.getBinding()) instanceof TableView.Scannable view)) return;
		var fields = new ArrayList<RelFieldCollation>();
		if (project != null && project.getProjects().stream().anyMatch(p -> !(p instanceof RexInputRef))) return;
		if (sort != null) {
			for (var field : sort.getCollation().getFieldCollations()) {
				if (project != null) {
					var ref = (RexInputRef) project.getProjects().get(field.getFieldIndex());
					field = field.withFieldIndex(ref.getIndex());
				}
				fields.add(field);
			}
		}
		var order = RelCollations.of(fields);
		var condition = filter == null ? scan.getCluster().getRexBuilder().makeLiteral(true) : filter.getCondition();
		// Calcite can fold two literal bounds into a SEARCH. Only use
		// conjunctive comparisons from the expansion, never one arm of an OR.
		var expanded = RexUtil.expandSearch(scan.getCluster().getRexBuilder(), null, condition, 2);
		var offset = sort == null ? null : sort.offset;
		var fetch = sort == null ? null : sort.fetch;
		long requested = Long.MAX_VALUE;
		if (fetch instanceof RexLiteral && (offset == null || offset instanceof RexLiteral)) {
			requested = requested(ConvexSort.limit(offset, null, 0), ConvexSort.limit(fetch, null, Long.MAX_VALUE));
		}
		var request = request(expanded, order, requested, null);
		if (request.order().isEmpty() && request.bounds().isEmpty()) return;
		for (var path : view.accessPaths(request)) {
			RelNode result = new ConvexRangeScan(scan, path, condition, expanded, order, offset, fetch);
			if (project != null) {
				result = project.copy(sort.getTraitSet(), result, project.getProjects(), project.getRowType());
			}
			call.transformTo(result);
		}
	}

	private static long requested(long offset, long fetch) {
		return offset + Math.min(fetch, Long.MAX_VALUE - offset);
	}

	// At execution a comparison against a bound SQL null cannot satisfy
	// the conjunction. Return null for an empty result without replanning.
	static TableView.Scan request(RexNode condition, RelCollation order, long requested, DataContext ctx) {
		var parameters = new HashSet<Integer>();
		var equalities = ConvexFilter.equalities(condition, ctx, ctx == null ? parameters : null);
		var bounds = new ArrayList<TableView.Bound>();
		for (var term : RelOptUtil.conjunctions(condition)) {
			if (!(term instanceof RexCall call)) continue;
			var kind = call.getKind();
			boolean lower = kind == SqlKind.GREATER_THAN || kind == SqlKind.GREATER_THAN_OR_EQUAL;
			if (!lower && kind != SqlKind.LESS_THAN && kind != SqlKind.LESS_THAN_OR_EQUAL && kind != SqlKind.EQUALS) continue;
			boolean inclusive = kind == SqlKind.GREATER_THAN_OR_EQUAL || kind == SqlKind.LESS_THAN_OR_EQUAL;
			var operands = call.getOperands();
			int side = operands.get(0) instanceof RexInputRef ? 0 : 1;
			if (!(operands.get(side) instanceof RexInputRef ref)) continue;
			var other = operands.get(1 - side);
			if (ctx != null && other instanceof RexDynamicParam p && ctx.get("?" + p.getIndex()) == null) return null;
			if (kind == SqlKind.EQUALS) continue;
			var value = ConvexFilter.resolveValue(other, ctx);
			if (value == null && !(ctx == null && other instanceof RexDynamicParam)) continue;
			bounds.add(new TableView.Bound(ref.getIndex(), side == 0 ? lower : !lower, inclusive, value));
		}
		var ordering = order.getFieldCollations().stream().map(f -> new TableView.Ordering(
				f.getFieldIndex(), f.getDirection().isDescending(), f.nullDirection == RelFieldCollation.NullDirection.FIRST)).toList();
		return new TableView.Scan(Collections.unmodifiableMap(equalities), Set.copyOf(parameters),
				List.copyOf(bounds), ordering, requested);
	}

	@Override public double estimateRowCount(RelMetadataQuery mq) {
		// The provider costs visited keys. Only the page feeds parent operators.
		double rows = path.rows();
		if (offset instanceof RexLiteral) rows = Math.max(0, rows - ConvexSort.limit(offset, null, 0));
		return fetch instanceof RexLiteral ? Math.min(rows, ConvexSort.limit(fetch, null, Long.MAX_VALUE)) : rows;
	}

	@Override public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		return planner.getCostFactory().makeCost(path.cost(), path.cost(), 0);
	}

	@Override public RelWriter explainTerms(RelWriter writer) {
		return super.explainTerms(writer).item("access", path.name()).item("condition", condition)
				.item("order", order).itemIf("offset", offset, offset != null).itemIf("fetch", fetch, fetch != null)
				.item("candidates", path.rows()).item("cost", path.cost());
	}

	private boolean matches(ACell[] row, DataContext ctx) {
		return condition.isAlwaysTrue() || CVMBool.TRUE.equals(
				ConvexExpressionEvaluator.evaluate(condition, row, getRowType(), ctx));
	}

	ExactScan exact(DataContext ctx) {
		if (offset != null || fetch != null) return null;
		var view = table.unwrap(ConvexTable.class).executingTable(ctx).boundTable(binding);
		return ExactScan.bind(view, expanded, ctx);
	}

	@Override public ConvexEnumerable execute(DataContext ctx) {
		return execute(ctx, null);
	}

	ConvexEnumerable execute(DataContext ctx, List<Integer> projection) {
		var view = table.unwrap(ConvexTable.class).executingTable(ctx).boundTable(binding);
		long skip = ConvexSort.limit(offset, ctx, 0);
		long limit = ConvexSort.limit(fetch, ctx, Long.MAX_VALUE);
		if (limit == 0) return ConvexEnumerable.empty();
		var results = new ArrayList<ACell[]>();
		var request = request(expanded, order, requested(skip, limit), ctx);
		if (request == null) return ConvexEnumerable.empty();
		if (view instanceof TableView.Scannable provider) {
			if ((skip > 0 || projection != null) && ExactScan.complete(expanded, request)) {
				var range = provider.exactRange(request, -1);
				if (range != null) return ExactScan.page(range, skip, limit, projection, ctx);
			}
			long[] remaining = {skip};
			boolean available = provider.tryScan(path.name(), request, candidate -> {
				Cancellation.check(ctx);
				var row = candidate.toCellArray();
				if (!matches(row, ctx)) return true;
				if (remaining[0] > 0) remaining[0]--;
				else results.add(row);
				return results.size() < limit;
			});
			if (available) return ExactScan.project(ConvexEnumerable.of(results), projection);
		}
		ConvexSchemaFactory.unavailablePath(ctx);
		// A write, a late fetch or a second refusal cannot restart. Honour
		// the promised collation and page on the same immutable view.
		view.forEachRow(candidate -> {
			Cancellation.check(ctx);
			var row = candidate.toCellArray();
			if (matches(row, ctx)) results.add(row);
		});
		return ExactScan.project(ConvexSort.finish(results, order, getRowType(), skip, limit), projection);
	}
}
