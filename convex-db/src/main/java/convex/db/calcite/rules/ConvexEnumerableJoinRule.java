package convex.db.calcite.rules;

import java.util.ArrayList;
import java.util.List;

import org.apache.calcite.adapter.enumerable.EnumerableConvention;
import org.apache.calcite.adapter.enumerable.EnumerableProject;
import org.apache.calcite.adapter.enumerable.EnumerableRules;
import org.apache.calcite.plan.Convention;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.convert.ConverterRule;
import org.apache.calcite.rel.logical.LogicalJoin;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeName;

import convex.db.calcite.ConvexTypeSystem;

/**
 * Hashes DECIMAL join keys by value in Calcite's Enumerable join. That join uses
 * {@code BigDecimal.equals}, which distinguishes 5 from 5.00, but the scale of a
 * converted cell follows its value rather than its column. As in a Convex hash
 * join, rows meet on the key as a double and then compare the exact values.
 */
public class ConvexEnumerableJoinRule extends ConverterRule {
	private static final ConverterRule STANDARD = (ConverterRule) EnumerableRules.ENUMERABLE_JOIN_RULE;
	public static final ConvexEnumerableJoinRule INSTANCE = new ConvexEnumerableJoinRule();

	private ConvexEnumerableJoinRule() {
		super(Config.INSTANCE.withConversion(LogicalJoin.class, Convention.NONE,
				EnumerableConvention.INSTANCE, "ConvexEnumerableJoinRule")
				.withRuleFactory(config -> INSTANCE));
	}

	/** One input and the columns of its original row, with any hash keys after them. */
	private static final class Side {
		final RelNode input;
		final int width;
		final List<RexNode> columns = new ArrayList<>();
		final List<String> names;

		Side(RelNode input) {
			this.input = input;
			width = input.getRowType().getFieldCount();
			names = new ArrayList<>(input.getRowType().getFieldNames());
			for (int i = 0; i < width; i++) columns.add(input.getCluster().getRexBuilder().makeInputRef(input, i));
		}

		RelDataType type(int column) { return columns.get(column).getType(); }

		int addHashKey(int column) {
			var factory = input.getCluster().getTypeFactory();
			var type = factory.createTypeWithNullability(factory.createSqlType(SqlTypeName.DOUBLE), type(column).isNullable());
			columns.add(input.getCluster().getRexBuilder().makeCast(type, columns.get(column)));
			names.add("$key" + columns.size());
			return columns.size() - 1;
		}

		RelNode project() {
			var project = LogicalProject.create(input, List.of(), columns, names);
			// A hash join needs no order, and an input can offer several at once.
			return project.copy(project.getTraitSet().replace(RelCollations.EMPTY), project.getInputs());
		}
	}

	@Override
	public RelNode convert(RelNode rel) {
		LogicalJoin join = (LogicalJoin) rel;
		var info = join.analyzeCondition();
		var left = new Side(join.getLeft());
		var right = new Side(join.getRight());
		if (join.getCluster().getTypeFactory().getTypeSystem() != ConvexTypeSystem.INSTANCE
				|| info.leftKeys.stream().noneMatch(key -> left.type(key).getSqlTypeName() == SqlTypeName.DECIMAL)) {
			return STANDARD.convert(rel);
		}

		int pairs = info.leftKeys.size();
		var hashLeft = new int[pairs];
		var hashRight = new int[pairs];
		for (int i = 0; i < pairs; i++) {
			hashLeft[i] = info.leftKeys.getInt(i);
			hashRight[i] = info.rightKeys.getInt(i);
			if (left.type(hashLeft[i]).getSqlTypeName() != SqlTypeName.DECIMAL) continue;
			hashLeft[i] = left.addHashKey(hashLeft[i]);
			hashRight[i] = right.addHashKey(hashRight[i]);
		}

		var rex = join.getCluster().getRexBuilder();
		int shift = left.columns.size();
		var terms = new ArrayList<RexNode>();
		for (int i = 0; i < pairs; i++) {
			boolean nullSafe = i < info.nullExclusionFlags.size() && !info.nullExclusionFlags.get(i);
			terms.add(rex.makeCall(nullSafe ? SqlStdOperatorTable.IS_NOT_DISTINCT_FROM : SqlStdOperatorTable.EQUALS,
					rex.makeInputRef(left.columns.get(hashLeft[i]).getType(), hashLeft[i]),
					rex.makeInputRef(right.columns.get(hashRight[i]).getType(), shift + hashRight[i])));
			int l = info.leftKeys.getInt(i), r = info.rightKeys.getInt(i);
			if (hashLeft[i] != l) terms.add(sameValue(rex, rex.makeInputRef(left.type(l), l),
					rex.makeInputRef(right.type(r), shift + r), nullSafe));
		}
		// The right input moved past the hash keys added to the left.
		for (var other : info.nonEquiConditions) terms.add(RexUtil.shift(other, left.width, shift - left.width));

		var hashed = STANDARD.convert(LogicalJoin.create(left.project(), right.project(), List.of(),
				RexUtil.composeConjunction(rex, terms), join.getVariablesSet(), join.getJoinType()));
		var output = new ArrayList<RexNode>();
		for (int i = 0; i < join.getRowType().getFieldCount(); i++) {
			output.add(rex.makeInputRef(hashed, i < left.width ? i : i - left.width + shift));
		}
		return EnumerableProject.create(hashed, output, join.getRowType());
	}

	/** Exact equality in a form that Calcite does not take for another hash key. */
	private static RexNode sameValue(RexBuilder rex, RexNode a, RexNode b, boolean nullSafe) {
		var same = rex.makeCall(SqlStdOperatorTable.AND, rex.makeCall(SqlStdOperatorTable.LESS_THAN_OR_EQUAL, a, b),
				rex.makeCall(SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, a, b));
		if (!nullSafe) return same;
		return rex.makeCall(SqlStdOperatorTable.OR, same, rex.makeCall(SqlStdOperatorTable.AND,
				rex.makeCall(SqlStdOperatorTable.IS_NULL, a), rex.makeCall(SqlStdOperatorTable.IS_NULL, b)));
	}
}
