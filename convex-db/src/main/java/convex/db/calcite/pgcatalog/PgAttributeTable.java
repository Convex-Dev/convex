package convex.db.calcite.pgcatalog;

import java.util.ArrayList;
import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.linq4j.Linq4j;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.ScannableTable;
import org.apache.calcite.schema.impl.AbstractTable;
import org.apache.calcite.sql.type.SqlTypeName;

import convex.db.calcite.CatalogMetadata;
import convex.db.calcite.ConvexColumnType;
import convex.db.calcite.ConvexSchema;
import convex.db.psql.PgType;

/**
 * Virtual pg_catalog.pg_attribute table.
 *
 * <p>Provides column information for PostgreSQL compatibility.
 * Each row represents a column in a table.
 */
public class PgAttributeTable extends AbstractTable implements ScannableTable {

	private final ConvexSchema convexSchema;

	public PgAttributeTable(ConvexSchema convexSchema) {
		this.convexSchema = convexSchema;
	}

	@Override
	public RelDataType getRowType(RelDataTypeFactory typeFactory) {
		return typeFactory.builder()
			.add("attrelid", SqlTypeName.INTEGER)    // table OID
			.add("attname", SqlTypeName.VARCHAR)     // column name
			.add("atttypid", SqlTypeName.INTEGER)    // type OID
			.add("attnum", SqlTypeName.SMALLINT)     // column number (1-based)
			.add("attlen", SqlTypeName.SMALLINT)     // type length
			.add("attnotnull", SqlTypeName.BOOLEAN)  // not null constraint
			.add("attisdropped", SqlTypeName.BOOLEAN) // column is dropped
			.add("atttypmod", SqlTypeName.INTEGER)   // type modifier (e.g., varchar length)
			.add("attidentity", SqlTypeName.VARCHAR)
			.add("attgenerated", SqlTypeName.VARCHAR)
			.build();
	}

	@Override
	public Enumerable<Object[]> scan(DataContext root) {
		List<Object[]> rows = new ArrayList<>();

		for (var relation : PgCatalogSchema.relations(root, convexSchema)) {
			var binding = relation.table().getBinding();
			var columns = binding.columnNames();
			var types = ConvexColumnType.forBinding(binding);
			for (int i = 0; i < columns.length; i++) {
				rows.add(attribute(relation.oid(), i, columns[i], types[i], !binding.nullable(i)));
			}
		}
		if (root != null) {
			for (var index : PgCatalog.of(CatalogMetadata.of(root)).indexes) {
				var binding = index.owner().table().getBinding();
				var columns = binding.columnNames();
				var types = ConvexColumnType.forBinding(binding);
				int position = 0;
				for (var column : index.info().columns()) {
					int i = column.ordinal();
					rows.add(attribute(index.oid(), position++, columns[i], types[i], !binding.nullable(i)));
				}
			}
		}
		return Linq4j.asEnumerable(rows);
	}

	private static Object[] attribute(int relation, int position, String name, ConvexColumnType type, boolean required) {
		int oid = PgTypeTable.getOid(type.getSqlTypeName());
		int modifier = switch (type.getSqlTypeName()) {
			case CHAR, VARCHAR -> type.hasPrecision() ? type.getPrecision() + 4 : -1;
			case DECIMAL -> PgType.numericTypeModifier(type.getPrecision(), Math.max(0, type.getScale()));
			case TIMESTAMP -> type.getPrecision();
			default -> -1;
		};
		return new Object[]{relation, name, oid, (short) (position + 1), (short) PgType.typeLength(oid),
				required, false, modifier, "", ""};
	}
}
