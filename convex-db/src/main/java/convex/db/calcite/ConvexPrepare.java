package convex.db.calcite;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import org.apache.calcite.adapter.enumerable.EnumerableConvention;
import org.apache.calcite.adapter.enumerable.EnumerableRel;
import org.apache.calcite.adapter.enumerable.EnumerableRules;
import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.avatica.Meta;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.interpreter.BindableConvention;
import org.apache.calcite.jdbc.CalcitePrepare;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.jdbc.ConvexMeta;
import org.apache.calcite.plan.Contexts;
import org.apache.calcite.plan.Convention;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptCostFactory;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.prepare.CalcitePrepareImpl;
import org.apache.calcite.prepare.CalciteSqlValidator;
import org.apache.calcite.prepare.Prepare;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.runtime.Bindable;
import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.runtime.Resources;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlInsert;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.SqlSyntax;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.SqlOperatorTables;
import org.apache.calcite.sql.validate.SqlNameMatcher;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql.validate.SqlValidatorException;
import org.apache.calcite.sql.validate.SqlValidatorScope;
import org.apache.calcite.sql2rel.SqlRexConvertletTable;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.util.CancelFlag;

import convex.db.calcite.convention.ConvexRel;
import convex.db.calcite.rel.ConvexExists;
import convex.db.calcite.rel.ConvexIndexScan;
import convex.db.calcite.rel.ConvexResultConverter;
import convex.db.calcite.rules.ConvexEnumerableAggregateRule;
import convex.db.calcite.rules.ConvexEnumerableJoinRule;
import convex.db.calcite.rules.ConvexRules;
import convex.db.calcite.rules.RowMembership;
import convex.db.calcite.rules.SemiJoinRules;
import convex.db.calcite.rules.SubqueryJoins;

/**
 * Calcite prepare implementation for Convex DB that installs a validator
 * attaching structured SQLSTATE codes to validation errors (such as missing
 * tables and missing columns) at the point Calcite creates them.
 */
public class ConvexPrepare extends CalcitePrepareImpl {

	/** Bind a fresh read context on every execution, including reuse of a prepared plan. */
	@Override
	public <T> CalciteSignature<T> prepareSql(Context context, Query<T> query, Type elementType, long maxRowCount) {
		String sql = query.sql;
		if (elementType == Object[].class && sql != null && sql.indexOf('=') >= 0 && sql.indexOf('?') < 0) {
			var cache = ConvexMeta.searchPath(context.getDataContext()) == null
					? ConvexMeta.pointQueries(context.getDataContext()) : null;
			if (cache != null) {
				CalciteSignature<T> plan = cache.lookup(context, sql, maxRowCount,
						template -> preparePlan(context, Query.of(template), elementType, maxRowCount));
				if (plan != null) return plan;
			}
		}
		return preparePlan(context, query, elementType, maxRowCount);
	}

	@Override
	protected RelOptPlanner createPlanner(Context context, org.apache.calcite.plan.Context external, RelOptCostFactory cost) {
		var cancel = ConvexMeta.cancelFlag(context.getDataContext());
		if (external == null && cancel != null) external = Contexts.of(context.config(), new CancelFlag(cancel));
		// Keep these replacements local to this driver. Other Calcite engines can share the JVM.
		var planner = super.createPlanner(context, external, cost);
		planner.removeRule(EnumerableRules.ENUMERABLE_AGGREGATE_RULE);
		planner.addRule(ConvexEnumerableAggregateRule.INSTANCE);
		planner.removeRule(EnumerableRules.ENUMERABLE_JOIN_RULE);
		planner.addRule(ConvexEnumerableJoinRule.INSTANCE);
		SemiJoinRules.install(planner);
		planner.removeRule(EnumerableRules.ENUMERABLE_TABLE_MODIFICATION_RULE);
		planner.addRule(ConvexTableModifyRule.INSTANCE);
		planner.addRule(ConvexLogicalTableModifyRule.INSTANCE);
		ConvexRules.queryRules().forEach(planner::addRule);
		return planner;
	}

