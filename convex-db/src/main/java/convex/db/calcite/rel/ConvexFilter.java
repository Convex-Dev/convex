package convex.db.calcite.rel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlKind;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMDouble;
import convex.db.calcite.Cancellation;
import convex.db.calcite.ConvexTable;
import convex.db.calcite.ConvexType;
import convex.db.calcite.convention.ConvexConvention;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.calcite.eval.ConvexExpressionEvaluator;
import convex.db.lattice.TableView;

/**
 * Filter in CONVEX convention.
 *
 * <p>Filters ACell[] rows using CVM-native comparisons. When the filter
 * is a primary key equality ({@code WHERE id = literal} or {@code WHERE id = ?param})
 * over a ConvexTableScan, the filter is pushed down to {@code selectByKey()}
 * when the table offers a point lookup for that key. Indexed views can also
 * narrow a scan using equality constraints from a conjunction.
 *
 * <p>Dynamic parameters from PreparedStatements are resolved via the
 * DataContext passed through the ConvexRel execution pipeline.
 */
public class ConvexFilter extends Filter implements ConvexRel {

	public ConvexFilter(RelOptCluster cluster, RelTraitSet traitSet,
			RelNode input, RexNode condition) {
		super(cluster, traitSet, input, condition);
		assert getConvention() == ConvexConvention.INSTANCE;
	}

	@Override
	public ConvexFilter copy(RelTraitSet traitSet, RelNode input, RexNode condition) {
		return new ConvexFilter(getCluster(), traitSet, input, condition);
	}

