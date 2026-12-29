package convex.db.calcite.rel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import org.apache.calcite.DataContext;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.CorrelationId;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rex.RexNode;

import com.google.common.collect.Iterators;
import com.google.common.collect.PeekingIterator;

import convex.core.data.ACell;
import convex.core.data.prim.ANumeric;
import convex.core.data.prim.CVMDouble;
import convex.db.calcite.convention.ConvexConvention;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.calcite.eval.ConvexExpressionEvaluator;

/** Sort both inputs by their SQL key columns and merge one matching run at a time. */
public class ConvexMergeJoin extends Join implements ConvexRel {

	public ConvexMergeJoin(RelOptCluster cluster, RelTraitSet traitSet,
			RelNode left, RelNode right, RexNode condition,
			Set<CorrelationId> variablesSet, JoinRelType joinType) {
		super(cluster, traitSet, List.of(), left, right, condition, variablesSet, joinType);
		assert getConvention() == ConvexConvention.INSTANCE;
	}

	@Override
	public ConvexMergeJoin copy(RelTraitSet traitSet, RexNode condition,
			RelNode left, RelNode right, JoinRelType joinType, boolean semiJoinDone) {
		return new ConvexMergeJoin(getCluster(), traitSet, left, right, condition,
			variablesSet, joinType);
	}

	@Override
	public RelOptCost computeSelfCost(RelOptPlanner planner, RelMetadataQuery mq) {
		double leftRows = mq.getRowCount(getLeft());
		double rightRows = mq.getRowCount(getRight());
		double cost = leftRows + rightRows + sortWork(leftRows) + sortWork(rightRows);
		return planner.getCostFactory().makeCost(cost, cost, 0);
	}

	private static double sortWork(double rows) {
		return rows * Math.log1p(rows) / 4;
	}

	@Override public ConvexEnumerable execute(DataContext ctx) {
		var l = EquiJoinCursor.input((ConvexRel) left, ctx);
		var r = EquiJoinCursor.input((ConvexRel) right, ctx);
		return () -> new Cursor(ctx, l.iterator(), r.iterator(), false);
	}

	/** Both variants use the same direction and null placement on each column. */
	final class Cursor extends EquiJoinCursor {
		private final List<Comparator<ACell>> comparators = new ArrayList<>();
		private final PeekingIterator<ACell[]> l, r;
		private Entry group;

		Cursor(DataContext ctx, Iterator<ACell[]> first, Iterator<ACell[]> second, boolean ordered) {
			super(ConvexMergeJoin.this, ctx, false);
			var fields = left.getRowType().getFieldList();
			for (int key : leftKeys) {
				var cmp = ConvexExpressionEvaluator.comparatorFor(fields.get(key).getType().getSqlTypeName());
				comparators.add(Comparator.nullsLast(cmp));
			}
			l = Iterators.peekingIterator(ordered ? first : sorted(first, leftKeys));
			r = Iterators.peekingIterator(ordered ? second : sorted(second, rightKeys));
		}

		private Iterator<ACell[]> sorted(Iterator<ACell[]> input, int[] keys) {
			var rows = new ArrayList<ACell[]>();
			input.forEachRemaining(rows::add);
			rows.sort((a, b) -> compare(a, keys, b, keys));
			return rows.iterator();
		}

		private int compare(ACell[] a, int[] ak, ACell[] b, int[] bk) {
			for (int i = 0; i < ak.length; i++) {
				var x = a[ak[i]];
				var y = b[bk[i]];
				// SQL numeric equality treats negative and positive zero alike.
				if ((x instanceof CVMDouble || y instanceof CVMDouble) && x instanceof ANumeric n
						&& y instanceof ANumeric m && n.doubleValue() == 0 && m.doubleValue() == 0) continue;
				int c = comparators.get(i).compare(x, y);
				if (c != 0) return c;
			}
			return 0;
		}

		@Override boolean advance() {
			while (true) {
				if (group != null) {
					if (l.hasNext() && compare(l.peek(), leftKeys, group.row, rightKeys) == 0) {
						return probe(l.next(), group);
					}
					var done = group;
					group = null;
					if (needsDrain()) return drain(done);
				}
				if (!l.hasNext() && !needsDrain()) return false;
				if (!r.hasNext() && !joinType.generatesNullsOnRight() && joinType != JoinRelType.ANTI) return false;
				if (!l.hasNext() && !r.hasNext()) return false;
				if (l.hasNext() && excluded(l.peek(), leftKeys)) return probe(l.next(), null);
				if (r.hasNext() && excluded(r.peek(), rightKeys)) return drain(new Entry(r.next(), null));
				int order = !l.hasNext() ? 1 : !r.hasNext() ? -1 : compare(l.peek(), leftKeys, r.peek(), rightKeys);
				if (order < 0) return probe(l.next(), null);
				if (order > 0) return drain(new Entry(r.next(), null));

				// Retain only the right duplicates for this key. Reuse them for
				// each left duplicate, tracking individual matches for FULL/RIGHT.
				do {
					group = new Entry(r.next(), group);
				} while (r.hasNext() && compare(l.peek(), leftKeys, r.peek(), rightKeys) == 0);
				return probe(l.next(), group);
			}
		}
	}
}
