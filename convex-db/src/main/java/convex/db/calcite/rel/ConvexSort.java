package convex.db.calcite.rel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelCollation;
import org.apache.calcite.rel.RelFieldCollation;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Sort;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.DataContext;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.type.SqlTypeName;

import convex.core.data.ACell;
import convex.core.data.prim.AInteger;
import convex.db.calcite.convention.ConvexConvention;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.calcite.eval.ConvexExpressionEvaluator;
import convex.db.lattice.TableView;

/**
 * Sort in CONVEX convention.
 *
 * <p>Sorts ACell[] rows using type-specific comparators selected from
 * the column's SQL type at plan time.
 */
public class ConvexSort extends Sort implements ConvexRel {

	public ConvexSort(RelOptCluster cluster, RelTraitSet traitSet,
			RelNode input, RelCollation collation, RexNode offset, RexNode fetch) {
		super(cluster, traitSet, input, collation, offset, fetch);
		assert getConvention() == ConvexConvention.INSTANCE;
	}

	@Override
	public ConvexSort copy(RelTraitSet traitSet, RelNode input,
			RelCollation collation, RexNode offset, RexNode fetch) {
		return new ConvexSort(getCluster(), traitSet, input, collation, offset, fetch);
	}

	@Override
	public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		double rowCount = mq.getRowCount(this);
		// Sort cost is O(n log n)
		double sortCost = rowCount * Math.log(rowCount + 1);
		return planner.getCostFactory().makeCost(rowCount, sortCost, 0);
	}

	@Override
	public ConvexEnumerable execute(DataContext ctx) {
		return execute(ctx, null);
	}

	ConvexEnumerable execute(DataContext ctx, List<Integer> projection) {
		ConvexRel inputRel = (ConvexRel) getInput();
		long skip = limit(offset, ctx, 0);
		long take = limit(fetch, ctx, Long.MAX_VALUE);
		// A large or parameterised offset can make Calcite choose a sort.
		// An exact range can skip matching rows by rank on the executing view.
		if (skip > 0 || take < Long.MAX_VALUE || projection != null) {
			var page = indexedPage(inputRel, ctx, skip, take, projection);
			if (page != null) return page;
		}
		ConvexEnumerable input = inputRel.execute(ctx);

		List<ACell[]> rows = new ArrayList<>();
		// LIMIT without a remaining sort can stop a streaming join early.
		if (collation.getFieldCollations().isEmpty()) {
			if (take == 0) return ConvexEnumerable.empty();
			for (var row : input) {
				if (skip > 0) { skip--; continue; }
				rows.add(row);
				if (rows.size() == take) break;
			}
			return ExactScan.project(ConvexEnumerable.of(rows), projection);
		}
		for (ACell[] row : input) {
			rows.add(row);
		}

		return ExactScan.project(finish(rows, collation, getInput().getRowType(), skip, take), projection);
	}

	private ConvexEnumerable indexedPage(ConvexRel input, DataContext ctx, long skip, long take, List<Integer> projection) {
		List<Integer> columns = null;
		if (input instanceof ConvexProject project) {
			columns = project.columns();
			if (columns == null) return null;
			input = (ConvexRel) project.getInput();
		}
		var scan = ExactScan.from(input, ctx);
		if (scan == null) return null;
		var order = new ArrayList<TableView.Ordering>();
		for (var field : collation.getFieldCollations()) {
			int i = field.getFieldIndex();
			order.add(new TableView.Ordering(columns == null ? i : columns.get(i), field.getDirection().isDescending(),
					field.nullDirection == RelFieldCollation.NullDirection.FIRST));
		}
		var request = scan.request();
		var range = scan.view().exactRange(new TableView.Scan(request.equalities(), request.parameters(),
				request.bounds(), List.copyOf(order), skip + Math.min(take, Long.MAX_VALUE - skip)), -1);
		if (range == null) return null;
		// Calcite can place a projection on either side of the sort.
		if (projection == null) projection = columns;
		else if (columns != null) projection = projection.stream().map(columns::get).toList();
		return ExactScan.page(range, skip, take, projection, ctx);
	}

	static long limit(RexNode node, DataContext ctx, long defaultValue) {
		if (node == null) return defaultValue;
		ACell value = ConvexFilter.resolveValue(node, ctx);
		if (value instanceof AInteger n && n.isLong() && n.longValue() >= 0) return n.longValue();
		throw new IllegalArgumentException("OFFSET and FETCH require non-negative integers");
	}

	static ConvexEnumerable finish(List<ACell[]> rows, RelCollation collation, RelDataType rowType, long offset, long fetch) {
		if (!collation.getFieldCollations().isEmpty()) {
			rows.sort(createComparator(collation, rowType));
		}
		int start = (int) Math.min(offset, rows.size());
		int end = start + (int) Math.min(fetch, rows.size() - start);
		return ConvexEnumerable.of(rows.subList(start, end));
	}

	/**
	 * Creates a row comparator by selecting a type-specific cell comparator
	 * for each sort field based on the column's SQL type.
	 */
	private static Comparator<ACell[]> createComparator(RelCollation collation, RelDataType inputRowType) {
		List<RelFieldCollation> fields = collation.getFieldCollations();
		List<RelDataTypeField> fieldList = inputRowType.getFieldList();

		// Pre-select a comparator per sort field
		int n = fields.size();
		int[] indices = new int[n];
		Comparator<ACell>[] comparators = new Comparator[n];

		for (int i = 0; i < n; i++) {
			RelFieldCollation field = fields.get(i);
			int index = field.getFieldIndex();
			indices[i] = index;

			SqlTypeName sqlType = (index < fieldList.size())
				? fieldList.get(index).getType().getSqlTypeName()
				: SqlTypeName.ANY;

			Comparator<ACell> cmp = ConvexExpressionEvaluator.comparatorFor(sqlType);

			// Wrap with direction and null handling
			boolean nullsFirst = (field.nullDirection == RelFieldCollation.NullDirection.FIRST);
			boolean desc = field.getDirection().isDescending();
			comparators[i] = ConvexExpressionEvaluator.nullSafeComparator(cmp, nullsFirst, desc);
		}

		return (row1, row2) -> {
			for (int i = 0; i < n; i++) {
				int idx = indices[i];
				ACell a = idx < row1.length ? row1[idx] : null;
				ACell b = idx < row2.length ? row2[idx] : null;
				int cmp = comparators[i].compare(a, b);
				if (cmp != 0) return cmp;
			}
			return 0;
		};
	}

}