	@Override
	public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		double rowCount = mq.getRowCount(this);
		return planner.getCostFactory().makeCost(rowCount, rowCount, 0);
	}

	/** Alternatives for Calcite. Bind parameter values only at execution. */
	public List<TableView.AccessPath> accessPaths(ConvexTableScan scan) {
		var parameters = new HashSet<Integer>();
		var literals = equalities(condition, null, parameters);
		if (literals.isEmpty() && parameters.isEmpty()) return List.of();
		var table = scan.getTable().unwrap(ConvexTable.class);
		if (table == null) return List.of();
		var view = table.boundTable(scan.getBinding());
		if (view instanceof TableView.Indexed indexed) {
			return indexed.accessPaths(Collections.unmodifiableMap(literals), Set.copyOf(parameters));
		}
		if (view instanceof TableView.Keyed && scan.hasFirstColumnKey() && hasPrimaryKeyEquality(condition)) {
			return List.of(new TableView.AccessPath("PRIMARY", 1, 1));
		}
		return List.of();
	}

	/**
	 * Checks if a condition contains a primary key equality (column[0] = value/param).
	 */
	private static boolean hasPrimaryKeyEquality(RexNode condition) {
		if (!(condition instanceof RexCall call)) return false;
		if (call.getKind() == SqlKind.AND) {
			for (var term : call.getOperands()) if (hasPrimaryKeyEquality(term)) return true;
			return false;
		}
		if (call.getKind() != SqlKind.EQUALS) return false;
		var operands = call.getOperands();
		if (operands.size() != 2) return false;
		if (operands.get(0) instanceof RexInputRef ref && ref.getIndex() == 0) {
			return operands.get(1) instanceof RexLiteral || operands.get(1) instanceof RexDynamicParam;
		}
		if (operands.get(1) instanceof RexInputRef ref && ref.getIndex() == 0) {
			return operands.get(0) instanceof RexLiteral || operands.get(0) instanceof RexDynamicParam;
		}
		return false;
	}

	@Override
	public ConvexEnumerable execute(DataContext ctx) {
		ConvexEnumerable pushed = tryIndexLookup(ctx);
		if (pushed != null) return pushed;

		// Fallback: full scan + filter
		ConvexRel inputRel = (ConvexRel) getInput();
		ConvexEnumerable input = inputRel.execute(ctx);

		List<ACell[]> result = new ArrayList<>();
		for (ACell[] row : input) {
			Cancellation.check(ctx);
			ACell evaluated = ConvexExpressionEvaluator.evaluate(condition, row, getRowType(), ctx);
			if (evaluated instanceof CVMBool b && b.booleanValue()) {
				result.add(row);
			}
		}

		return ConvexEnumerable.of(result);
	}

	private ConvexEnumerable tryIndexLookup(DataContext ctx) {
		if (!(getInput() instanceof ConvexTableScan scan)) return null;
		var constraints = equalities(condition, ctx, null);
		if (constraints.isEmpty()) return null;

		ConvexTable convexTable = scan.getTable().unwrap(ConvexTable.class);
		if (convexTable == null) return null;
		convexTable = convexTable.executingTable(ctx);

		// The lookup reads the scan's table, so only under the binding the scan was planned against
		TableView view = convexTable.boundTable(scan.getBinding());
		return filterTable(ctx, view, condition, getRowType(), constraints, null);
	}

	static boolean isPrimaryLookup(TableView view, RexNode condition) {
		return !(view instanceof TableView.Indexed) && view.getBinding().primaryKey().equals(List.of(0))
				&& hasPrimaryKeyEquality(condition);
	}

	/** A double below this magnitude equals at most one integer. */
	private static final double EXACT_INTEGERS = 0x1p53;

	/**
	 * The cell to look up for rows whose column equals a value in SQL. Key lookups
	 * compare cells, but SQL compares an integer with a double as doubles, so a
	 * double needs the integer it could equal. The caller rechecks the predicate,
	 * which rejects a fraction.
	 *
	 * @return Cell to look up, or null if several integers can equal the value and
	 *         only a scan finds them all
	 */
	static ACell probeCell(TableView.ColumnType type, ACell value) {
		if (!(value instanceof CVMDouble d)) return value;
		return switch (type.typeName()) {
			case "INTEGER", "BIGINT" -> {
				double magnitude = Math.abs(d.doubleValue());
				if (magnitude < EXACT_INTEGERS) yield d.toInteger();
				// NaN and infinity equal no integer, so looking them up finds nothing.
				yield magnitude <= Double.MAX_VALUE ? null : value;
			}
			default -> value;
		};
	}

	/** Equality constraints as cells to look up, without those that need a scan. */
	private static Map<Integer, ACell> probes(TableView view, Map<Integer, ACell> constraints) {
		var types = view.getBinding().columnTypes();
		var result = new HashMap<Integer, ACell>();
		constraints.forEach((column, value) -> {
			var probe = value == null ? null : probeCell(types[column], value);
			if (value == null || probe != null) result.put(column, probe);
		});
		return result;
	}

	static ConvexEnumerable filterTable(DataContext ctx, TableView view, RexNode condition, RelDataType rowType,
			Map<Integer, ACell> equalities, String path) {
		var constraints = probes(view, equalities);
		// Recheck every predicate, including probed columns. An index may group
		// values (for example case variants) that SQL considers distinct.
		List<ACell[]> result = new ArrayList<>();
		Consumer<AVector<ACell>> filter = row -> {
			Cancellation.check(ctx);
			var cells = row.toCellArray();
			if (CVMBool.TRUE.equals(ConvexExpressionEvaluator.evaluate(condition, cells, rowType, ctx))) {
				result.add(cells);
			}
		};
		if (view instanceof TableView.Keyed keyed && isPrimaryLookup(view, condition) && constraints.get(0) != null) {
			var row = keyed.selectByKey(constraints.get(0));
			if (row != null) filter.accept(row);
			return ConvexEnumerable.of(result);
		}
		if (!constraints.isEmpty() && view instanceof TableView.Indexed indexed) {
			boolean visited = path == null ? indexed.tryCandidates(constraints, filter)
					: indexed.tryCandidates(path, constraints, filter);
			if (visited) return ConvexEnumerable.of(result);
		}
		view.forEachRow(filter);
		return ConvexEnumerable.of(result);
	}

	static Map<Integer, ACell> equalities(RexNode condition, DataContext ctx, Set<Integer> parameters) {
		Map<Integer, ACell> result = new HashMap<>();
		for (var term : RelOptUtil.conjunctions(condition)) {
			if (!(term instanceof RexCall call)) continue;
			var operands = call.getOperands();
			if (call.getKind() == SqlKind.IS_NULL && operands.get(0) instanceof RexInputRef ref) {
				result.put(ref.getIndex(), null);
			} else if (call.getKind() == SqlKind.EQUALS && operands.size() == 2) {
				for (int i = 0; i < 2; i++) {
					if (!(operands.get(i) instanceof RexInputRef ref)) continue;
					var operand = operands.get(1 - i);
					if (parameters != null && operand instanceof RexDynamicParam) parameters.add(ref.getIndex());
					ACell value = resolveValue(operand, ctx);
					if (value != null) result.put(ref.getIndex(), value);
				}
			}
		}
		if (parameters != null) parameters.removeAll(result.keySet());
		return result;
	}

	/**
	 * Resolves a RexNode to an ACell value. Handles literals and dynamic params.
	 */
	static ACell resolveValue(RexNode node, DataContext ctx) {
		if (node instanceof RexLiteral lit) {
			return ConvexExpressionEvaluator.literalToCell(lit);
		}
		if (node instanceof RexDynamicParam param && ctx != null) {
			Object val = ctx.get("?" + param.getIndex());
			if (val != null) {
				return ConvexType.ANY.toCell(val);
			}
		}
		return null;
	}
}
