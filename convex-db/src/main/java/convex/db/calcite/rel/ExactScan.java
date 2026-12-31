package convex.db.calcite.rel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;

import com.google.common.collect.Iterators;

import convex.core.data.ACell;
import convex.db.calcite.Cancellation;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.lattice.TableView;

/** Bound for one execution only. Never infer exactness from an access path estimate. */
record ExactScan(TableView.Scannable view, TableView.Scan request) {
	private static final TableView.Scan ALL = new TableView.Scan(Map.of(), Set.of(), List.of(), List.of(), Long.MAX_VALUE);

	static ExactScan from(ConvexRel input, DataContext ctx) {
		if (input instanceof ConvexRangeScan range) return range.exact(ctx);
		if (input instanceof ConvexIndexScan index) return index.exact(ctx);
		if (input instanceof ConvexTableScan scan) return bind(scan.view(ctx), null, ctx);
		if (input instanceof ConvexFilter filter && filter.getInput() instanceof ConvexTableScan scan) {
			var expanded = RexUtil.expandSearch(scan.getCluster().getRexBuilder(), null, filter.getCondition(), 2);
			return bind(scan.view(ctx), expanded, ctx);
		}
		return null;
	}

	static ExactScan bind(TableView view, RexNode condition, DataContext ctx) {
		if (!(view instanceof TableView.Scannable provider)) return null;
		if (condition == null) return new ExactScan(provider, ALL);
		var request = ConvexRangeScan.request(condition, RelCollations.EMPTY, Long.MAX_VALUE, ctx);
		return request != null && complete(condition, request) ? new ExactScan(provider, request) : null;
	}

	// Each supported conjunct contributes exactly one bound or one equality.
	// Duplicate equalities collapse in the map and must still be rechecked.
	static boolean complete(RexNode condition, TableView.Scan request) {
		return RelOptUtil.conjunctions(condition).size() == request.equalities().size() + request.bounds().size();
	}

	TableView.Range rows() { return view.exactRange(request, -1); }

	TableView.Range nonNull(int column) {
		var order = List.of(new TableView.Ordering(column, false, false));
		return view.exactRange(new TableView.Scan(request.equalities(), Set.of(), request.bounds(), order, 1), column);
	}

	static ConvexEnumerable page(TableView.Range range, long skip, long limit, List<Integer> projection, DataContext ctx) {
		if (limit == 0 || skip >= range.count()) return ConvexEnumerable.empty();
		var results = new ArrayList<ACell[]>();
		range.visit(skip, projection, row -> {
			Cancellation.check(ctx);
			results.add(row.toCellArray());
			return results.size() < limit;
		});
		return ConvexEnumerable.of(results);
	}

	static ConvexEnumerable project(ConvexEnumerable rows, List<Integer> columns) {
		if (columns == null) return rows;
		return () -> Iterators.transform(rows.iterator(), row -> {
			var projected = new ACell[columns.size()];
			for (int i = 0; i < columns.size(); i++) projected[i] = row[columns.get(i)];
			return projected;
		});
	}
}
