package convex.db.calcite;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

import org.apache.calcite.DataContext;
import org.apache.calcite.adapter.enumerable.CallImplementor;
import org.apache.calcite.adapter.enumerable.NullPolicy;
import org.apache.calcite.adapter.enumerable.RexImpTable;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.linq4j.Linq4j;
import org.apache.calcite.linq4j.tree.Expression;
import org.apache.calcite.linq4j.tree.Expressions;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.Function;
import org.apache.calcite.schema.FunctionParameter;
import org.apache.calcite.schema.ImplementableFunction;
import org.apache.calcite.schema.ScalarFunction;
import org.apache.calcite.schema.ScannableTable;
import org.apache.calcite.schema.Table;
import org.apache.calcite.schema.impl.AbstractSchema;
import org.apache.calcite.schema.impl.AbstractTable;
import org.apache.calcite.schema.impl.ReflectiveFunctionBase;
import org.apache.calcite.sql.type.SqlTypeName;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Multimap;

/**
 * Read-only system tables projected from the executing query's visible metadata.
 * Register a subclass on one connection to supply an independent catalogue convention.
 */
public abstract class CatalogSchema extends AbstractSchema {
	private final Map<String, Table> tables = new LinkedHashMap<>();
	private final Multimap<String, Function> functions = ArrayListMultimap.create();
	private final boolean lower;

	protected CatalogSchema(boolean lower) { this.lower = lower; }

	/** Include this schema in lookup before the default path, unless explicitly positioned. */
	public boolean implicit() { return false; }

	/** No existing application schema may be replaced. */
	public final void mount(Connection connection, String schemaName) throws SQLException {
		var root = connection.unwrap(CalciteConnection.class).getRootSchema();
		String key = name(schemaName);
		if (root.getSubSchema(key) != null) throw new SQLException("Schema already exists: " + key, "42P06");
		root.add(key, this);
	}

	protected final String name(String value) {
		return lower ? value.toLowerCase(Locale.ROOT) : value.toUpperCase(Locale.ROOT);
	}

	/** Adapt an existing Calcite view to the connection's identifier policy. */
	protected final void add(String table, ScannableTable source) {
		tables.put(name(table), new SystemTable() {
			@Override public RelDataType getRowType(RelDataTypeFactory factory) {
				var builder = factory.builder();
				for (var field : source.getRowType(factory).getFieldList()) {
					builder.add(name(field.getName()), field.getType());
				}
				return builder.build();
			}

			@Override public Enumerable<Object[]> scan(DataContext context) { return source.scan(context); }
		});
	}

	private abstract static class SystemTable extends AbstractTable implements ScannableTable {
		@Override public TableType getJdbcTableType() { return TableType.SYSTEM_TABLE; }
	}

	/** Space-separated column names with optional types, e.g. "POSITION:INTEGER KEYS:INTEGER[]". */
	protected final void add(String table, String fields, BiConsumer<CatalogMetadata, List<Object[]>> collect) {
		tables.put(name(table), new View(fields, collect));
	}

	@Override protected Map<String, Table> getTableMap() { return tables; }
	@Override protected Multimap<String, Function> getFunctionMultimap() { return functions; }
	@Override public boolean isMutable() { return false; }

	/** The executing context is an implicit input, even for a call with no SQL arguments. */
	interface ContextFunction extends ScalarFunction, ImplementableFunction {}

	/** A strict scalar function backed by a public static method taking the executing DataContext first. */
	protected final void function(String sql, Class<?> owner, String method, Class<?>... types) {
		var params = ReflectiveFunctionBase.builder();
		for (int i = 0; i < types.length; i++) params.add(types[i], "arg" + i);
		var signature = new Class<?>[types.length + 1];
		signature[0] = DataContext.class;
		System.arraycopy(types, 0, signature, 1, types.length);
		try {
			var target = owner.getMethod(method, signature);
			functions.put(name(sql), new ContextFunction() {
				@Override public List<FunctionParameter> getParameters() { return params.build(); }
				@Override public RelDataType getReturnType(RelDataTypeFactory factory) {
					return factory.createJavaType(target.getReturnType());
				}
				@Override public CallImplementor getImplementor() {
					return RexImpTable.createImplementor((translator, call, args) -> {
						var arguments = new ArrayList<Expression>();
						arguments.add(translator.getRoot());
						arguments.addAll(args);
						return Expressions.call(target, arguments);
					}, NullPolicy.STRICT, false);
				}
			});
		} catch (NoSuchMethodException e) {
			throw new IllegalArgumentException(e);
		}
	}

	private final class View extends SystemTable {
		private record Field(SqlTypeName type, boolean array) {}
		private final Map<String, Field> fields = new LinkedHashMap<>();
		private final BiConsumer<CatalogMetadata, List<Object[]>> collect;

		View(String columns, BiConsumer<CatalogMetadata, List<Object[]>> collect) {
			this.collect = collect;
			for (String field : columns.split(" ")) {
				boolean array = field.endsWith("[]");
				var parts = (array ? field.substring(0, field.length() - 2) : field).split(":");
				var type = parts.length == 1 ? SqlTypeName.VARCHAR : SqlTypeName.valueOf(parts[1]);
				fields.put(name(parts[0]), new Field(type, array));
			}
		}

		@Override public RelDataType getRowType(RelDataTypeFactory factory) {
			var builder = factory.builder();
			fields.forEach((column, field) -> {
				var type = factory.createSqlType(field.type());
				builder.add(column, field.array() ? factory.createArrayType(type, -1) : type).nullable(true);
			});
			return builder.build();
		}

		@Override public Enumerable<Object[]> scan(DataContext context) {
			var rows = new ArrayList<Object[]>();
			collect.accept(CatalogMetadata.of(context), rows);
			return Linq4j.asEnumerable(rows);
		}
	}
}