	private <T> CalciteSignature<T> plan(Context context, Query<T> query, Type elementType, long maxRowCount) {
		var cancel = ConvexMeta.cancelFlag(context.getDataContext());
		CalciteSignature<T> plan;
		try {
			plan = super.prepareSql(context, query, elementType, maxRowCount);
		} catch (RuntimeException e) {
			// A stopped planner fails in several ways, depending on how far it got
			throw Cancellation.isSet(cancel) ? Cancellation.cancelled(e) : e;
		}
		// It can also return the best plan found so far, which must not be kept. DDL has already run.
		if (Cancellation.isSet(cancel) && plan.statementType != Meta.StatementType.OTHER_DDL) throw Cancellation.cancelled(null);
		return plan;
	}

	private <T> CalciteSignature<T> preparePlan(Context context, Query<T> query, Type elementType, long maxRowCount) {
		CalciteSignature<T> plan = plan(context, query, elementType, maxRowCount);
		if (plan.statementType != Meta.StatementType.SELECT) return plan;
		var current = new AtomicReference<>(plan);
		var schema = List.copyOf(context.getDefaultSchemaPath());
		var path = ConvexMeta.searchPath(context.getDataContext());
		// The delegated signature already applies the JDBC row limit.
		return new CalciteSignature<>(plan.sql, plan.parameters, plan.internalParameters, plan.rowType,
				plan.columns, plan.cursorFactory, plan.rootSchema, plan.getCollationList(), -1,
				ctx -> {
					var read = new ConvexSchemaFactory.QueryContext(ctx);
					var attempt = current.get();
					read.internal = attempt.internalParameters;
					read.canReplan = query.sql != null && schema.equals(context.getDefaultSchemaPath())
							&& Objects.equals(path, ConvexMeta.searchPath(ctx));
					try {
						return attempt.enumerable(read);
					} catch (ConvexSchemaFactory.Replan lost) {
						// Only the physical path disappeared. Keep this SELECT's
						// snapshots and parameters, and let Calcite choose again.
						read.canReplan = false;
						CalcitePrepare.Dummy.push(context);
						CalciteSignature<T> replacement;
						try {
							replacement = plan(context, query, elementType, maxRowCount);
						} finally {
							CalcitePrepare.Dummy.pop(context);
						}
						if (replacement.statementType != plan.statementType || !Objects.equals(plan.rowType, replacement.rowType)
								|| !plan.parameters.equals(replacement.parameters)) {
							throw new IllegalStateException("Query definition changed during replanning");
						}
						read.internal = replacement.internalParameters;
						var result = replacement.enumerable(read);
						current.compareAndSet(attempt, replacement);
						return result;
					} finally {
						// Never restart lazy fetching, which might already have delivered rows.
						read.canReplan = false;
					}
				}, plan.statementType);
	}

	/** Calcite resolves each table independently, then expands identifiers to their full names. */
	private static final class PathReader extends CalciteCatalogReader {
		static CalciteCatalogReader forContext(CalciteCatalogReader reader, Context context) {
			var path = ConvexMeta.searchPath(context.getDataContext());
			var implicit = ConvexMeta.implicitCatalogs(context.getRootSchema());
			if (!implicit.isEmpty()) {
				if (path == null) path = context.getDefaultSchemaPath();
				implicit.removeAll(path);
				implicit.addAll(path);
				path = implicit;
			}
			return path == null ? reader : new PathReader(reader, path, context);
		}

		PathReader(CalciteCatalogReader reader, List<String> path, Context context) {
			super(reader.getRootSchema(), reader.nameMatcher(), paths(path), context.getTypeFactory(), context.config());
		}

		private static List<List<String>> paths(List<String> names) {
			var paths = new ArrayList<List<String>>();
			for (var name : names) paths.add(List.of(name));
			paths.add(List.of());
			return paths;
		}
	}

