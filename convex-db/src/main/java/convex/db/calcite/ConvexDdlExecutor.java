package convex.db.calcite;

import java.io.Reader;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;

import org.apache.calcite.jdbc.CalcitePrepare;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.jdbc.ConvexMeta;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.server.DdlExecutorImpl;
import org.apache.calcite.server.DdlExecutor;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.ddl.SqlKeyConstraint;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlUtil;
import org.apache.calcite.sql.ddl.SqlColumnDeclaration;
import org.apache.calcite.sql.ddl.SqlCreateTable;
import org.apache.calcite.sql.ddl.SqlCreateSchema;
import org.apache.calcite.sql.ddl.SqlDropSchema;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.ddl.SqlDropObject;
import org.apache.calcite.sql.parser.SqlAbstractParserImpl;
import org.apache.calcite.sql.parser.SqlParserImplFactory;
import org.apache.calcite.jdbc.ContextSqlValidator;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.util.Pair;
import org.apache.calcite.util.Util;

import static org.apache.calcite.util.Static.RESOURCE;

/**
 * DDL executor that creates Convex lattice-backed tables instead of
 * Calcite's default in-memory MutableArrayTable.
 *
 * <p>Supports table DDL on the standard database or mounts granting
 * {@link TableDdl}, and index DDL on mounts granting {@link IndexDdl}.
 * Schema and table names are resolved as the connection's case sensitivity
 * says, the same as in queries.
 */
public class ConvexDdlExecutor extends DdlExecutorImpl {

	public static final ConvexDdlExecutor INSTANCE = new ConvexDdlExecutor();

	public static final SqlParserImplFactory PARSER_FACTORY =
		new SqlParserImplFactory() {
			@Override public SqlAbstractParserImpl getParser(Reader stream) {
				return new IndexSqlParser(stream);
			}

			@Override public DdlExecutor getDdlExecutor() {
				return ConvexDdlExecutor.INSTANCE;
			}
		};

	protected ConvexDdlExecutor() {}

	public void execute(SqlCreateSchema create, CalcitePrepare.Context context) {
		if (create.getReplace()) throw unsupported("CREATE OR REPLACE SCHEMA");
		schemaDdl(context, create.name, true, create.ifNotExists);
	}

	public void execute(SqlDropSchema drop, CalcitePrepare.Context context) {
		if (((SqlLiteral) drop.operand(0)).booleanValue()) throw unsupported("DROP FOREIGN SCHEMA");
		schemaDdl(context, drop.name, false, drop.ifExists);
	}

