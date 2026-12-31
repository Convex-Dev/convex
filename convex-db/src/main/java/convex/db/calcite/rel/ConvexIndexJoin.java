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
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelWriter;
import org.apache.calcite.rel.SingleRel;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.validate.SqlValidatorUtil;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.db.calcite.Cancellation;
import convex.db.calcite.ConvexSchemaFactory;
import convex.db.calcite.ConvexTable;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.calcite.eval.ConvexExpressionEvaluator;
import convex.db.lattice.TableView;

/**
 * Indexed nested loop. Only the driving input is a child: the other table
 * is opened once per execution and charged per probe, never as a full scan.
 */
public final class ConvexIndexJoin extends SingleRel implements ConvexRel {
	private record Key(int driver, int column, boolean excludeNull) {}
	private record Probe(ConvexTableScan scan, List<Integer> columns, RexNode filter,
			List<Key> keys, boolean left, JoinRelType type, RexNode condition, RelDataType combined) {}

	private final Probe probe;
	private final TableView.AccessPath path;
	private final boolean keyed;

	private ConvexIndexJoin(RelNode driver, RelTraitSet traits, RelDataType resultType,
			Probe probe, TableView.AccessPath path, boolean keyed) {
		super(driver.getCluster(), traits, driver);
		this.rowType = resultType;
		this.probe = probe;
		this.path = path;
		this.keyed = keyed;
	}

	/** Offer only probes on the non-preserved side of an outer, semi or anti join. */
	public static void offer(RelOptRuleCall call, boolean left, ConvexTableScan scan,
			ConvexProject project, ConvexFilter filter) {
		ConvexJoin join = call.rel(0);
		var type = join.getJoinType();
		boolean allowed = switch (type) {
			case INNER -> true;
			case RIGHT -> left;
			case LEFT, SEMI, ANTI -> !left;
			default -> false;
		};
		if (!allowed || !join.getVariablesSet().isEmpty()) return;
		var info = join.analyzeCondition();
		if (info.leftKeys.isEmpty() || (project != null && project.columns() == null)) return;
		var columns = project == null ? null : project.columns();
		var driver = left ? join.getRight() : join.getLeft();
		var keys = new ArrayList<Key>();
		var ordinals = new HashSet<Integer>();
		for (int i = 0; i < info.leftKeys.size(); i++) {
			int outer = (left ? info.rightKeys : info.leftKeys).getInt(i);
			int inner = (left ? info.leftKeys : info.rightKeys).getInt(i);
			int column = columns == null ? inner : columns.get(inner);
			var sqlType = scan.getRowType().getFieldList().get(column).getType().getSqlTypeName();
			// Dynamic numeric equality can cross cell types even for identical
			// SQL declarations. Only probe on keys with a known common type.
			if (sqlType == SqlTypeName.ANY || sqlType != driver.getRowType().getFieldList().get(outer).getType().getSqlTypeName()) continue;
			if (!ordinals.add(column)) continue;
			keys.add(new Key(outer, column, i >= info.nullExclusionFlags.size() || info.nullExclusionFlags.get(i)));
		}
		if (keys.isEmpty()) return;
		var table = scan.getTable().unwrap(ConvexTable.class);
		if (table == null) return;
		var view = table.boundTable(scan.getBinding());
		var combined = type.projectsRight() ? join.getRowType()
				: SqlValidatorUtil.createJoinType(join.getCluster().getTypeFactory(),
						join.getLeft().getRowType(), join.getRight().getRowType(), null, List.of());
		var probe = new Probe(scan, columns, filter == null ? null : filter.getCondition(),
				List.copyOf(keys), left, type, join.getCondition(), combined);
		var traits = join.getTraitSet().replace(RelCollations.EMPTY);
		if (view instanceof TableView.Indexed indexed) {
			var paths = indexed.accessPaths(Map.of(), Set.copyOf(ordinals));
			for (var path : paths) {
				call.transformTo(new ConvexIndexJoin(driver, traits, join.getRowType(), probe, path, false));
			}
			if (!paths.isEmpty()) return;
		}
		if (view instanceof TableView.Keyed) {
			var pk = scan.getBinding().primaryKey();
			if (pk.isEmpty() || !ordinals.containsAll(pk)) return;
			if (keys.stream().anyMatch(k -> pk.contains(k.column) && !k.excludeNull)) return;
			var path = new TableView.AccessPath("PRIMARY", 1, 1);
			call.transformTo(new ConvexIndexJoin(driver, traits, join.getRowType(), probe, path, true));
		}
	}

