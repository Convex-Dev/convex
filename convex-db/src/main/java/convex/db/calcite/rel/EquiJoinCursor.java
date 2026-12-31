package convex.db.calcite.rel;

import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.sql.validate.SqlValidatorUtil;

import com.google.common.collect.AbstractIterator;
import com.google.common.collect.Iterators;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.prim.CVMBool;
import convex.db.calcite.Cancellation;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;
import convex.db.calcite.eval.ConvexExpressionEvaluator;
import convex.db.lattice.TableView;

/** Shared match and outer-row handling. Each iterator owns its match flags. */
abstract class EquiJoinCursor extends AbstractIterator<ACell[]> {
	static final class Entry {
		final ACell[] row;
		final Entry next;
		boolean matched;

		Entry(ACell[] row, Entry next) {
			this.row = row;
			this.next = next;
		}
	}

	private final Join join;
	private final DataContext ctx;
	private final boolean buildLeft;
	private final RelDataType combined;
	private final int leftWidth;
	private final JoinRelType type;
	private final boolean[] excludeNull;
	final int[] leftKeys, rightKeys;

	private ACell[] probe;
	private Entry pending;
	private boolean matched;

	EquiJoinCursor(Join join, DataContext ctx, boolean buildLeft) {
		this.join = join;
		this.ctx = ctx;
		this.buildLeft = buildLeft;
		type = join.getJoinType();
		var left = join.getLeft().getRowType();
		leftWidth = left.getFieldCount();
		combined = type.projectsRight() ? join.getRowType() : SqlValidatorUtil.createJoinType(
				join.getCluster().getTypeFactory(), left, join.getRight().getRowType(), null, List.of());
		var info = join.analyzeCondition();
		leftKeys = info.leftKeys.toIntArray();
		rightKeys = info.rightKeys.toIntArray();
		excludeNull = new boolean[leftKeys.length];
		for (int i = 0; i < excludeNull.length; i++) {
			excludeNull[i] = i >= info.nullExclusionFlags.size() || info.nullExclusionFlags.get(i);
		}
	}

	/** Use a snapshot iterator when possible, including on the probe side of a hash join. */
	static ConvexEnumerable input(ConvexRel rel, DataContext ctx) {
		var source = rel;
		List<Integer> columns = null;
		if (rel instanceof ConvexProject project && project.columns() != null) {
			source = (ConvexRel) project.getInput();
			columns = project.columns();
		}
		if (source instanceof ConvexTableScan scan && scan.view(ctx) instanceof TableView.Scannable provider) {
			var rows = provider.orderedRows(List.of(), columns);
			if (rows != null) return cells(rows, ctx);
		}
		return rel.execute(ctx);
	}

	static ConvexEnumerable cells(TableView.OrderedRows rows, DataContext ctx) {
		return () -> Iterators.transform(rows.rows().iterator(), row -> {
			Cancellation.check(ctx);
			return row.toCellArray();
		});
	}

	final boolean excluded(ACell[] row, int[] keys) {
		for (int i = 0; i < keys.length; i++) if (excludeNull[i] && row[keys[i]] == null) return true;
		return false;
	}

	/** Supply the next probe and its candidates, or drain a completed group. */
	abstract boolean advance();

	final boolean probe(ACell[] row, Entry candidates) {
		probe = row;
		pending = candidates;
		matched = false;
		return true;
	}

	final boolean drain(Entry group) {
		pending = group;
		return true;
	}

	final boolean needsDrain() {
		return buildLeft ? type.generatesNullsOnRight() || !type.projectsRight() : type.generatesNullsOnLeft();
	}

	@Override protected final ACell[] computeNext() {
		while (true) {
			while (pending != null) {
				Cancellation.check(ctx);
				var candidate = pending;
				pending = candidate.next;
				if (probe == null) {
					var row = finish(candidate.row, buildLeft, candidate.matched);
					if (row != null) return row;
					continue;
				}
				if (buildLeft && !type.projectsRight() && candidate.matched) continue;
				var row = buildLeft ? combine(candidate.row, probe) : combine(probe, candidate.row);
				// Hash buckets and comparator ties are only candidates. Recheck
				// SQL equality, null semantics and residuals with current parameters.
				if (!CVMBool.TRUE.equals(ConvexExpressionEvaluator.evaluate(join.getCondition(), row, combined, ctx))) continue;
				matched = candidate.matched = true;
				if (type.projectsRight()) return row;
				if (!buildLeft) pending = null;
			}
			if (probe != null) {
				var row = finish(probe, !buildLeft, matched);
				probe = null;
				if (row != null) return row;
			}
			if (!advance()) return endOfData();
		}
	}

	private ACell[] finish(ACell[] row, boolean left, boolean found) {
		if (!type.projectsRight()) return left && found == (type == JoinRelType.SEMI) ? row : null;
		if (found) return null;
		if (left) return type.generatesNullsOnRight() ? combine(row, null) : null;
		return type.generatesNullsOnLeft() ? combine(null, row) : null;
	}

	private ACell[] combine(ACell[] left, ACell[] right) {
		var row = new ACell[combined.getFieldCount()];
		if (left != null) System.arraycopy(left, 0, row, 0, leftWidth);
		if (right != null) System.arraycopy(right, 0, row, leftWidth, row.length - leftWidth);
		return row;
	}
}
