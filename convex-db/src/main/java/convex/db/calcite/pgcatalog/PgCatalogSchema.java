package convex.db.calcite.pgcatalog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.calcite.DataContext;
import org.apache.calcite.schema.Table;
import org.apache.calcite.schema.impl.AbstractSchema;

import convex.db.calcite.ConvexSchema;
import convex.db.calcite.ConvexSchemaFactory;
import convex.db.lattice.TableView;

/**
 * Virtual pg_catalog schema providing PostgreSQL system catalog tables.
 *
 * <p>This enables PostgreSQL client tools (DBeaver, DataGrip, Metabase, etc.)
 * to introspect the database structure.
 */
public class PgCatalogSchema extends AbstractSchema {

	private final ConvexSchema convexSchema;
	private final Map<String, Table> tableMap;

	public PgCatalogSchema(ConvexSchema convexSchema) {
		this.convexSchema = convexSchema;
		this.tableMap = new HashMap<>();
		tableMap.put("pg_type", new PgTypeTable());
		tableMap.put("pg_namespace", new PgNamespaceTable());
		tableMap.put("pg_class", new PgClassTable(convexSchema));
		tableMap.put("pg_attribute", new PgAttributeTable(convexSchema));
		tableMap.put("pg_database", new PgDatabaseTable());
		tableMap.put("pg_tables", new PgTablesTable(convexSchema));
	}

	record Relation(int oid, String name, TableView table) {
		boolean hasIndex() {
			return table instanceof TableView.Keyed && table.getBinding().primaryKey().size() == 1;
		}
	}

	/** All virtual catalogues enumerate the same names in the same order, with no shared counters. */
	static List<Relation> relations(DataContext context, ConvexSchema schema) {
		if (schema == null) return List.of();
		if (context != null) schema = ConvexSchemaFactory.getSchema(context, schema.getName());
		var view = schema.getView();
		String[] names = view.getTableNames().clone();
		Arrays.sort(names);
		var relations = new ArrayList<Relation>(names.length);
		for (int i = 0; i < names.length; i++) {
			var table = view.getTableView(names[i]);
			if (table != null) relations.add(new Relation(16385 + i, names[i], table));
		}
		return relations;
	}

	@Override
	protected Map<String, Table> getTableMap() {
		return tableMap;
	}

	/**
	 * Gets the underlying Convex schema for table introspection.
	 */
	public ConvexSchema getConvexSchema() {
		return convexSchema;
	}
}
