package convex.db.calcite;

import java.io.Reader;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.apache.calcite.jdbc.CalcitePrepare;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.jdbc.ConvexMeta;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.schema.Schema;
import org.apache.calcite.server.DdlExecutorImpl;
import org.apache.calcite.server.DdlExecutor;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlUtil;
import org.apache.calcite.sql.ddl.SqlColumnDeclaration;
import org.apache.calcite.sql.ddl.SqlCreateTable;
import org.apache.calcite.sql.ddl.SqlDropObject;
import org.apache.calcite.sql.parser.SqlAbstractParserImpl;
import org.apache.calcite.sql.parser.SqlParserImplFactory;
import org.apache.calcite.jdbc.ContextSqlValidator;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.util.Pair;
import org.apache.calcite.util.Util;

import static java.util.Objects.requireNonNull;
import static org.apache.calcite.util.Static.RESOURCE;

/**
 * DDL executor that creates Convex lattice-backed tables instead of
 * Calcite's default in-memory MutableArrayTable.
 *
 * <p>Supports CREATE TABLE and DROP TABLE on the standard database and
 * CREATE INDEX and DROP INDEX on mounts granting {@link IndexDdl}.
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

	/** Resolve logical names only. The mounted provider controls the catalogue and edits. */
	public void execute(IndexSqlParser.Statement statement, CalcitePrepare.Context context) {
		var target = schema(context, statement.table == null ? statement.name : statement.table);
		try {
			if (target.left == null) throw new SQLException("Unknown schema", "3F000");
			var mount = target.left.plus().unwrap(ConvexSchema.class);
			if (mount == null) throw new SQLException("Index DDL requires a Convex schema", "0A000");
			ConvexMeta.checkWriteTarget(context.getDataContext(), mount.getDatabase());
			var ddl = mount.indexDdl();
			if (statement.table == null) {
				ddl.dropIndex(target.right, statement.conditional);
				return;
			}
			var entry = target.left.getTable(target.right, caseSensitive(context));
			if (entry == null) throw new SQLException("Unknown table " + target.right, "42P01");
			var table = mount.getView().getTableView(entry.name);
			if (table == null) throw new SQLException("Unknown table " + entry.name, "42P01");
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
			ddl.createIndex(entry.name, binding, statement.name.getSimple(), List.copyOf(columns),
					statement.unique, statement.conditional);
		} catch (SQLException failure) {
			throw new IllegalStateException(failure);
		}
	}

	/**
	 * Executes CREATE TABLE by creating a Convex lattice-backed table.
	 */
	public void execute(SqlCreateTable create, CalcitePrepare.Context context) {
		final Pair<CalciteSchema, String> pair = schema(context, create.name);
		CalciteSchema schema = requireNonNull(pair.left, "schema");
		requireWritable(schema, context);
		String tableName = pair.right;

		// Check if table already exists, under whatever case it is stored
		CalciteSchema.TableEntry existing = schema.getTable(tableName, caseSensitive(context));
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

		List<String> columnNames = new ArrayList<>();
		List<ConvexColumnType> columnTypes = new ArrayList<>();
		SqlValidator validator = new ContextSqlValidator(context, true);

		for (SqlNode node : create.columnList) {
			if (node instanceof SqlColumnDeclaration col) {
				columnNames.add(col.name.getSimple());
				RelDataType relType = col.dataType.deriveType(validator, true);
				columnTypes.add(ConvexColumnType.fromRelDataType(relType));
			} else if (node instanceof SqlIdentifier id) {
				columnNames.add(id.getSimple());
				columnTypes.add(ConvexColumnType.of(ConvexType.ANY));
			}
		}

		// Find the ConvexSchema and create the table in the lattice
		Schema unwrapped = schema.plus().unwrap(ConvexSchema.class);
		if (unwrapped instanceof ConvexSchema convexSchema) {
			convexSchema.getTables().createTable(tableName,
					columnNames.toArray(new String[0]),
					columnTypes.toArray(new ConvexColumnType[0]));
			// Add to Calcite's schema so it's immediately visible
			schema.plus().add(tableName, convexSchema.getConvexTable(tableName));
		} else {
			throw new IllegalStateException(
					"CREATE TABLE requires a ConvexSchema, got: " + schema.plus().getClass());
		}
	}

	/**
	 * Executes DROP TABLE / DROP VIEW / DROP SCHEMA etc.
	 */
	public void execute(SqlDropObject drop, CalcitePrepare.Context context) {
		final Pair<CalciteSchema, String> pair = schema(context, drop.name);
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
			// The table under its stored name, resolved as the connection does
			CalciteSchema.TableEntry entry = schema.getTable(name, caseSensitive(context));
			if (entry == null) {
				if (drop.ifExists) return;
				throw ConvexSqlValidation.newContextException(drop.name.getParserPosition(),
						RESOURCE.objectNotFound(name));
			}
			// Drop from lattice
			Schema unwrapped = schema.plus().unwrap(ConvexSchema.class);
			if (unwrapped instanceof ConvexSchema convexSchema) {
				convexSchema.dropTable(entry.name);
			}
			// Remove from Calcite
			schema.removeTable(entry.name);
			break;
		default:
			throw new UnsupportedOperationException("DROP " + drop.getKind() + " not supported");
		}
	}

	private static void requireWritable(CalciteSchema schema, CalcitePrepare.Context context) {
		ConvexSchema convex = schema.plus().unwrap(ConvexSchema.class);
		if (convex != null) {
			convex.requireWritable();
			ConvexMeta.checkWriteTarget(context.getDataContext(), convex.getDatabase());
		}
	}

	private static Pair<CalciteSchema, String> schema(
			CalcitePrepare.Context context, SqlIdentifier id) {
		final String name;
		final List<String> path;
		if (id.isSimple()) {
			path = context.getDefaultSchemaPath();
			name = id.getSimple();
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

	/** Whether this connection compares identifiers case-sensitively. */
	private static boolean caseSensitive(CalcitePrepare.Context context) {
		return context.config().caseSensitive();
	}
}
