package convex.db.jdbc;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.calcite.avatica.AvaticaConnection;
import org.apache.calcite.avatica.Meta;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.jdbc.ConvexMeta;
import org.apache.calcite.jdbc.Driver;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.runtime.Hook;

import convex.core.store.AStore;
import convex.core.util.Shutdown;
import convex.db.ConvexDB;
import convex.db.calcite.ConvexSchema;
import convex.db.calcite.CatalogRoot;
import convex.db.calcite.InformationSchema;
import convex.db.calcite.IndexDdl;
import convex.db.calcite.DatabaseWriter;
import convex.db.calcite.ConvexPrepare;
import convex.db.calcite.ConvexLogicalTableModifyRule;
import convex.db.calcite.ConvexTableModifyRule;
import convex.db.calcite.rules.ConvexRules;
import convex.db.calcite.rules.SemiJoinRules;
import convex.db.calcite.rules.ConvexEnumerableAggregateRule;
import convex.db.calcite.rules.ConvexEnumerableJoinRule;
import convex.db.lattice.RowLWW;
import convex.db.lattice.DatabaseView;
import convex.db.lattice.SchemaCatalog;
import convex.db.lattice.SQLDatabase;
import convex.db.calcite.SqlDatabaseAdapter;
import convex.db.calcite.SqlSchemaCatalog;
import convex.db.lattice.DatabaseComponent;
import convex.db.lattice.MultiSchemaDatabase;
import convex.db.calcite.TableDdl;
import convex.etch.EtchStore;
import convex.lattice.LatticeHost;
import convex.node.NodeServer;

import org.apache.calcite.adapter.enumerable.EnumerableRules;

/**
 * JDBC Driver for Convex SQL databases.
 *
 * <p>Provides standard JDBC connectivity to Convex lattice-backed tables
 * via Apache Calcite. This is a local, in-process driver — there is no
 * network protocol between the JDBC client and the database.
 *
 * <p>Connection URL formats:
 * <pre>
 * jdbc:convex:mydb                          — named in-memory database
 * jdbc:convex:mem:mydb                      — named in-memory (explicit)
 * jdbc:convex:file:/data/mydb.etch          — persistent (Etch-backed)
 * jdbc:convex:database=mydb                 — legacy format (uses registry)
 * </pre>
 *
 * <p>Parameters are appended with semicolons:
 * <pre>
 * jdbc:convex:file:/data/store.etch;database=market
 * </pre>
 * A URL may carry only {@code database}, and any other parameter is refused. Of the
 * connection properties, only that one is read. How SQL identifiers resolve is the
 * database's own setting, {@link IdentifierPolicy}.
 *
 * <p>A file-backed database is saved durably on each commit, when a connection
 * closes, by {@link #closeAll()} and at JVM shutdown. Auto-committed statements
 * on a connection that stays open are saved when it closes.
 * Read-only connections request no save unless they attempted writes before
 * switching to read-only mode.
 *
 * <p>The in-memory and file-backed instances this driver creates merge with the
 * per-row last-write-wins policy, {@link RowLWW#merge}, which also reconciles
 * concurrent transactions. An application that needs another policy constructs its
 * own {@link ConvexDB} and connects with {@link ConvexDB#getConnection(String)}.
 *
 * <p>Usage:
 * <pre>
 * // Simple — no setup needed
 * Connection conn = DriverManager.getConnection("jdbc:convex:mydb");
 *
 * // Persistent
 * Connection conn = DriverManager.getConnection("jdbc:convex:file:/data/mydb.etch");
 *
 * // Direct from a ConvexDB the application holds (no DriverManager)
 * Connection conn = cdb.getConnection("mydb");
 * </pre>
 *
 * <p><b>Note:</b> This driver registers Convex-specific planner rules globally via
 * a {@link Hook#PLANNER} hook. The query rules (SELECT) only match ConvexTable
 * and won't affect other Calcite adapters. However, the DML rule replacement
 * (removing ENUMERABLE_TABLE_MODIFICATION_RULE) is global.
 */
public class ConvexDriver extends Driver {

	public static final String PREFIX = "jdbc:convex:";

	/** Parameter naming the database within the instance. */
	static final String PARAM_DATABASE = "database";

	/** Open database instances, keyed by canonical identifier. */
	public static final ConcurrentHashMap<String, ManagedInstance> instances = new ConcurrentHashMap<>();

