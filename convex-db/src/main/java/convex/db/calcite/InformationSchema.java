package convex.db.calcite;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

import org.apache.calcite.DataContext;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.linq4j.Linq4j;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.ScannableTable;
import org.apache.calcite.schema.Table;
import org.apache.calcite.schema.impl.AbstractSchema;
import org.apache.calcite.schema.impl.AbstractTable;
import org.apache.calcite.sql.type.SqlTypeName;

import convex.db.lattice.TableView;

/** Read-only SQL metadata over the executing statement's visible tables. */
public final class InformationSchema extends AbstractSchema {
	private final Map<String, Table> tables = new LinkedHashMap<>();
	private final boolean lower;

	public InformationSchema(boolean lower) {
		this.lower = lower;
		add("SCHEMATA", "CATALOG_NAME SCHEMA_NAME SCHEMA_OWNER", (metadata, rows) -> {
			for (String name : metadata.schemaNames()) rows.add(new Object[]{null, name, null});
		});
		add("TABLES", "TABLE_CATALOG TABLE_SCHEMA TABLE_NAME TABLE_TYPE", (metadata, rows) -> {
			for (var table : metadata.relations(null, null)) rows.add(new Object[]{null, table.schema(), table.name(), "BASE TABLE"});
		});
		add("COLUMNS", "TABLE_CATALOG TABLE_SCHEMA TABLE_NAME COLUMN_NAME ORDINAL_POSITION:INTEGER COLUMN_DEFAULT "
				+ "IS_NULLABLE DATA_TYPE CHARACTER_MAXIMUM_LENGTH:INTEGER NUMERIC_PRECISION:INTEGER NUMERIC_SCALE:INTEGER",
				InformationSchema::columns);
		add("TABLE_CONSTRAINTS", "CONSTRAINT_CATALOG CONSTRAINT_SCHEMA CONSTRAINT_NAME TABLE_CATALOG TABLE_SCHEMA "
				+ "TABLE_NAME CONSTRAINT_TYPE IS_DEFERRABLE INITIALLY_DEFERRED", (metadata, rows) -> {
			for (var table : metadata.relations(null, null)) {
				if (!table.table().getBinding().primaryKey().isEmpty()) {
					rows.add(new Object[]{null, table.schema(), table.primaryName(), null, table.schema(), table.name(),
							"PRIMARY KEY", "NO", "NO"});
				}
			}
		});
		add("KEY_COLUMN_USAGE", "CONSTRAINT_CATALOG CONSTRAINT_SCHEMA CONSTRAINT_NAME TABLE_CATALOG TABLE_SCHEMA "
				+ "TABLE_NAME COLUMN_NAME ORDINAL_POSITION:INTEGER", (metadata, rows) -> {
			for (var table : metadata.relations(null, null)) {
				var binding = table.table().getBinding();
				var names = binding.columnNames();
				int ordinal = 0;
				for (int key : binding.primaryKey()) rows.add(new Object[]{null, table.schema(), table.primaryName(),
						null, table.schema(), table.name(), names[key], ++ordinal});
			}
		});
		add("INDEXES", "TABLE_CATALOG TABLE_SCHEMA TABLE_NAME INDEX_NAME IS_UNIQUE:BOOLEAN IS_PRIMARY:BOOLEAN "
				+ "COLUMN_NAME ORDINAL_POSITION:INTEGER SORT_ORDER", (metadata, rows) -> {
			for (var table : metadata.relations(null, null)) {
				var names = table.table().getBinding().columnNames();
				for (var index : table.table().indexes()) {
					int ordinal = 0;
					for (var column : index.columns()) rows.add(new Object[]{null, table.schema(), table.name(),
							table.indexName(index), index.unique(), index.primary(), names[column.ordinal()], ++ordinal,
							column.direction() == TableView.Direction.UNSPECIFIED ? null : column.direction().name()});
				}
			}
		});
	}

	private static void columns(CatalogMetadata metadata, List<Object[]> rows) {
		for (var table : metadata.relations(null, null)) {
			var binding = table.table().getBinding();
			var names = binding.columnNames();
			var types = ConvexColumnType.forBinding(binding);
			for (int i = 0; i < names.length; i++) {
				var type = types[i];
				var sql = type.getSqlTypeName();
				boolean text = sql == SqlTypeName.CHAR || sql == SqlTypeName.VARCHAR;
				boolean numeric = SqlTypeName.NUMERIC_TYPES.contains(sql);
				rows.add(new Object[]{null, table.schema(), table.name(), names[i], i + 1, null,
						binding.nullable(i) ? "YES" : "NO", sql.getName(),
						text && type.hasPrecision() ? type.precision() : null,
						numeric && type.hasPrecision() ? type.precision() : null,
						numeric && type.hasScale() ? type.scale() : null});
			}
		}
	}

	private String name(String value) { return lower ? value.toLowerCase(Locale.ROOT) : value; }

	private void add(String table, String fields, BiConsumer<CatalogMetadata, List<Object[]>> collect) {
		tables.put(name(table), new View(fields, collect));
	}

	@Override protected Map<String, Table> getTableMap() { return tables; }
	@Override public boolean isMutable() { return false; }

	private final class View extends AbstractTable implements ScannableTable {
		private final Map<String, SqlTypeName> fields = new LinkedHashMap<>();
		private final BiConsumer<CatalogMetadata, List<Object[]>> collect;

		View(String columns, BiConsumer<CatalogMetadata, List<Object[]>> collect) {
			this.collect = collect;
			for (String field : columns.split(" ")) {
				var parts = field.split(":");
				fields.put(name(parts[0]), parts.length == 1 ? SqlTypeName.VARCHAR : SqlTypeName.valueOf(parts[1]));
			}
		}

		@Override public TableType getJdbcTableType() { return TableType.SYSTEM_TABLE; }

		@Override public RelDataType getRowType(RelDataTypeFactory factory) {
			var builder = factory.builder();
			fields.forEach((column, type) -> builder.add(column, type).nullable(true));
			return builder.build();
		}

		@Override public Enumerable<Object[]> scan(DataContext context) {
			var rows = new ArrayList<Object[]>();
			collect.accept(new CatalogMetadata(context), rows);
			return Linq4j.asEnumerable(rows);
		}
	}
}