	@Override
	protected CalcitePreparingStmt getPreparingStmt(
			CalcitePrepare.Context context,
			Type elementType,
			CalciteCatalogReader catalogReader,
			RelOptPlanner planner) {
		JavaTypeFactory typeFactory = context.getTypeFactory();
		EnumerableRel.Prefer prefer = (elementType == Object[].class)
				? EnumerableRel.Prefer.ARRAY
				: EnumerableRel.Prefer.CUSTOM;
		Convention resultConvention = enableBindable
				? BindableConvention.INSTANCE
				: EnumerableConvention.INSTANCE;
		RelOptCluster cluster = createCluster(planner, new RexBuilder(typeFactory));
		return new ConvexPreparingStmt(this, context, catalogReader, typeFactory,
				context.getRootSchema(), prefer, cluster, resultConvention,
				CurrentSchema.wrap(createConvertletTable()));
	}

	private static final class ConvexPreparingStmt extends CalcitePreparingStmt {
		private final CalcitePrepare.Context prepareContext;
		private ConvexRel direct;

		ConvexPreparingStmt(
				CalcitePrepareImpl prepare,
				CalcitePrepare.Context context,
				Prepare.CatalogReader catalogReader,
				RelDataTypeFactory typeFactory,
				CalciteSchema schema,
				EnumerableRel.Prefer prefer,
				RelOptCluster cluster,
				Convention resultConvention,
				SqlRexConvertletTable convertletTable) {
			super(prepare, context, catalogReader, typeFactory, schema, prefer,
					cluster, resultConvention, convertletTable);
			this.prepareContext = context;
		}

		@Override
		protected RelRoot trimUnusedFields(RelRoot root) {
			// A selective probe already reads complete rows. Trimming would
			// only introduce a second projection below the key predicate.
			if (root.kind == SqlKind.SELECT && root.isRefTrivial() && root.collation.getFieldCollations().isEmpty()) {
				direct = ConvexExists.direct(root.rel);
				if (direct == null) direct = ConvexIndexScan.direct(root.rel);
				if (direct != null) return root.withRel(direct);
			}
			return super.trimUnusedFields(root);
		}

		@Override
		protected RelRoot optimize(RelRoot root, List<Prepare.Materialization> materializations,
				List<CalciteSchema.LatticeEntry> lattices) {
			return root.rel == direct ? root : super.optimize(root, materializations, lattices);
		}

		@Override
		protected Program getProgram() {
			return Programs.sequence(RowMembership.PROGRAM, SubqueryJoins.PROGRAM, super.getProgram());
		}

		// Calcite already performed validation, type inference and SQL-to-rel conversion.
		// Bind the same native operators without generating and compiling Java for a probe.
		@Override
		protected Prepare.PreparedResult implement(RelRoot root) {
			if (root.rel != direct) return super.implement(root);
			var probe = direct;
			var type = probe.getRowType();
			return new Prepare.PreparedResultImpl(type, parameterRowType, fieldOrigins, List.of(), probe, null, false) {
				@Override public String getCode() { throw new UnsupportedOperationException(); }
				@Override public Type getElementType() { return Object[].class; }
				@Override public Bindable<?> getBindable(Meta.CursorFactory cursorFactory) {
					if (cursorFactory.style == Meta.Style.OBJECT) {
						return (Bindable<Object>) ctx -> ConvexResultConverter.executeScalar(probe, ctx);
					}
					return (Bindable<Object[]>) ctx -> ConvexResultConverter.execute(probe, type.getFieldCount(), ctx);
				}
			};
		}

