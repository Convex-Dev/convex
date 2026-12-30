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
import convex.db.calcite.ConvexSchema;

/**
 * Virtual pg_catalog.pg_class table.
 *
 * <p>Provides table/relation information for PostgreSQL compatibility.
 * Each row represents a table, index, view, or other relation.
 */
public class PgClassTable extends AbstractTable implements ScannableTable {

	private final ConvexSchema convexSchema;

	public PgClassTable(ConvexSchema convexSchema) {
		this.convexSchema = convexSchema;
	}

	@Override
	public RelDataType getRowType(RelDataTypeFactory typeFactory) {
		return typeFactory.builder()
			.add("oid", SqlTypeName.INTEGER)
			.add("relname", SqlTypeName.VARCHAR)
			.add("relnamespace", SqlTypeName.INTEGER)
			.add("reltype", SqlTypeName.INTEGER)
			.add("relowner", SqlTypeName.INTEGER)
			.add("relkind", SqlTypeName.CHAR)        // 'r' = table, 'i' = index, 'v' = view
			.add("reltuples", SqlTypeName.FLOAT)
			.add("relhasindex", SqlTypeName.BOOLEAN)
			.add("relpersistence", SqlTypeName.CHAR) // 'p' = permanent
			.add("relnatts", SqlTypeName.SMALLINT)   // number of columns
			.add("relam", SqlTypeName.INTEGER)
			.add("relpages", SqlTypeName.INTEGER)
			.build();
	}

	@Override
	public Enumerable<Object[]> scan(DataContext root) {
		List<Object[]> rows = new ArrayList<>();

		for (var relation : PgCatalogSchema.relations(root, convexSchema)) {
			var table = relation.table();
			var binding = table.getBinding();
			rows.add(new Object[]{
				relation.oid(), relation.name(), relation.namespace(),
				0, 10, "r", (double) table.getRowCount(),
				relation.hasIndex(), "p", (short) binding.columnNames().length, 0, 0
			});
		}
		if (root != null) {
			for (var i : PgCatalog.of(CatalogMetadata.of(root)).indexes) {
				rows.add(new Object[]{i.oid(), i.name(), i.owner().namespace(), 0, 10, "i",
						(double) i.owner().table().getRowCount(), false, "p", (short) i.info().columns().size(),
						i.accessMethod(), 0});
			}
		}

		return Linq4j.asEnumerable(rows);
	}
}
