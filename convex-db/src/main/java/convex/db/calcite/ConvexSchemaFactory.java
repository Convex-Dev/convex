package convex.db.calcite;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.calcite.DataContext;
import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.jdbc.ConvexMeta;
import org.apache.calcite.linq4j.QueryProvider;
import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.SchemaFactory;
import org.apache.calcite.schema.SchemaPlus;

import convex.db.ConvexDB;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.SchemaCatalog;
import convex.db.lattice.SQLDatabase;

/**
 * Calcite {@link SchemaFactory} for Convex SQL databases.
 *
 * <p>Resolves databases from the {@link ConvexDB} registry.
 * All schema and table resolution navigates the cursor tree — no separate cache.
 *
 * <p>Usage:
 * <pre>
 * ConvexDB cdb = ConvexDB.create(RowLWW::merge);
 * SQLDatabase db = cdb.database("mydb");
 * cdb.register("mydb");
 *
 * Connection conn = DriverManager.getConnection("jdbc:convex:database=mydb");
 * </pre>
 */
public class ConvexSchemaFactory implements SchemaFactory {

	/**
	 * Creates a ConvexSchema for the named database.
	 *
	 * @param name Database/schema name
	 * @return ConvexSchema, or null if no database registered with that name
	 */
	public static ConvexSchema createSchema(String name) {
		SQLDatabase db = ConvexDB.lookupDatabase(name);
		if (db == null) return null;
		return new ConvexSchema(db, name);
	}

	private interface DelegatingContext extends DataContext {
		DataContext source();
		@Override default SchemaPlus getRootSchema() { return source().getRootSchema(); }
		@Override default JavaTypeFactory getTypeFactory() { return source().getTypeFactory(); }
		@Override default QueryProvider getQueryProvider() { return source().getQueryProvider(); }
		@Override default Object get(String name) { return source().get(name); }
	}

	/** Shared by all scans in one query, even across separate enumerable branches. */
	static final class QueryContext implements DelegatingContext {
		private final DataContext source;
		final Cancellation cancellation;
		private final SchemaCatalog catalog;
		private CatalogMetadata metadata;

		synchronized CatalogMetadata metadata() {
			if (metadata == null) metadata = new CatalogMetadata(this);
			return metadata;
		}
		private final Map<String, ConvexSchema> schemas = new ConcurrentHashMap<>();
		// Aliases of one application view share a read. Separate providers
		// may be value-equal while granting different access.
		private final Map<DatabaseView, DatabaseView> reads = Collections.synchronizedMap(new IdentityHashMap<>(2));
		Map<String, Object> internal = Map.of();
		boolean canReplan;

		QueryContext(DataContext source) { this(source, null); }
		QueryContext(DataContext source, SchemaCatalog statement) {
			this.source = source;
			cancellation = new Cancellation(source);
			var directory = ConvexMeta.catalog(source);
			catalog = statement != null ? statement : directory != null ? directory.current().snapshot() : null;
		}
		@Override public DataContext source() { return source; }
		@Override public Object get(String name) {
			if (DataContext.Variable.CANCEL_FLAG.camelName.equals(name)) return cancellation.flag();
			return internal.containsKey(name) ? internal.get(name) : source.get(name);
		}

		ConvexSchema snapshot(String name) {
			return schemas.computeIfAbsent(name, key -> {
				if (catalog != null && !ConvexMeta.explicitMount(root(source), key)) {
					var pinned = ConvexSchema.mount(catalog, key, true);
					if (pinned == null) throw new StalePlanException(key);
					return pinned;
				}
				ConvexSchema mount = executingSchema(source, key);
				SQLDatabase db = mount.getDatabase();
				if (db != null) return new ConvexSchema(db.snapshot(), key);
				var read = reads.computeIfAbsent(mount.getView(), DatabaseView::forQuery);
				return read == mount.getView() ? mount : new ConvexSchema(read, key);
			});
		}
	}

	static final class Replan extends RuntimeException {
		private static final long serialVersionUID = 1L;
	}

	/** Only a SELECT still binding its first attempt can retry. */
	public static void unavailablePath(DataContext context) {
		if (context instanceof QueryContext query && query.canReplan) throw new Replan();
	}

	/** Redirect this statement's scans without changing any connection-wide mounts. */
	public record StatementContext(DataContext source, ConvexSchema target) implements DelegatingContext {}

	/** Enumerate the same Convex mounts that this execution can read, including empty schemas. */
	static Set<String> schemaNames(DataContext context) {
		if (context instanceof StatementContext local) context = local.source();
		var root = root(context);
		var names = ConvexMeta.mountedNames(root);
		if (context instanceof QueryContext query && query.catalog != null) {
			for (String name : query.catalog.schemaNames()) {
				if (!ConvexMeta.explicitMount(root, name)) names.add(name);
			}
		}
		return names;
	}

	/**
	 * Gets a table from the schema attached to the current connection's data context.
	 * This preserves instance and transaction isolation without a global name lookup.
	 *
	 * @param context Current statement data context
	 * @param schemaName Schema name
	 * @param tableName Table name
	 * @return The connection-local ConvexTable
	 */
	public static ConvexTable getTable(DataContext context, String schemaName, String tableName) {
		return getSchema(context, schemaName).getConvexTable(tableName);
	}

	/** Resolve the same execution binding for table scans, lookups and virtual catalogues. */
	public static ConvexSchema getSchema(DataContext context, String schemaName) {
		if (context == null) throw new IllegalStateException("No data context for schema lookup");
		if (context instanceof StatementContext local) {
			if (local.target().getName().equals(schemaName)) return local.target();
			context = local.source();
		}
		return context instanceof QueryContext query ? query.snapshot(schemaName) : executingSchema(context, schemaName);
	}

	private static SchemaPlus root(DataContext context) {
		// A prepared signature's root schema is a planning snapshot. The query
		// provider is the executing connection, whose schema follows BEGIN/COMMIT.
		return context.getQueryProvider() instanceof CalciteConnection connection
				? connection.getRootSchema() : context.getRootSchema();
	}

	private static ConvexSchema executingSchema(DataContext context, String schemaName) {
		SchemaPlus root = root(context);
		SchemaPlus schema=(root==null) ? null : root.getSubSchema(schemaName);
		if (schema == null && ConvexMeta.catalog(context) != null) {
			throw new StalePlanException(schemaName);
		}
		ConvexSchema convexSchema=(schema==null) ? null : schema.unwrap(ConvexSchema.class);
		if (convexSchema==null) {
			throw new IllegalStateException(
					"No Convex schema found for '" + schemaName + "' in the current connection");
		}
		return convexSchema;
	}

	@Override
	public Schema create(SchemaPlus parentSchema, String name, Map<String, Object> operand) {
		ConvexSchema schema = createSchema(name);
		if (schema != null) {
			return schema;
		}
		throw new IllegalArgumentException(
			"No database registered with name '" + name +
			"'. Register via ConvexDB.register(dbName) first.");
	}
}