	@Override public ConvexIndexJoin copy(RelTraitSet traits, List<RelNode> inputs) {
		return new ConvexIndexJoin(sole(inputs), traits, getRowType(), probe, path, keyed);
	}

	@Override public double estimateRowCount(RelMetadataQuery mq) {
		double rows = mq.getRowCount(getInput());
		if (!probe.type.projectsRight()) return rows;
		return rows * Math.max(probe.type == JoinRelType.INNER ? 0 : 1, path.rows());
	}

	@Override public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		double cost = mq.getRowCount(getInput()) * (1 + path.cost());
		return planner.getCostFactory().makeCost(cost, cost, 0);
	}

	@Override public RelWriter explainTerms(RelWriter out) {
		return super.explainTerms(out).item("table", probe.scan.getTable().getQualifiedName())
				.item("access", path.name()).item("probeLeft", probe.left).item("joinType", probe.type)
				.item("condition", probe.condition).itemIf("projection", probe.columns, probe.columns != null)
				.itemIf("filter", probe.filter, probe.filter != null).item("costPerProbe", path.cost());
	}

	@Override public ConvexEnumerable execute(DataContext ctx) {
		var view = probe.scan.view(ctx);
		var results = new ArrayList<ACell[]>();
		List<AVector<ACell>> fallback = null;
		var types = probe.scan.getBinding().columnTypes();
		for (var outer : ((ConvexRel) getInput()).execute(ctx)) {
			Cancellation.check(ctx);
			Map<Integer, ACell> values = new HashMap<>();
			boolean excluded = false, probed = true;
			for (var key : probe.keys) {
				var value = outer[key.driver];
				if (value == null && key.excludeNull) { excluded = true; break; }
				// The SQL types match, but an integer column can face a double.
				var cell = value == null ? null : ConvexFilter.probeCell(types[key.column], value);
				if (value != null && cell == null) probed = false;
				values.put(key.column, cell);
			}
			boolean[] matched = {false};
			if (!excluded) {
				Consumer<AVector<ACell>> accept = candidate -> {
					Cancellation.check(ctx);
					if (matched[0] && !probe.type.projectsRight()) return;
					if (probe.filter != null && !CVMBool.TRUE.equals(ConvexExpressionEvaluator.evaluate(
							probe.filter, candidate.toCellArray(), probe.scan.getRowType(), ctx))) return;
					// Providers may use a prefix or a coarser comparator. Check the
					// entire ON clause, including the columns used for the probe.
					var row = combine(outer, candidate);
					if (!CVMBool.TRUE.equals(ConvexExpressionEvaluator.evaluate(probe.condition, row, probe.combined, ctx))) return;
					matched[0] = true;
					if (probe.type.projectsRight()) results.add(row);
				};
				if (!probed || !lookup(view, values, accept)) {
					// A second refusal or a write cannot replan. Materialise the
					// fallback at most once, from the very same bound snapshot.
					// A value no single key can find is no reason to replan.
					if (fallback == null) {
						if (probed) ConvexSchemaFactory.unavailablePath(ctx);
						fallback = new ArrayList<>();
						view.forEachRow(fallback::add);
					}
					fallback.forEach(accept);
				}
			}
			if (!probe.type.projectsRight()) {
				if (matched[0] == (probe.type == JoinRelType.SEMI)) results.add(outer);
			} else if (!matched[0] && probe.type != JoinRelType.INNER) {
				results.add(combine(outer, null));
			}
		}
		return ConvexEnumerable.of(results);
	}

	private boolean lookup(TableView view, Map<Integer, ACell> values, Consumer<AVector<ACell>> accept) {
		if (!keyed) return view instanceof TableView.Indexed indexed
				&& indexed.tryCandidates(path.name(), Collections.unmodifiableMap(values), accept);
		if (!(view instanceof TableView.Keyed primary)) return false;
		var keys = probe.scan.getBinding().primaryKey();
		ACell key = keys.size() == 1 ? values.get(keys.getFirst()) : Vectors.create(keys.stream().map(values::get).toList());
		var row = primary.selectByKey(key);
		if (row != null) accept.accept(row);
		return true;
	}

	private ACell[] combine(ACell[] outer, AVector<ACell> candidate) {
		int width = probe.combined.getFieldCount() - outer.length;
		var row = new ACell[probe.combined.getFieldCount()];
		System.arraycopy(outer, 0, row, probe.left ? width : 0, outer.length);
		if (candidate != null) {
			int start = probe.left ? 0 : outer.length;
			for (int i = 0; i < width; i++) row[start + i] = candidate.get(probe.columns == null ? i : probe.columns.get(i));
		}
		return row;
	}
}