	/** Setup shared while Avatica creates the meta inside {@code super.connect}. */
	private static final class Opening {
		final Runnable save;
		final boolean readOnly;
		ConvexMeta meta;
		Opening(Runnable save, boolean readOnly) { this.save = save; this.readOnly = readOnly; }
	}
	private static final ThreadLocal<Opening> CONNECTING = new ThreadLocal<>();

	static {
		new ConvexDriver().register();

		// Register Convex rules with the planner.
		Hook.PLANNER.add((RelOptPlanner planner) -> {
			planner.removeRule(EnumerableRules.ENUMERABLE_AGGREGATE_RULE);
			planner.addRule(ConvexEnumerableAggregateRule.INSTANCE);
			planner.removeRule(EnumerableRules.ENUMERABLE_JOIN_RULE);
			planner.addRule(ConvexEnumerableJoinRule.INSTANCE);
			SemiJoinRules.install(planner);
			planner.removeRule(EnumerableRules.ENUMERABLE_TABLE_MODIFICATION_RULE);
			planner.addRule(ConvexTableModifyRule.INSTANCE);
			planner.addRule(ConvexLogicalTableModifyRule.INSTANCE);
			for (RelOptRule rule : ConvexRules.queryRules()) {
				planner.addRule(rule);
			}
		});
	}

	public ConvexDriver() {
		super(ConvexPrepare::new);
	}

	@Override
	public Meta createMeta(AvaticaConnection connection) {
		Opening opening = CONNECTING.get();
		if (opening == null) return ConvexMeta.create(connection);
		opening.meta = ConvexMeta.create(connection, opening.save, opening.readOnly);
		return opening.meta;
	}

	@Override
	protected String getConnectStringPrefix() {
		return PREFIX;
	}

	@Override
	public Connection connect(String url, Properties info) throws SQLException {
		if (!acceptsURL(url)) return null;

		// Parse the URL into mode + identifier + params
		ParsedURL parsed = parseURL(url, info);

		// Resolve the ConvexDB instance
		ManagedInstance file = (parsed.mode == ParsedURL.Mode.FILE) ? resolveFileInstance(parsed.identifier) : null;
		ConvexDB cdb = (file != null) ? file.cdb : resolveInstance(parsed);
		if (cdb == null) {
			throw new SQLException("Cannot resolve database for URL: " + url);
		}

		return open(cdb.database(parsed.database), (file == null) ? null : file::checkpoint);
	}

	/**
	 * Creates a JDBC Connection bound to a database of a ConvexDB instance, as
	 * {@link ConvexDB#getConnection(String)}. The database is reached through the
	 * connection only: no URL is parsed, and the driver's instances are untouched.
	 *
	 * @param cdb ConvexDB instance
	 * @param database Database name within the ConvexDB, which may be any string
	 * @return JDBC Connection
	 */
	public static Connection connect(ConvexDB cdb, String database) throws SQLException {
		return connect(cdb.database(database));
	}

	/**
	 * Opens a connection directly on a database binding, without registering a name.
	 * A {@link SQLDatabase#readOnly()} binding cannot be made writable through JDBC.
	 * Persistence remains the embedder's responsibility.
	 *
	 * @param database Live database binding
	 * @return Connection bound to the supplied database
	 * @throws SQLException if connection creation fails
	 */
	public static Connection connect(SQLDatabase database) throws SQLException {
		Connection conn = new ConvexDriver().open(database, null);
		if (conn == null) {
			throw new SQLException("Failed to create connection");
		}
		return conn;
	}

	/**
	 * Opens a read-only connection over a custom view. The application controls
	 * the view's lifetime and transaction scope. Unquoted names fold to upper case.
	 *
	 * @param name Schema name on this connection
	 * @param view Tables visible to this connection
	 * @return A connection without a registry entry or an implicit database
	 */
	public static Connection connectView(String name, DatabaseView view) throws SQLException {
		Connection conn = new ConvexDriver().open(new ConvexSchema(view, name), IdentifierPolicy.UPPER, true, null);
		if (conn == null) throw new SQLException("Failed to create connection");
		return conn;
	}

	/**
	 * Pin the current catalogue for the lifetime of a read-only connection.
	 * A retained snapshot can also be supplied to query an earlier revision.
	 */
	public static Connection connectSnapshot(String name, DatabaseView.Forkable database) throws SQLException {
		return connectView(name, database.forQuery());
	}