	private static void schemaDdl(CalcitePrepare.Context context, SqlIdentifier name, boolean create, boolean conditional) {
		var root = context.getMutableRootSchema();
		if (!(root.schema instanceof CatalogRoot catalog)) throw unsupported("Schema DDL requires a schema catalogue");
		if (!name.isSimple()) throw unsupported("Nested schemas");
		try {
			if (catalog.isReadOnly()) throw new SQLException("Database is read-only", "25006");
			String key = name.getSimple();
			var existing = root.getSubSchema(key, true);
			if (existing != null && (!(existing.schema instanceof ConvexSchema mount) || mount.catalog() != catalog.current())) {
				throw new SQLException("Schema belongs to another mount: " + key, "42501");
			}
			if (create) catalog.current().createSchema(key, conditional);
			else catalog.current().dropSchema(key, conditional);
		} catch (SQLException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Resolve logical names only. The mounted provider controls the catalogue and edits. */
	public void execute(IndexSqlParser.Statement statement, CalcitePrepare.Context context) {
		var target = statement.table == null ? schema(context, statement.name, Target.INDEX)
				: schema(context, statement.table, Target.TABLE);
		try {
			if (target.left == null) throw new SQLException("Unknown schema", "3F000");
			if (!(target.left.schema instanceof ConvexSchema mount)) throw new SQLException("Index DDL requires a Convex schema", "0A000");
			ConvexMeta.checkWriteTarget(context.getDataContext(), mount);
			var ddl = mount.indexDdl();
			if (statement.table == null) {
				ddl.dropIndex(target.right, statement.conditional);
				return;
			}
			String tableName = resolveTable(mount, target.right, caseSensitive(context));
			var table = mount.getView().getTableView(tableName);
			if (table == null) throw new SQLException("Unknown table " + tableName, "42P01");
			var binding = table.getBinding();
			var names = binding.columnNames();
			var seen = new HashSet<String>();
			var columns = new ArrayList<IndexDdl.Column>();
			for (var column : statement.columns) {
				String found = null;
				for (var name : names) {
					if (caseSensitive(context) ? name.equals(column.name()) : name.equalsIgnoreCase(column.name())) {
						if (found != null) throw new SQLException("Ambiguous column " + column.name(), "42702");
						found = name;
					}
				}
				if (found == null) throw new SQLException("Unknown column " + column.name(), "42703");
				if (!seen.add(found)) throw new SQLException("Repeated column " + found, "42701");
				columns.add(new IndexDdl.Column(found, column.descending()));
			}
			ddl.createIndex(tableName, binding, statement.name.getSimple(), List.copyOf(columns),
					statement.unique, statement.conditional);
		} catch (SQLException failure) {
			throw new IllegalStateException(failure);
		}
	}

	/**
	 * Executes CREATE TABLE by creating a Convex lattice-backed table.
	 */
	public void execute(SqlCreateTable create, CalcitePrepare.Context context) {
		final Pair<CalciteSchema, String> pair = schema(context, create.name, Target.NEW_TABLE);
		CalciteSchema schema = pair.left;
		if (schema == null) throw new IllegalStateException(new SQLException("Unknown schema", "3F000"));
		requireWritable(schema, context);
		String tableName = pair.right;
		var mount = schema.plus().unwrap(ConvexSchema.class);
		var ddl = mount == null ? null : mount.tableDdl();
		if (ddl != null && (create.getReplace() || create.query != null)) {
			throw unsupported("CREATE OR REPLACE and CREATE TABLE AS");
		}

		// Check if table already exists, under whatever case it is stored
		CalciteSchema.TableEntry existing = ddl == null ? schema.getTable(tableName, caseSensitive(context)) : null;
		if (existing != null) {
			if (create.ifNotExists) return;
			if (!create.getReplace()) {
				throw SqlUtil.newContextException(create.name.getParserPosition(),
						RESOURCE.tableExists(existing.name));
			}
			tableName = existing.name;
		}

		// Extract column names and types from the DDL
		if (create.columnList == null) {
			throw SqlUtil.newContextException(create.name.getParserPosition(),
					RESOURCE.createTableRequiresColumnList());
		}

		var columns = new ArrayList<TableDdl.Column>();
		SqlNodeList primary = null;
		SqlValidator validator = new ContextSqlValidator(context, true);

		for (SqlNode node : create.columnList) {
			if (node instanceof SqlColumnDeclaration col) {
				if (col.expression != null) throw unsupported("Column expressions");
				if (ddl == null && !columns.isEmpty() && Boolean.FALSE.equals(col.dataType.getNullable())) {
					throw unsupported("NOT NULL outside the primary key");
				}
				RelDataType relType = col.dataType.deriveType(validator, true);
				var type = ConvexColumnType.fromRelDataType(relType);
				columns.add(new TableDdl.Column(col.name.getSimple(), type, !Boolean.FALSE.equals(col.dataType.getNullable())));
			} else if (node instanceof SqlIdentifier id) {
				var type = ConvexColumnType.of(ConvexType.ANY);
				columns.add(new TableDdl.Column(id.getSimple(), type, true));
			} else if (node instanceof SqlKeyConstraint constraint && node.getKind() == SqlKind.PRIMARY_KEY) {
				if (primary != null) throw new IllegalStateException(new SQLException("Multiple primary keys", "42P16"));
				primary = constraint.operand(1);
			} else {
				throw unsupported("Table constraint " + node.getKind());
			}
		}

		if (ddl != null || primary != null) {
			try {
				boolean exact = caseSensitive(context);
				var keys = primaryKey(columns, primary, exact);
				if (ddl != null) {
					ddl.createTable(resolveTable(mount, tableName, exact), List.copyOf(columns), keys, create.ifNotExists);
					return;
				}
				if (!keys.equals(List.of(0))) throw unsupported("Non-first primary keys on standard SQL tables");
			} catch (SQLException e) {
				throw new IllegalStateException(e);
			}
		}

		// Find the ConvexSchema and create the table in the lattice
		if (mount != null) {
			boolean created = mount.getTables().createTable(tableName,
					columns.stream().map(TableDdl.Column::name).toArray(String[]::new),
					columns.stream().map(TableDdl.Column::type).toArray(ConvexColumnType[]::new));
			if (!created && !create.getReplace()) {
				if (create.ifNotExists) return;
				throw SqlUtil.newContextException(create.name.getParserPosition(),
						RESOURCE.tableExists(tableName));
			}
			// Add to Calcite's schema so it's immediately visible
			schema.plus().add(tableName, mount.getConvexTable(tableName));
		} else {
			throw new IllegalStateException(
					"CREATE TABLE requires a ConvexSchema, got: " + schema.plus().getClass());
		}
	}

	private static List<Integer> primaryKey(List<TableDdl.Column> columns, SqlNodeList primary,
			boolean exact) throws SQLException {
		var ordinals = new TreeMap<String, Integer>(exact ? Comparator.naturalOrder() : String.CASE_INSENSITIVE_ORDER);
		for (int i = 0; i < columns.size(); i++) {
			String name = columns.get(i).name();
			if (ordinals.put(name, i) != null) throw new SQLException("Duplicate column " + name, "42701");
		}
		if (primary == null) return List.of();
		var keys = new ArrayList<Integer>();
		for (var part : primary) {
			String name = ((SqlIdentifier) part).getSimple();
			Integer ordinal = ordinals.get(name);
			if (ordinal == null) throw new SQLException("Unknown primary column " + name, "42703");
			if (keys.contains(ordinal)) throw new SQLException("Repeated primary column " + name, "42701");
			keys.add(ordinal);
		}
		return List.copyOf(keys);
	}

	/**
	 * Executes DROP TABLE / DROP VIEW / DROP SCHEMA etc.
	 */
	public void execute(SqlDropObject drop, CalcitePrepare.Context context) {
		final Pair<CalciteSchema, String> pair = schema(context, drop.name, Target.TABLE);
		CalciteSchema schema = pair.left;
		String name = pair.right;
		if (schema != null) requireWritable(schema, context);

		if (schema == null) {
			if (drop.ifExists) return;
			throw ConvexSqlValidation.newContextException(drop.name.getParserPosition(),
					RESOURCE.objectNotFoundWithin(name, "schema"));
		}

		switch (drop.getKind()) {
		case DROP_TABLE:
			var mount = schema.plus().unwrap(ConvexSchema.class);
			if (mount != null && mount.tableDdl() != null) {
				try {
					String resolved = resolveTable(mount, name, caseSensitive(context));
					var table = mount.getView().getTableView(resolved);
					if (table == null) {
						if (drop.ifExists) return;
						throw new SQLException("Unknown table " + resolved, "42P01");
					}
					mount.tableDdl().dropTable(resolved, table.getBinding(), drop.ifExists);
					return;
				} catch (SQLException e) {
					throw new IllegalStateException(e);
				}
			}
			// The table under its stored name, resolved as the connection does
			CalciteSchema.TableEntry entry = schema.getTable(name, caseSensitive(context));
			if (entry == null) {
				if (drop.ifExists) return;
				throw ConvexSqlValidation.newContextException(drop.name.getParserPosition(),
						RESOURCE.objectNotFound(name));
			}
			// Drop from lattice
			if (mount != null) mount.dropTable(entry.name);
			// Remove from Calcite
			schema.removeTable(entry.name);
			break;
		default:
			throw new UnsupportedOperationException("DROP " + drop.getKind() + " not supported");
		}
	}

	private static void requireWritable(CalciteSchema schema, CalcitePrepare.Context context) {
		if (!(schema.schema instanceof ConvexSchema convex)) throw unsupported("DDL outside a Convex schema");
		if (convex.tableDdl() == null) convex.requireWritable();
		ConvexMeta.checkWriteTarget(context.getDataContext(), convex);
	}

	private static IllegalStateException unsupported(String feature) {
		return new IllegalStateException(new java.sql.SQLFeatureNotSupportedException(feature, "0A000"));
	}

	private enum Target { NEW_TABLE, TABLE, INDEX }

	/** CREATE uses the first existing schema. Existing objects can belong to a later one. */
	private static Pair<CalciteSchema, String> schema(
			CalcitePrepare.Context context, SqlIdentifier id, Target target) {
		final String name;
		final List<String> path;
		if (id.isSimple()) {
			name = id.getSimple();
			var search = ConvexMeta.searchPath(context.getDataContext());
			if (search != null) {
				var root = context.getMutableRootSchema();
				CalciteSchema first = null;
				for (String candidate : search) {
					var sub = root.getSubSchema(candidate, caseSensitive(context));
					if (sub == null) continue;
					if (first == null) first = sub;
					if (target == Target.NEW_TABLE || matches(sub, target, name, caseSensitive(context))) {
						return Pair.of(sub, name);
					}
				}
				return Pair.of(first, name);
			}
			path = context.getDefaultSchemaPath();
		} else {
			path = Util.skipLast(id.names);
			name = Util.last(id.names);
		}
		CalciteSchema schema = context.getMutableRootSchema();
		for (String p : path) {
			CalciteSchema sub = schema.getSubSchema(p, caseSensitive(context));
			if (sub == null) return Pair.of(null, name);
			schema = sub;
		}
		return Pair.of(schema, name);
	}

	private static boolean matches(CalciteSchema schema, Target target, String name, boolean exact) {
		if (!(schema.schema instanceof ConvexSchema mount)) return target == Target.TABLE && schema.getTable(name, exact) != null;
		var view = mount.getView().forQuery();
		if (target == Target.TABLE && exact) return view.getTableView(name) != null;
		for (String table : view.getTableNames()) {
			if (target == Target.TABLE) {
				if (name.equalsIgnoreCase(table)) return true;
				continue;
			}
			var value = view.getTableView(table);
			if (value == null) continue;
			for (var index : value.indexes()) {
				if (exact ? name.equals(index.name()) : name.equalsIgnoreCase(index.name())) return true;
			}
		}
		return false;
	}

	// The mutable DDL schema caches names across statements. Resolve custom
	// tables on the provider's current catalogue, including after rollback.
	private static String resolveTable(ConvexSchema mount, String name, boolean exact) throws SQLException {
		if (exact) return name;
		String found = null;
		for (var candidate : mount.getView().getTableNames()) {
			if (!candidate.equalsIgnoreCase(name)) continue;
			if (found != null) throw new SQLException("Ambiguous table " + name, "42702");
			found = candidate;
		}
		return found == null ? name : found;
	}

	/** Whether this connection compares identifiers case-sensitively. */
	private static boolean caseSensitive(CalcitePrepare.Context context) {
		return context.config().caseSensitive();
	}
}
