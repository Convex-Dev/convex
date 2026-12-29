package convex.db.calcite.pgcatalog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.calcite.DataContext;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.ScannableTable;
import org.apache.calcite.schema.Table;
import org.apache.calcite.schema.impl.AbstractSchema;
import org.apache.calcite.schema.impl.AbstractTable;

import convex.db.calcite.CatalogMetadata;
import convex.db.calcite.ConvexSchema;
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

	/** Root catalogue for wire clients. Match the connection's identifier policy. */
	public static PgCatalogSchema root(boolean lower) {
		var catalog = new PgCatalogSchema(null);
		if (!lower) {
			var tables = Map.copyOf(catalog.tableMap);
			catalog.tableMap.clear();
			tables.forEach((name, table) -> catalog.tableMap.put(name.toUpperCase(Locale.ROOT), new UpperCaseTable((ScannableTable) table)));
		}
		return catalog;
	}

	private static final class UpperCaseTable extends AbstractTable implements ScannableTable {
		private final ScannableTable source;

		UpperCaseTable(ScannableTable source) { this.source = source; }

		@Override public RelDataType getRowType(RelDataTypeFactory factory) {
			var builder = factory.builder();
			for (var field : source.getRowType(factory).getFieldList()) {
				builder.add(field.getName().toUpperCase(Locale.ROOT), field.getType());
			}
			return builder.build();
		}

		@Override public Enumerable<Object[]> scan(DataContext root) { return source.scan(root); }
	}

	record Relation(int oid, int namespace, String schema, String name, TableView table) {
		boolean hasIndex() {
			return !table.indexes().isEmpty();
		}
	}

	/** All virtual catalogues enumerate the same names in the same order, with no shared counters. */
	static List<Relation> relations(DataContext context, ConvexSchema schema) {
		if (context != null) {
			var metadata = new CatalogMetadata(context);
			var namespaces = PgNamespaceTable.namespaces(metadata);
			var relations = new ArrayList<Relation>();
			for (var table : metadata.relations(null, null)) {
				relations.add(new Relation(16385 + relations.size(), namespaces.get(table.schema()),
						table.schema(), table.name(), table.table()));
			}
			return relations;
		}
		if (schema == null) return List.of();
		var view = schema.getView();
		String[] names = view.getTableNames().clone();
		Arrays.sort(names);
		var relations = new ArrayList<Relation>(names.length);
		for (int i = 0; i < names.length; i++) {
			var table = view.getTableView(names[i]);
			if (table != null) relations.add(new Relation(16385 + i, PgNamespaceTable.OID_PUBLIC, schema.getName(), names[i], table));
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