	/**
	 * Opens a custom database for reads and DML. The application owns the active
	 * draft and its publication unless it supplies a forkable view and writer
	 * on the same object. DDL requires separate grants.
	 */
	public static Connection connectView(String name, DatabaseView view, DatabaseWriter writer) throws SQLException {
		return connectView(name, view, writer, null, null);
	}

	/** Opens a custom schema with independent, optional grants for row writes and index DDL. */
	public static Connection connectView(String name, DatabaseView view, DatabaseWriter writer, IndexDdl indexes) throws SQLException {
		return connectView(name, view, writer, indexes, null);
	}

	/** Grant the component's full SQL capabilities, respecting read-only storage. */
	public static Connection connect(String name, DatabaseComponent db) throws SQLException {
		return connect(name, new SqlDatabaseAdapter(db));
	}

	/** Open all capabilities of an explicitly adapted catalogue. */
	public static Connection connect(String name, SqlDatabaseAdapter db) throws SQLException {
		return connectView(name, db, db, db, db);
	}

	/** Open a native multi-schema database with standard SQL adapters. */
	public static Connection connect(MultiSchemaDatabase database) throws SQLException {
		return connect(new SqlSchemaCatalog(database));
	}

	/** Open a native multi-schema database with a specified default schema. */
	public static Connection connect(String name, MultiSchemaDatabase database) throws SQLException {
		return connect(name, new SqlSchemaCatalog(database));
	}

	/** Open an entire schema catalogue, initially resolving unqualified names in PUBLIC. */
	public static Connection connect(SchemaCatalog database) throws SQLException {
		return connect("PUBLIC", database);
	}

	/** Select a default schema without narrowing the transaction to that schema. */
	public static Connection connect(String name, SchemaCatalog database) throws SQLException {
		return new ConvexDriver().open(null, IdentifierPolicy.UPPER, database.isReadOnly(), null,
				new CatalogRoot(database), name);
	}

	/** Independent grants for statements, index DDL and table DDL. */
	public static Connection connectView(String name, DatabaseView view, DatabaseWriter writer, IndexDdl indexes,
			TableDdl tables) throws SQLException {
		var schema = new ConvexSchema(view, writer, indexes, tables, name);
		Connection conn = new ConvexDriver().open(schema, IdentifierPolicy.UPPER, schema.isReadOnly(), null);
		if (conn == null) throw new SQLException("Failed to create connection");
		return conn;
	}

	/**
	 * Opens a Calcite connection whose schema is the given database, under its own
	 * name, resolving identifiers by the database's {@link IdentifierPolicy}.
	 * Transactions on the connection fork that database.
	 *
	 * @param db Database the connection is bound to
	 * @param save Saves published state durably after each commit and when the
	 *        connection closes, or null for none
	 * @return JDBC Connection, or null if Calcite does not accept the URL
	 * @throws SQLException with SQLSTATE 0A000 if the database's identifier policy is unknown
	 */
	private Connection open(SQLDatabase db, Runnable save) throws SQLException {
		return open(new ConvexSchema(db, db.getName().toString()), IdentifierPolicy.of(db), db.isReadOnly(), save);
	}

	private Connection open(ConvexSchema schema, IdentifierPolicy identifiers, boolean readOnly, Runnable save)
			throws SQLException {
		return open(schema, identifiers, readOnly, save, null, schema.getName());
	}

	private Connection open(ConvexSchema schema, IdentifierPolicy identifiers, boolean readOnly, Runnable save,
			CatalogRoot catalog, String name) throws SQLException {
		// Calcite reads only the properties set here, from a URL with no parameters:
		// its plugin properties name classes to load, so none comes from a caller
		Properties props = new Properties();
		identifiers.setProperties(props);
		props.setProperty("parserFactory", "convex.db.calcite.ConvexDdlExecutor#PARSER_FACTORY");
		// Column types are presented in this type system, so it is not optional
		props.setProperty("typeSystem", "convex.db.calcite.ConvexTypeSystem#INSTANCE");

		// SubqueryJoins does this step
		props.setProperty("forceDecorrelate", "false");

		// Get connection from Calcite
		Connection conn;
		Opening opening = new Opening(save, readOnly);
		CONNECTING.set(opening);
		try {
			conn = catalog == null ? super.connect(PREFIX, props) : ConvexMeta.openCatalog(this, props, catalog);
		} finally {
			CONNECTING.remove();
		}
		if (conn == null) return null;

		// Set up ConvexSchema
		if (conn instanceof CalciteConnection calciteConn) {
			boolean lower = identifiers == IdentifierPolicy.LOWER;
			String information = lower ? "information_schema" : "INFORMATION_SCHEMA";
			if (calciteConn.getRootSchema().getSubSchema(information) == null && !information.equals(name)) {
				calciteConn.getRootSchema().add(information, new InformationSchema(lower));
			}
			if (schema != null) calciteConn.getRootSchema().add(name, schema);
			calciteConn.setSchema(name);
		}
		// Align Avatica's connection properties with ConvexMeta's initial live view.
		conn.setAutoCommit(true);
		conn.setReadOnly(readOnly);

		return JdbcErrors.wrap(conn, opening.meta);
	}

