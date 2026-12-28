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
			.build();
	}

	@Override
	public Enumerable<Object[]> scan(DataContext root) {
		List<Object[]> rows = new ArrayList<>();

		for (var relation : PgCatalogSchema.relations(root, convexSchema)) {
			var binding = relation.table().getBinding();
			var columns = binding.columnNames();
			var types = ConvexColumnType.forBinding(binding);
			var key = binding.primaryKey();
			for (int i = 0; i < columns.length; i++) {
				var type = types[i];
				int typeOid = PgTypeTable.getOid(type.getSqlTypeName());
				int typeMod = switch (type.getSqlTypeName()) {
					case CHAR, VARCHAR -> type.hasPrecision() ? type.getPrecision() + 4 : -1;
					case DECIMAL -> PgType.numericTypeModifier(type.getPrecision(), Math.max(0, type.getScale()));
					case TIMESTAMP -> type.getPrecision();
					default -> -1;
				};
				rows.add(new Object[]{
					relation.oid(), columns[i], typeOid, (short) (i + 1), (short) PgType.typeLength(typeOid),
					key.contains(i), false, typeMod
				});
			}
		}

		return Linq4j.asEnumerable(rows);
	}
}
