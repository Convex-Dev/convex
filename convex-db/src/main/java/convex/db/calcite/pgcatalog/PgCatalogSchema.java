package convex.db.calcite.pgcatalog;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.jdbc.CalciteConnection;

import convex.db.calcite.CatalogMetadata;
import convex.db.calcite.CatalogSchema;
import convex.db.calcite.ConvexSchema;
import convex.db.calcite.pgcatalog.PgCatalog.Relation;

/** Optional PostgreSQL projections of the executing connection's catalogue. */
public class PgCatalogSchema extends CatalogSchema {
	private final ConvexSchema convexSchema;

	public PgCatalogSchema(ConvexSchema schema) { this(true, schema, "convex"); }

	private PgCatalogSchema(boolean lower, ConvexSchema schema, String database) {
		super(lower);
		this.convexSchema = schema;
		add("pg_type", new PgTypeTable());
		add("pg_namespace", new PgNamespaceTable());
		add("pg_class", new PgClassTable(schema));
		add("pg_attribute", new PgAttributeTable(schema));
		add("pg_database", new PgDatabaseTable(database));
		add("pg_tables", new PgTablesTable(schema));
		add("pg_description", "objoid:INTEGER classoid:INTEGER objsubid:INTEGER description", (m, rows) -> {});
		add("pg_attrdef", "oid:INTEGER adrelid:INTEGER adnum:SMALLINT adbin", (m, rows) -> {});
		add("pg_am", "oid:INTEGER amname amtype", (m, rows) -> {
			rows.add(new Object[]{PgCatalog.BTREE, "btree", "i"});
			rows.add(new Object[]{PgCatalog.UNSPECIFIED, "convex", "i"});
		});
		add("pg_indexes", "schemaname tablename indexname tablespace indexdef", (m, rows) -> {
			for (var i : PgCatalog.of(m).indexes) {
				rows.add(new Object[]{i.owner().schema(), i.owner().name(), i.name(), null, i.definition()});
			}
		});
		add("pg_index", "indexrelid:INTEGER indrelid:INTEGER indnatts:SMALLINT indnkeyatts:SMALLINT "
				+ "indisunique:BOOLEAN indisprimary:BOOLEAN indisclustered:BOOLEAN indisvalid:BOOLEAN "
				+ "indisready:BOOLEAN indkey:INTEGER[] indoption:INTEGER[] indpred indexprs", (m, rows) -> {
			for (var i : PgCatalog.of(m).indexes) {
				short count = (short) i.info().columns().size();
				rows.add(new Object[]{i.oid(), i.owner().oid(), count, count, i.info().unique(), i.info().primary(),
						false, true, true, i.keys(), i.options(), null, null});
			}
		});
		add("pg_constraint", "oid:INTEGER conname connamespace:INTEGER contype conrelid:INTEGER conindid:INTEGER "
				+ "conkey:INTEGER[] condeferrable:BOOLEAN condeferred:BOOLEAN convalidated:BOOLEAN confrelid:INTEGER", (m, rows) -> {
			for (var i : PgCatalog.of(m).indexes) {
				if (i.info().primary()) rows.add(new Object[]{i.oid(), i.name(), i.owner().namespace(), "p",
						i.owner().oid(), i.oid(), i.keys(), false, false, true, 0});
			}
		});
		function("pg_get_indexdef", PgCatalog.class, "indexDefinition", int.class);
		function("pg_get_expr", PgCatalog.class, "expression", String.class, int.class);
		function("pg_table_is_visible", PgCatalog.class, "tableVisible", int.class);
		function("pg_get_userbyid", PgCatalog.class, "owner", int.class);
		function("format_type", PgTypeTable.class, "formatType", int.class, int.class);
		function("pg_get_indexdef", PgCatalog.class, "indexDefinition", int.class, int.class, boolean.class);
	}

	public static PgCatalogSchema root(boolean lower) { return new PgCatalogSchema(lower, null, "convex"); }

	public static void install(Connection connection, String database) throws SQLException {
		var c = connection.unwrap(CalciteConnection.class);
		boolean lower = c.config().unquotedCasing() == Casing.TO_LOWER;
		var schema = new PgCatalogSchema(lower, null, database == null ? "convex" : database);
		schema.mount(connection, "pg_catalog");
	}

	@Override public boolean implicit() { return true; }

	static List<Relation> relations(DataContext context, ConvexSchema schema) {
		if (context != null) return PgCatalog.of(CatalogMetadata.of(context)).relations;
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

	public ConvexSchema getConvexSchema() { return convexSchema; }
}
