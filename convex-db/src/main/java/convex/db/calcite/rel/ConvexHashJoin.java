package convex.db.calcite.rel;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelWriter;
import org.apache.calcite.rel.core.CorrelationId;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.type.SqlTypeName;

import convex.core.data.ACell;
import convex.core.data.Vectors;
import convex.core.data.prim.ANumeric;
import convex.core.data.prim.CVMDouble;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;

/** Build a temporary multimap on one input and probe it with the other. */
public final class ConvexHashJoin extends Join implements ConvexRel {
	private final boolean buildLeft;

	public ConvexHashJoin(RelOptCluster cluster, RelTraitSet traits, RelNode left, RelNode right,
			RexNode condition, Set<CorrelationId> variables, JoinRelType type, boolean buildLeft) {
		super(cluster, traits, List.of(), left, right, condition, variables, type);
		this.buildLeft = buildLeft;
	}

	@Override public ConvexHashJoin copy(RelTraitSet traits, RexNode condition, RelNode left, RelNode right,
			JoinRelType type, boolean semiJoinDone) {
		return new ConvexHashJoin(getCluster(), traits, left, right, condition, variablesSet, type, buildLeft);
	}

	@Override public RelWriter explainTerms(RelWriter writer) {
		return super.explainTerms(writer).item("build", buildLeft ? "left" : "right");
	}

	@Override public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		double l = mq.getRowCount(left), r = mq.getRowCount(right);
		// Charge an extra operation for each retained entry.
		double work = l + r + (buildLeft ? l : r);
		return planner.getCostFactory().makeCost(work, work, 0);
	}

	@Override public ConvexEnumerable execute(DataContext ctx) {
		var l = EquiJoinCursor.input((ConvexRel) left, ctx);
		var r = EquiJoinCursor.input((ConvexRel) right, ctx);
		return () -> new Cursor(ctx, buildLeft ? l : r, buildLeft ? r : l);
	}

	// Only this execution-local store knows the bucket representation. Keep
	// cell keys so a persistent implementation can use the same key semantics.
	private static final class Buckets {
		private final HashMap<ACell, EquiJoinCursor.Entry> map = new HashMap<>();
		void add(ACell key, ACell[] row) {
			map.compute(key, (k, head) -> new EquiJoinCursor.Entry(row, head));
		}
		EquiJoinCursor.Entry get(ACell key) { return map.get(key); }
		Iterator<EquiJoinCursor.Entry> groups() { return map.values().iterator(); }
	}

	private final class Cursor extends EquiJoinCursor {
		final Buckets buckets = new Buckets();
		final boolean[] approximate;
		final Iterator<ACell[]> probes;
		final int[] probeKeys;
		Iterator<Entry> groups;
		Entry excludedRows;

		Cursor(DataContext ctx, ConvexEnumerable build, ConvexEnumerable stream) {
			super(ConvexHashJoin.this, ctx, buildLeft);
			approximate = new boolean[leftKeys.length];
			for (int i = 0; i < leftKeys.length; i++) {
				approximate[i] = approximate(left, leftKeys[i]) || approximate(right, rightKeys[i]);
			}
			var keys = buildLeft ? leftKeys : rightKeys;
			for (var row : build) {
				if (!excluded(row, keys)) buckets.add(key(row, keys), row);
				else if (needsDrain()) excludedRows = new Entry(row, excludedRows);
			}
			probes = stream.iterator();
			probeKeys = buildLeft ? rightKeys : leftKeys;
		}

		@Override boolean advance() {
			if (probes.hasNext()) {
				var row = probes.next();
				return probe(row, excluded(row, probeKeys) ? null : buckets.get(key(row, probeKeys)));
			}
			if (!needsDrain()) return false;
			if (groups == null) groups = buckets.groups();
			if (groups.hasNext()) return drain(groups.next());
			if (excludedRows == null) return false;
			var rest = excludedRows;
			excludedRows = null;
			return drain(rest);
		}

		private ACell key(ACell[] row, int[] keys) {
			if (keys.length == 1) return part(row[keys[0]], 0);
			var parts = new ACell[keys.length];
			for (int i = 0; i < keys.length; i++) parts[i] = part(row[keys[i]], i);
			return Vectors.create(parts);
		}

		private ACell part(ACell value, int index) {
			// SQL compares mixed numeric values as doubles and equates both
			// zero signs. Large integers can share a bucket but are rechecked.
			if (approximate[index] && value instanceof ANumeric n) {
				double d = n.doubleValue();
				return CVMDouble.create(d == 0 ? 0 : d);
			}
			return value;
		}
	}

	private static boolean approximate(RelNode input, int key) {
		var type = input.getRowType().getFieldList().get(key).getType().getSqlTypeName();
		// Convex BIGINT appears as DECIMAL to Calcite. Keep all integer bits
		// when both inputs are known to be exact, even above 2^53.
		if (type == SqlTypeName.DECIMAL) {
			if (input instanceof ConvexProject p && p.columns() != null) {
				key = p.columns().get(key);
				input = p.getInput();
			}
			if (input instanceof ConvexTableScan scan
					&& "BIGINT".equals(scan.getBinding().columnTypes()[key].typeName())) return false;
		}
		return switch (type) {
			case ANY, REAL, FLOAT, DOUBLE, DECIMAL -> true;
			default -> false;
		};
	}
}