		@Override
		protected SqlValidator createSqlValidator(
				Prepare.CatalogReader catalogReader,
				UnaryOperator<SqlValidator.Config> transform) {
			CalciteConnectionConfig config = prepareContext.config();
			var reader = PathReader.forContext((CalciteCatalogReader) catalogReader, prepareContext);
			SqlOperatorTable opTab0 = config.fun(SqlOperatorTable.class, SqlStdOperatorTable.instance());
			SqlOperatorTable opTab = SqlOperatorTables.chain(List.of(opTab0, new CatalogOperators(reader)));
			JavaTypeFactory typeFactory = prepareContext.getTypeFactory();
			SqlValidator.Config validatorConfig = transform.apply(SqlValidator.Config.DEFAULT
					.withLenientOperatorLookup(config.lenientOperatorLookup())
					.withConformance(config.conformance())
					.withDefaultNullCollation(config.defaultNullCollation())
					.withIdentifierExpansion(true));
			return new ConvexSqlValidator(opTab, reader,
					typeFactory, validatorConfig);
		}
	}

	/** Calcite's catalogue reader assumes scalar functions depend only on their SQL arguments. */
	private record CatalogOperators(SqlOperatorTable reader) implements SqlOperatorTable {
		@Override public void lookupOperatorOverloads(SqlIdentifier name, SqlFunctionCategory category,
				SqlSyntax syntax, List<SqlOperator> operators, SqlNameMatcher matcher) {
			int start = operators.size();
			reader.lookupOperatorOverloads(name, category, syntax, operators, matcher);
			for (int i = start; i < operators.size(); i++) {
				operators.set(i, runtime(operators.get(i)));
			}
		}

		@Override public List<SqlOperator> getOperatorList() {
			return reader.getOperatorList().stream().map(CatalogOperators::runtime).toList();
		}

		private static SqlOperator runtime(SqlOperator operator) {
			if (!(operator instanceof SqlUserDefinedFunction udf)
					|| !(udf.getFunction() instanceof CatalogSchema.ContextFunction)) return operator;
			return new SqlUserDefinedFunction(udf.getNameAsId(), udf.getKind(), udf.getReturnTypeInference(),
					udf.getOperandTypeInference(), udf.getOperandTypeChecker(), udf.getFunction(), udf.getSyntax()) {
				@Override public boolean isDynamicFunction() { return true; }
				@Override public boolean isDeterministic() { return false; }
			};
		}
	}

	private static final class ConvexSqlValidator extends CalciteSqlValidator {
		ConvexSqlValidator(
				SqlOperatorTable opTab,
				CalciteCatalogReader catalogReader,
				JavaTypeFactory typeFactory,
				SqlValidator.Config config) {
			super(opTab, catalogReader, typeFactory, config);
		}

		@Override
		protected void validateValues(SqlCall values, RelDataType target, SqlValidatorScope scope) {
			super.validateValues(values, valuesTarget(values, target), scope);
		}

		// Calcite 1.42 skips parameter inference on a width mismatch. Its later
		// INSERT checks accept the width excluding generated columns. Use the
		// same fields here, leaving the actual INSERT target and checks intact.
		private RelDataType valuesTarget(SqlCall values, RelDataType target) {
			if (!target.isStruct() || values.operandCount() == 0 || !(values.operand(0) instanceof SqlCall row)
					|| row.operandCount() >= target.getFieldCount()) return target;
			var namespace = getNamespace(values);
			if (namespace == null || !(namespace.getEnclosingNode() instanceof SqlInsert insert)
					|| insert.getSource() != values || insert.getTargetColumnList() != null) return target;

			var table = getNamespace(insert).getTable().unwrapOrThrow(RelOptTable.class);
			var strategies = table.getColumnStrategies();
			var fields = target.getFieldList().stream()
					.filter(field -> strategies.get(field.getIndex()).canInsertInto()).toList();
			return fields.size() == row.operandCount() ? typeFactory.createStructType(fields) : target;
		}

		@Override
		public CalciteContextException newValidationError(
				SqlNode node, Resources.ExInst<SqlValidatorException> e) {
			return ConvexSqlValidation.classify(super.newValidationError(node, e), e);
		}
	}
}
