package convex.db.calcite;

import java.sql.SQLException;
import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.adapter.enumerable.CallImplementor;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.jdbc.ConvexMeta;
import org.apache.calcite.linq4j.tree.Expressions;
import org.apache.calcite.schema.FunctionParameter;
import org.apache.calcite.schema.ImplementableFunction;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;
import org.apache.calcite.sql2rel.SqlRexConvertletTable;

/** Calcite validates CURRENT_SCHEMA but has no Enumerable implementation for it. */
public final class CurrentSchema implements ImplementableFunction {
	private CurrentSchema() {}

	public static final SqlUserDefinedFunction OPERATOR = new SqlUserDefinedFunction(
			new SqlIdentifier("CURRENT_SCHEMA", SqlParserPos.ZERO), SqlKind.OTHER_FUNCTION,
			SqlStdOperatorTable.CURRENT_SCHEMA.getReturnTypeInference(), null, null, new CurrentSchema()) {
		@Override public boolean isDynamicFunction() { return true; }
		@Override public boolean isDeterministic() { return false; }
	};

	static SqlRexConvertletTable wrap(SqlRexConvertletTable defaults) {
		return call -> call.getOperator() == SqlStdOperatorTable.CURRENT_SCHEMA
				? (context, expression) -> context.getRexBuilder().makeCall(OPERATOR)
				: defaults.get(call);
	}

	@Override public List<FunctionParameter> getParameters() { return List.of(); }

	@Override public CallImplementor getImplementor() {
		return (translator, call, nullAs) -> Expressions.call(CurrentSchema.class, "value", translator.getRoot());
	}

	/** Called by generated code on the executing connection, including prepared statements. */
	public static String value(DataContext context) {
		var path = ConvexMeta.searchPath(context);
		if (path != null) {
			var names = new CatalogMetadata(context).schemaNames();
			var connection = (CalciteConnection) context.getQueryProvider();
			for (var name : path) {
				if (names.contains(name) || ConvexMeta.explicitMount(connection.getRootSchema(), name)) return name;
				if (!connection.config().caseSensitive()) {
					for (var stored : names) if (stored.equalsIgnoreCase(name)) return stored;
				}
			}
			return null;
		}
		try {
			return ((CalciteConnection) context.getQueryProvider()).getSchema();
		} catch (SQLException e) {
			throw new IllegalStateException(e);
		}
	}
}