	// ========== URL Parsing ==========

	/** Parsed URL components. */
	static class ParsedURL {
		enum Mode { MEM, FILE, LEGACY }
		final Mode mode;
		final String identifier; // name for mem, path for file, name for legacy
		final String database;   // database name within the ConvexDB

		ParsedURL(Mode mode, String identifier, String database) {
			this.mode = mode;
			this.identifier = identifier;
			this.database = database;
		}
	}

	/**
	 * Parses a JDBC URL into mode, identifier and database name.
	 * The URL may carry only the driver's own parameters, which override the same
	 * connection properties; no other connection property is read.
	 *
	 * @throws SQLException if the URL carries any other parameter, or a malformed one
	 */
	ParsedURL parseURL(String url, Properties info) throws SQLException {
		String params = url.substring(PREFIX.length());

		// Split off semicolon-separated parameters
		String path = params;
		String dbParam = info.getProperty(PARAM_DATABASE);
		if (params.contains(";")) {
			String[] parts = params.split(";", 2);
			path = parts[0];
			for (String kv : parts[1].split(";")) {
				if (kv.isBlank()) continue;
				int eq = kv.indexOf('=');
				if (eq <= 0) throw new SQLException("Malformed connection parameter: " + kv);
				String key = kv.substring(0, eq).trim();
				String val = kv.substring(eq + 1).trim();
				switch (key) {
					case PARAM_DATABASE -> dbParam = val;
					default -> throw new SQLException("Unknown connection parameter: " + key);
				}
			}
		}

		// Determine mode
		if (path.startsWith("file:")) {
			String filePath = path.substring(5);
			String database = (dbParam != null) ? dbParam : stemName(filePath);
			return new ParsedURL(ParsedURL.Mode.FILE, filePath, database);
		}

		if (path.startsWith("mem:")) {
			String name = path.substring(4);
			String database = (dbParam != null) ? dbParam : name;
			return new ParsedURL(ParsedURL.Mode.MEM, name, database);
		}

		// Legacy: database=name
		if (path.startsWith("database=")) {
			String name = path.substring(9);
			return new ParsedURL(ParsedURL.Mode.LEGACY, name, name);
		}

		// Bare name — treat as mem:
		if (!path.isEmpty() && !path.contains("=")) {
			String database = (dbParam != null) ? dbParam : path;
			return new ParsedURL(ParsedURL.Mode.MEM, path, database);
		}

		// Fallback: check properties
		if (dbParam != null) {
			return new ParsedURL(ParsedURL.Mode.LEGACY, dbParam, dbParam);
		}

		return new ParsedURL(ParsedURL.Mode.MEM, "default", "default");
	}

	/** Extracts a name from a file path (stem without extension). */
	static String stemName(String path) {
		String name = new File(path).getName();
		int dot = name.lastIndexOf('.');
		return (dot > 0) ? name.substring(0, dot) : name;
	}

	// ========== Instance Resolution ==========

	/**
	 * Resolves or creates the ConvexDB instance for a parsed URL.
	 */
	ConvexDB resolveInstance(ParsedURL parsed) throws SQLException {
		switch (parsed.mode) {
			case LEGACY:
				// Use the existing static registry for backward compat
				ConvexDB legacy = ConvexDB.lookup(parsed.identifier);
				if (legacy == null) {
					// Fall through to mem: behaviour — auto-create
					return resolveMemInstance(parsed.identifier);
				}
				return legacy;

			case MEM:
				return resolveMemInstance(parsed.identifier);

			case FILE:
				return resolveFileInstance(parsed.identifier).cdb;

			default:
				throw new SQLException("Unknown mode: " + parsed.mode);
		}
	}

