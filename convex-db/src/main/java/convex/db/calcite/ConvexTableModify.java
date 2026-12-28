package convex.db.calcite;

import java.lang.reflect.Modifier;
import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.adapter.enumerable.EnumerableRel;
import org.apache.calcite.adapter.enumerable.EnumerableRelImplementor;
import org.apache.calcite.adapter.enumerable.PhysType;
import org.apache.calcite.adapter.enumerable.PhysTypeImpl;
import org.apache.calcite.linq4j.function.Function1;
import org.apache.calcite.linq4j.tree.ParameterExpression;
import org.apache.calcite.linq4j.tree.Shuttle;
import org.apache.calcite.linq4j.tree.BlockBuilder;
import org.apache.calcite.linq4j.tree.Expression;
import org.apache.calcite.linq4j.tree.Expressions;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.prepare.Prepare;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.TableModify;
import org.apache.calcite.rex.RexNode;

import convex.db.lattice.TableView;

/**
 * Relational expression for modifying a ConvexTable.
 *
 * <p>Defers the input so the executing schema can supply its statement context.
 */
public class ConvexTableModify extends TableModify implements EnumerableRel {

	public ConvexTableModify(
			RelOptCluster cluster,
			RelTraitSet traitSet,
			RelOptTable table,
			Prepare.CatalogReader catalogReader,
			RelNode input,
			Operation operation,
			List<String> updateColumnList,
			List<RexNode> sourceExpressionList,
			boolean flattened) {
		super(cluster, traitSet, table, catalogReader, input, operation,
			updateColumnList, sourceExpressionList, flattened);
	}

	@Override
	public RelNode copy(RelTraitSet traitSet, List<RelNode> inputs) {
		return new ConvexTableModify(
			getCluster(), traitSet, getTable(), getCatalogReader(),
			sole(inputs), getOperation(), getUpdateColumnList(),
			getSourceExpressionList(), isFlattened());
	}

	@Override
	public Result implement(EnumerableRelImplementor implementor, Prefer pref) {
		final BlockBuilder builder = new BlockBuilder();
		// Construct a deferred input. Even eager scans must run after entering the draft.
		var context = Expressions.parameter(Modifier.FINAL, DataContext.class, "statementContext");
		var child = implementor.visitChild(this, 0, (EnumerableRel) getInput(), pref);
		var block = child.block.accept(new Shuttle() {
			@Override public Expression visit(ParameterExpression parameter) {
				return parameter == implementor.getRootExpression() ? context : parameter;
			}
		});
		Expression evaluate = Expressions.lambda(Function1.class, block, context);

		final PhysType physType = PhysTypeImpl.of(
			implementor.getTypeFactory(),
			getRowType(),
			pref.preferCustom());

		// Get the ConvexTable via schema lookup.
		// Table qualified name is [schemaName, tableName]
		List<String> qualifiedName = getTable().getQualifiedName();
		String schemaName = qualifiedName.get(0);
		String tableName = qualifiedName.size() > 1 ? qualifiedName.get(1) : qualifiedName.get(0);

		// Rows are written only while the table has the binding this plan is built for
		ConvexTable planned = getTable().unwrap(ConvexTable.class);
		TableView.Binding binding = planned.bind(getTable(), implementor.getTypeFactory());

		Expression tableExp = Expressions.call(ConvexSchemaFactory.class, "getTable",
				implementor.getRootExpression(), Expressions.constant(schemaName), Expressions.constant(tableName));
		int[] targets = getOperation() == Operation.UPDATE ? getUpdateColumnIndices() : new int[0];
		var operation = DatabaseWriter.Operation.valueOf(getOperation().name());
		Expression countExp = Expressions.call(tableExp, "executeStatement", implementor.getRootExpression(),
				implementor.stash(binding, TableView.Binding.class), Expressions.constant(operation),
				Expressions.constant(targets), evaluate);

		builder.add(
			Expressions.return_(null,
				Expressions.call(
					org.apache.calcite.util.BuiltInMethod.SINGLETON_ENUMERABLE.method,
					countExp)));

		return implementor.result(physType, builder.toBlock());
	}

	private int[] getUpdateColumnIndices() {
		List<String> updateCols = getUpdateColumnList();
		if (updateCols == null || updateCols.isEmpty()) {
			return new int[0];
		}
		List<String> fieldNames = getTable().getRowType().getFieldNames();
		int[] indices = new int[updateCols.size()];
		for (int i = 0; i < updateCols.size(); i++) {
			String updateCol = updateCols.get(i);
			int idx = getCatalogReader().nameMatcher().indexOf(fieldNames, updateCol);
			if (idx < 0) throw new IllegalArgumentException("Unknown UPDATE column " + updateCol);
			indices[i] = idx;
		}
		return indices;
	}
}
