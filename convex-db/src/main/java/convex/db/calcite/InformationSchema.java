package convex.db.calcite;

import java.util.List;

import org.apache.calcite.sql.type.SqlTypeName;

import convex.db.lattice.TableView;

/** Read-only SQL metadata over the executing statement's visible tables. */
public final class InformationSchema extends CatalogSchema {
	public InformationSchema(boolean lower) {
		super(lower);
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
}