	/** Gets or creates a named in-memory instance. */
	private ConvexDB resolveMemInstance(String name) {
		String key = "mem:" + name;
		return instances.computeIfAbsent(key, k -> {
			ConvexDB cdb = ConvexDB.create(RowLWW::merge);
			return new ManagedInstance(cdb, null, null);
		}).cdb;
	}

	/**
	 * Gets or creates a file-backed instance, saved at JVM shutdown unless closed first.
	 *
	 * @throws SQLException if the instance cannot be opened; nothing it opened stays open
	 */
	private ManagedInstance resolveFileInstance(String path) throws SQLException {
		String key;
		try {
			key = "file:" + new File(path).getCanonicalPath();
		} catch (IOException e) {
			key = "file:" + new File(path).getAbsolutePath();
		}

		try {
			return instances.computeIfAbsent(key, k -> {
				try {
					return openFileInstance(new File(path));
				} catch (Exception e) {
					throw new OpenFailure(e);
				}
			});
		} catch (OpenFailure e) {
			if (e.getCause() instanceof InterruptedException) Thread.currentThread().interrupt();
			throw new SQLException("Failed to open Etch store: " + path, e.getCause());
		}
	}

	/**
	 * Opens the store, the host and the node over a file. If a step fails, the node
	 * and the store are closed again, so the store's file lock is released.
	 */
	private static ManagedInstance openFileInstance(File file) throws Exception {
		EtchStore store = EtchStore.create(file);
		NodeServer<?> launched = null;
		try {
			var host = LatticeHost.open(ConvexDB.EMPTY, store);
			ConvexDB cdb = host.addApplication(new ConvexDB(host.cursor(), RowLWW::merge));
			var server = new NodeServer<>(host);
			launched = server;
			server.launch();
			ManagedInstance created = new ManagedInstance(cdb, server, store);
			Shutdown.addHook(Shutdown.SERVICE, created.shutdownHook);
			return created;
		} catch (Exception | Error e) {
			// Not the host: closing it saves, and an open that failed has nothing to save
			if (launched != null) {
				try {
					launched.close();
				} catch (Exception | Error cleanup) {
					e.addSuppressed(cleanup);
				}
			}
			store.close();
			throw e;
		}
	}

	/** Carries a failure to open a file instance out of {@code computeIfAbsent}. */
	private static final class OpenFailure extends RuntimeException {
		private static final long serialVersionUID = 1L;

		OpenFailure(Exception cause) {
			super(cause);
		}
	}

	/**
	 * Saves and closes all managed instances, then removes them. Intended for
	 * testing. Every instance is closed; the first failure is rethrown afterwards.
	 */
	public static void closeAll() {
		RuntimeException failure = null;
		for (ManagedInstance inst : instances.values()) {
			try {
				inst.close();
			} catch (IOException e) {
				failure = append(failure, new UncheckedIOException("Unable to save Convex database", e));
			} catch (RuntimeException e) {
				failure = append(failure, e);
			}
		}
		instances.clear();
		if (failure != null) throw failure;
	}

	private static RuntimeException append(RuntimeException current, RuntimeException next) {
		if (current == null) return next;
		current.addSuppressed(next);
		return current;
	}

	/** A managed ConvexDB instance with optional server and store. */
	public static class ManagedInstance {
		public final ConvexDB cdb;
		final NodeServer<?> server; // null for mem: mode
		final AStore store;         // null for mem: mode
		private final Runnable shutdownHook = () -> {
			try {
				close();
			} catch (IOException e) {
				throw new UncheckedIOException("Unable to save Convex database at shutdown", e);
			}
		};

		ManagedInstance(ConvexDB cdb, NodeServer<?> server, AStore store) {
			this.cdb = cdb;
			this.server = server;
			this.store = store;
		}

		/** Saves published state durably; no-op for an in-memory instance. */
		void checkpoint() {
			if (server == null) return;
			try {
				server.getHost().checkpoint();
			} catch (IOException e) {
				throw new UncheckedIOException("Unable to save Convex database", e);
			}
		}

		/**
		 * Saves, publishing through the node, then closes the node, the host and the
		 * store; no-op for an in-memory instance.
		 */
		void close() throws IOException {
			if (server == null) return;
			Shutdown.removeHook(Shutdown.SERVICE, shutdownHook);
			var host = server.getHost();
			try (store; host; server) {
				host.checkpoint();
			}
		}
	}
}
