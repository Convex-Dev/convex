package convex.db.psql;

import convex.core.crypto.TLS;
import convex.core.util.Cleanup;
import convex.db.calcite.StalePlanException;
import convex.db.calcite.pgcatalog.PgCatalogSchema;
import convex.db.jdbc.ConvexConnection;
import convex.db.psql.msg.*;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.ssl.SslHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;

/**
 * Handles the PostgreSQL wire protocol and executes SQL queries, on the thread that calls it.
 * {@link PgServer} calls it on a thread of its query pool, one message at a time.
 */
public class PgProtocolHandler extends ChannelInboundHandlerAdapter {

	private static final Logger log = LoggerFactory.getLogger(PgProtocolHandler.class);
	private static final AtomicInteger processIdCounter = new AtomicInteger(1000);
	private static final SecureRandom SECRET_KEYS = new SecureRandom();

	private static final Pattern CURRENT_SCHEMA = Pattern.compile("(?i)\\bcurrent_schema\\s*\\(\\s*\\)");
	private static final Pattern CURRENT_DATABASE = Pattern.compile("(?i)\\bcurrent_database\\s*\\(\\s*\\)");
	private static final Pattern USER_NAME = Pattern.compile("(?i)\\b(?:current_user|session_user)\\b");
	private static final Pattern VERSION = Pattern.compile("(?i)\\bversion\\s*\\(\\s*\\)");
	private static final Pattern BACKEND_PID = Pattern.compile("(?i)\\bpg_backend_pid\\s*\\(\\s*\\)");
	private static final Pattern PARAMETER = Pattern.compile("(?<![\\p{L}\\p{N}_$])\\$\\d+");

	/** The ::type casts removed by rewriteQuery, matched as whole type names */
	private static final Pattern CAST = Pattern.compile(
		"(?i)::(?:integer|int4|int8|int|bigint|text|varchar|regclass|oid)\\b");

	/** Rows are sent to the client in batches of about this size */
	private static final int ROW_BATCH_BYTES = 32 * 1024;

	/** Time allowed for a client's TLS handshake after the server answers SSLRequest */
	private static final long TLS_HANDSHAKE_TIMEOUT_MILLIS = 10_000;

	private final Supplier<Connection> connectionSupplier;
	private final String requiredUser;
	private final String requiredPassword;
	private final SSLContext sslContext;
	private final boolean allowPlaintext;
	private final boolean pgCatalog;
	private final PgQueryControl control;
	private final long serverTimeoutMillis;

	private Connection connection;
	private String user;
	private String database;
	private Map<String, String> startupParams = Map.of();
	private PgStatementTimeout statementTimeout;
	private PgSearchPath searchPath;
	private final List<PgSetting<?>> settings = new ArrayList<>();
	private final int processId;
	private final int secretKey;
	private boolean authenticated = false;
	private boolean closed = false;

	/**
	 * Creates a handler that uses the given connection supplier.
	 *
	 * @param connectionSupplier Supplies JDBC connections for query execution
	 * @param requiredPassword Password required for authentication, or null for trust auth
	 */
	public PgProtocolHandler(Supplier<Connection> connectionSupplier, String requiredPassword) {
		this(connectionSupplier, null, requiredPassword, null, true);
	}

	/**
	 * Creates a handler that may offer TLS. The channel's decoder must be created with
	 * TLS offered when a context is given.
	 *
	 * @param connectionSupplier Supplies JDBC connections for query execution
	 * @param requiredPassword Password required for authentication, or null for trust auth
	 * @param sslContext Context presenting the server's TLS identity, or null not to offer TLS
	 * @param allowPlaintext True to admit clients that do not request TLS when it is offered
	 */
	public PgProtocolHandler(Supplier<Connection> connectionSupplier, String requiredPassword,
			SSLContext sslContext, boolean allowPlaintext) {
		this(connectionSupplier, null, requiredPassword, sslContext, allowPlaintext);
	}

	/**
	 * Creates a handler with optional username/password authentication and TLS.
	 * The channel's decoder must be created with TLS offered when a context is given.
	 *
	 * @param connectionSupplier Supplies JDBC connections for query execution
	 * @param requiredUser Username required for authentication, or null/empty to accept any username
	 * @param requiredPassword Password required for authentication, or null/empty for trust auth
	 * @param sslContext Context presenting the server's TLS identity, or null not to offer TLS
	 * @param allowPlaintext True to admit clients that do not request TLS when it is offered
	 */
	public PgProtocolHandler(Supplier<Connection> connectionSupplier, String requiredUser, String requiredPassword,
			SSLContext sslContext, boolean allowPlaintext) {
		this(connectionSupplier, requiredUser, requiredPassword, sslContext, allowPlaintext, true, new PgQueryControl(null), 0);
	}

	/**
	 * Creates a handler for a server, whose statements can be stopped.
	 *
	 * @param control Shared with whatever stops them
	 * @param timeoutMillis Time a statement may take unless its client sets another, or 0 for no limit
	 */
	PgProtocolHandler(Supplier<Connection> connectionSupplier, String requiredUser, String requiredPassword,
			SSLContext sslContext, boolean allowPlaintext, boolean pgCatalog, PgQueryControl control, long timeoutMillis) {
		this.control = control;
		this.serverTimeoutMillis = timeoutMillis;
		this.pgCatalog = pgCatalog;
		this.connectionSupplier = connectionSupplier;
		this.requiredUser = (requiredUser == null || requiredUser.isEmpty()) ? null : requiredUser;
		this.requiredPassword = requiredPassword;
		this.sslContext = sslContext;
		this.allowPlaintext = allowPlaintext;
		this.processId = processIdCounter.incrementAndGet();
		this.secretKey = SECRET_KEYS.nextInt();
	}

	int processId() { return processId; }

	int secretKey() { return secretKey; }

	/**
	 * Set by an error in the extended query protocol. Like PostgreSQL, the handler then
	 * discards every message until Sync, so no later message of a failed batch executes.
	 */
	private boolean discardUntilSync = false;

	/**
	 * The transaction status every ReadyForQuery reports: idle, in a transaction block, or
	 * in a block an error has failed, where statements are refused until the block ends.
	 */
	private byte transactionStatus = ReadyForQuery.IDLE;

	@Override
	public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
		if (closed) return; // sent before the client saw the connection close
		if (discardUntilSync && isDiscardable(msg)) {
			log.debug("Discarding {} until Sync after an error", msg.getClass().getSimpleName());
			return;
		}
		if (msg instanceof PgMessageDecoder.SSLRequest) {
			handleSSLRequest(ctx);
		} else if (msg instanceof PgMessageDecoder.GSSENCRequest) {
			// GSSAPI encryption is not offered; the client continues with SSLRequest or startup
			writeByte(ctx, 'N');
		} else if (msg instanceof PgMessageDecoder.StartupMessage startup) {
			handleStartup(ctx, startup);
		} else if (msg instanceof PgMessageDecoder.PasswordMessage pwd) {
			handlePassword(ctx, pwd);
		} else if (msg instanceof PgMessageDecoder.Query query) {
			handleQuery(ctx, query);
		} else if (msg instanceof PgMessageDecoder.Terminate) {
			handleTerminate(ctx);
		} else if (msg instanceof PgMessageDecoder.Sync) {
			handleSync(ctx);
		} else if (msg instanceof PgMessageDecoder.Parse parse) {
			handleParse(ctx, parse);
		} else if (msg instanceof PgMessageDecoder.Bind bind) {
			handleBind(ctx, bind);
		} else if (msg instanceof PgMessageDecoder.Describe describe) {
			handleDescribe(ctx, describe);
		} else if (msg instanceof PgMessageDecoder.Execute execute) {
			handleExecute(ctx, execute);
		} else if (msg instanceof PgMessageDecoder.Close close) {
			handleClose(ctx, close);
		} else if (msg instanceof PgMessageDecoder.Flush) {
			ctx.flush();
		} else if (msg instanceof PgMessageDecoder.CancelRequest) {
			// The client waits for this connection to close, which is the only answer
			close(ctx);
		} else {
			log.warn("Unhandled message: {}", msg.getClass().getSimpleName());
		}
	}

	private void handleSSLRequest(ChannelHandlerContext ctx) {
		if (sslContext == null || isTLS(ctx)) {
			// TLS not offered, or already started
			writeByte(ctx, 'N');
			return;
		}
		// 'S' leaves in plaintext; everything the client sends next passes through TLS first
		writeByte(ctx, 'S');
		SslHandler tls = new SslHandler(TLS.serverEngine(sslContext));
		tls.setHandshakeTimeoutMillis(TLS_HANDSHAKE_TIMEOUT_MILLIS);
		ctx.pipeline().addFirst(tls);
	}

	private static boolean isTLS(ChannelHandlerContext ctx) {
		return ctx.pipeline().get(SslHandler.class) != null;
	}

	private static void writeByte(ChannelHandlerContext ctx, char response) {
		ByteBuf buf = ctx.alloc().buffer(1);
		buf.writeByte(response);
		ctx.writeAndFlush(buf);
	}

	private void handleStartup(ChannelHandlerContext ctx, PgMessageDecoder.StartupMessage startup) {
		log.debug("Startup: version={}.{}, params={}", startup.majorVersion(), startup.minorVersion(), startup.params());

		if (sslContext != null && !allowPlaintext && !isTLS(ctx)) {
			// As PostgreSQL's hostssl: a client that did not request TLS is refused
			write(ctx, ErrorResponse.builder()
				.severity("FATAL")
				.code("28000")
				.message("connection requires TLS")
				.build());
			ctx.flush();
			close(ctx);
			return;
		}

		this.user = startup.params().get("user");
		this.database = startup.params().get("database");
		this.startupParams = startup.params();

		if (requiredPassword != null && !requiredPassword.isEmpty()) {
			// Request password authentication (always ask before rejecting a wrong user)
			write(ctx, AuthenticationCleartextPassword.INSTANCE);
			ctx.flush();
		} else if (requiredUser != null && !constantTimeEquals(requiredUser, this.user)) {
			write(ctx, ErrorResponse.authenticationFailed(user));
			ctx.flush();
			close(ctx);
		} else {
			// Trust authentication
			completeAuthentication(ctx);
		}
	}

	private void handlePassword(ChannelHandlerContext ctx, PgMessageDecoder.PasswordMessage pwd) {
		if (authenticated) {
			refuse(ctx, "08P01", "unexpected password message");
			return;
		}
		boolean passwordMatches = constantTimeEquals(requiredPassword, pwd.password());
		boolean userMatches = (requiredUser == null) || constantTimeEquals(requiredUser, this.user);
		if (passwordMatches && userMatches) {
			completeAuthentication(ctx);
		} else {
			write(ctx, ErrorResponse.authenticationFailed(user));
			ctx.flush();
			close(ctx);
		}
	}

	/** Compares two credential strings in constant time over their UTF-8 encodings. */
	static boolean constantTimeEquals(String expected, String actual) {
		if (expected == null || actual == null) return false;
		return MessageDigest.isEqual(
			expected.getBytes(StandardCharsets.UTF_8),
			actual.getBytes(StandardCharsets.UTF_8));
	}

	/** Formats a string as a single-quoted SQL string literal, doubling any embedded quotes. */
	static String sqlStringLiteral(String value) {
		String s = (value == null) ? "" : value;
		return "'" + s.replace("'", "''") + "'";
	}

	private void completeAuthentication(ChannelHandlerContext ctx) {
		authenticated = true;

		// Get a connection
		try {
			connection = connectionSupplier.get();
			statementTimeout = new PgStatementTimeout(startupParams.get("statement_timeout"), serverTimeoutMillis);
			settings.add(statementTimeout);
			if (connection != null && connection.isWrapperFor(ConvexConnection.class)) {
				if (pgCatalog) PgCatalogSchema.install(connection, database);
				searchPath = new PgSearchPath(connection, user, startupParams.get("search_path"));
				settings.add(searchPath);
				connection.unwrap(ConvexConnection.class).setCancelFlag(control.flag());
			}
		} catch (Exception e) {
			log.error("Failed to get connection", e);
			write(ctx, ErrorResponse.fromException(e));
			ctx.flush();
			close(ctx);
			return;
		}

		// Send authentication OK
		write(ctx, AuthenticationOk.INSTANCE);

		// Send parameter status messages
		write(ctx, ParameterStatus.serverVersion("15.0 (Convex)"));
		write(ctx, ParameterStatus.clientEncoding("UTF8"));
		write(ctx, ParameterStatus.serverEncoding("UTF8"));
		write(ctx, ParameterStatus.dateStyle("ISO, MDY"));
		write(ctx, ParameterStatus.timeZone("UTC"));
		write(ctx, ParameterStatus.integerDatetimes(true));
		write(ctx, new ParameterStatus("standard_conforming_strings", "on"));

		// Send backend key data
		write(ctx, new BackendKeyData(processId, secretKey));

		// Ready for query
		write(ctx, ReadyForQuery.IDLE_INSTANCE);
		ctx.flush();
	}

	private void handleQuery(ChannelHandlerContext ctx, PgMessageDecoder.Query query) {
		if (!authenticated) {
			refuse(ctx, "28000", "not authenticated");
			return;
		}

		String fullSql = query.sql().trim();
		log.debug("Query: {}", fullSql);

		if (fullSql.isEmpty()) {
			write(ctx, new EmptyQueryResponse());
			sendReadyForQuery(ctx);
			return;
		}

		for (String sql : PgSqlScanner.split(fullSql)) {
			try {
				if (!sessionCommand(ctx, sql, true)) {
					stoppable(ctx, () -> {
						executeQuery(ctx, sql);
						return null;
					});
				}
			} catch (SQLException e) {
				reportQueryFailure(e);
				writeError(ctx, ErrorResponse.fromException(e));
				// Stop processing on error
				break;
			} catch (RuntimeException e) {
				// Runtime exceptions from Calcite (type coercion, etc.) are query errors
				log.warn("Query execution error: {}", e.getMessage(), e);
				writeError(ctx, ErrorResponse.fromException(e));
				break;
			} catch (Exception e) {
				log.error("Unexpected error", e);
				writeError(ctx, ErrorResponse.fromException(e));
				break;
			}
		}

		sendReadyForQuery(ctx);
	}

	/**
	 * Runs a statement that the server answers itself, without the database: transaction
	 * control, DEALLOCATE or a session setting.
	 *
	 * @param describe Whether rows are preceded by their RowDescription
	 * @return true if the statement was one of these and has completed
	 */
	private boolean sessionCommand(ChannelHandlerContext ctx, String sql, boolean describe) throws SQLException {
		if (transactionControl(ctx, sql)) return true;
		requireTransactionNotFailed();
		if (deallocate(ctx, sql)) return true;
		for (var setting : settings) {
			if (settingCommand(ctx, setting, sql, describe)) return true;
		}
		if (!SET.matcher(sql).lookingAt()) return false;
		// Other settings are accepted for compatibility, and do nothing
		write(ctx, CommandComplete.set());
		return true;
	}

	private static final Pattern SET = Pattern.compile("\\s*SET\\s", Pattern.CASE_INSENSITIVE);

	/** Runs a statement if it changes or shows the given setting. */
	private <T> boolean settingCommand(ChannelHandlerContext ctx, PgSetting<T> setting, String sql, boolean describe)
			throws SQLException {
		var command = setting.parse(sql);
		if (command == null) return false;
		if (command.shows()) {
			if (describe) write(ctx, setting.description());
			write(ctx, setting.row());
		} else {
			setting.set(command, transactionStatus == ReadyForQuery.IN_TRANSACTION);
		}
		write(ctx, new CommandComplete(command.tag()));
		return true;
	}

	// ========== Transaction control ==========

	/**
	 * Runs a statement if it is transaction control, on the connection's own transaction:
	 * BEGIN turns autocommit off, which forks the database, COMMIT syncs the fork and ROLLBACK
	 * discards it. COMMIT of a failed block rolls it back, as PostgreSQL does. BEGIN inside a
	 * block and COMMIT or ROLLBACK outside one change nothing.
	 *
	 * @return true if the statement was transaction control and has completed
	 * @throws SQLException with SQLSTATE 0A000 for transaction control the server does not support
	 */
	private boolean transactionControl(ChannelHandlerContext ctx, String sql) throws SQLException {
		PgTransactionControl.Kind kind = PgTransactionControl.classify(sql);
		if (kind == null) return false;
		switch (kind) {
			case BEGIN -> {
				if (transactionStatus == ReadyForQuery.IDLE) {
					connection.setAutoCommit(false);
					settings.forEach(PgSetting::begin);
					transactionStatus = ReadyForQuery.IN_TRANSACTION;
				}
				write(ctx, CommandComplete.begin());
			}
			case COMMIT -> {
				boolean failed = (transactionStatus == ReadyForQuery.FAILED_TRANSACTION);
				endTransaction(!failed);
				write(ctx, failed ? CommandComplete.rollback() : CommandComplete.commit());
			}
			case ROLLBACK -> {
				endTransaction(false);
				write(ctx, CommandComplete.rollback());
			}
		}
		return true;
	}

	/** Ends a transaction block, if one is open, and returns the connection to autocommit. */
	private void endTransaction(boolean commit) throws SQLException {
		if (transactionStatus == ReadyForQuery.IDLE) return;
		transactionStatus = ReadyForQuery.IDLE;
		closeSuspended();
		boolean committed = false;
		try {
			if (commit) {
				connection.commit();
				committed = true;
			} else connection.rollback();
		} finally {
			try {
				for (var setting : settings) setting.end(committed);
			} finally {
				connection.setAutoCommit(true);
			}
		}
	}

	/** Refuses a statement in a failed transaction block, as PostgreSQL does, until the block ends. */
	private void requireTransactionNotFailed() throws SQLException {
		if (transactionStatus == ReadyForQuery.FAILED_TRANSACTION) {
			throw new SQLException("current transaction is aborted, commands ignored until end of transaction block", "25P02");
		}
	}

	/** Reports an error; inside a transaction block it fails the block. */
	private void writeError(ChannelHandlerContext ctx, ErrorResponse error) {
		write(ctx, error);
		if (transactionStatus == ReadyForQuery.IN_TRANSACTION) transactionStatus = ReadyForQuery.FAILED_TRANSACTION;
	}

	/** Ends a simple query or a Sync, and with it the transaction of statements outside a block. */
	private void sendReadyForQuery(ChannelHandlerContext ctx) {
		control.ready();
		boolean idle = transactionStatus == ReadyForQuery.IDLE;
		if (idle) closeSuspended();
		write(ctx, idle ? ReadyForQuery.IDLE_INSTANCE : new ReadyForQuery(transactionStatus));
		ctx.flush();
	}

	/** Work on the database for one statement. */
	private interface Work<T> { T run() throws SQLException; }

	/**
	 * Runs work that stops if its time runs out, or if its client cancels it or disconnects.
	 * Everything that can take long on the database runs here, except ending a transaction.
	 *
	 * @throws SQLException with SQLSTATE 57014 if the work was stopped
	 */
	private <T> T stoppable(ChannelHandlerContext ctx, Work<T> work) throws SQLException {
		try {
			control.begin(statementTimeout.current(), ctx.channel().eventLoop());
			return work.run();
		} catch (SQLException | RuntimeException e) {
			// However the work failed, a client that stopped it is told so
			SQLException stopped = control.stopped(e);
			if (stopped != null) throw stopped;
			throw e;
		} finally {
			control.end();
		}
	}

	private void executeQuery(ChannelHandlerContext ctx, String sql) throws SQLException {
		executeQuery(ctx, sql, true);
	}

	/**
	 * @param describeRows Whether a result set is preceded by its RowDescription. True for
	 *        the simple query protocol. False for Execute in the extended protocol, which
	 *        never sends one: there the client asks for it with Describe.
	 */
	private void executeQuery(ChannelHandlerContext ctx, String sql, boolean describeRows) throws SQLException {
		executeQuery(ctx, sql, describeRows, null);
	}

	/**
	 * As {@link #executeQuery(ChannelHandlerContext, String, boolean)}, sending the rows in
	 * the formats the client asked for in Bind, or in text for null.
	 */
	private void executeQuery(ChannelHandlerContext ctx, String sql, boolean describeRows, short[] resultFormats) throws SQLException {
		sql = rewriteQuery(sql);

		try (Statement stmt = connection.createStatement()) {
			boolean hasResultSet = stmt.execute(sql);

			if (hasResultSet) {
				try (ResultSet rs = stmt.getResultSet()) {
					if (describeRows) write(ctx, RowDescription.fromMetaData(rs.getMetaData()));
					sendRows(ctx, rs, resultFormats, 0);
				}
			} else {
				int updateCount = stmt.getUpdateCount();
				String upperSql = sql.toUpperCase().trim();

				if (upperSql.startsWith("INSERT")) {
					write(ctx, CommandComplete.insert(updateCount));
				} else if (upperSql.startsWith("UPDATE")) {
					write(ctx, CommandComplete.update(updateCount));
				} else if (upperSql.startsWith("DELETE")) {
					write(ctx, CommandComplete.delete(updateCount));
				} else if (upperSql.startsWith("CREATE")) {
					write(ctx, CommandComplete.createTable());
				} else if (upperSql.startsWith("DROP")) {
					write(ctx, CommandComplete.dropTable());
				} else {
					write(ctx, new CommandComplete("OK"));
				}
			}
		}
	}

	/** Adapt PostgreSQL session expressions and optional catalogue syntax before Calcite parses the query. */
	private String rewriteQuery(String sql) {
		sql = sql.trim();
		if (pgCatalog && PgSqlScanner.code(sql).toLowerCase(java.util.Locale.ROOT).contains("pg_catalog")) {
			sql = PgCatalogSql.translate(sql);
		}
		sql = PgSqlScanner.replaceCode(sql, CURRENT_SCHEMA, "CURRENT_SCHEMA");
		sql = PgSqlScanner.replaceCode(sql, CURRENT_DATABASE, sqlStringLiteral(database));
		sql = PgSqlScanner.replaceCode(sql, USER_NAME, "'convex'");
		sql = PgSqlScanner.replaceCode(sql, VERSION, "'PostgreSQL 15.0 (Convex SQL)'");
		sql = PgSqlScanner.replaceCode(sql, BACKEND_PID, String.valueOf(processId));
		return stripCasts(sql);
	}

	/**
	 * Strips the supported PostgreSQL ::type casts. Matches whole type names
	 * only, so ::int does not consume the prefix of ::int4 or ::interval.
	 */
	static String stripCasts(String sql) {
		return PgSqlScanner.replaceCode(sql, CAST, "");
	}

	/**
	 * Sends the next rows of a result, each value in the format the client asked for in Bind:
	 * text, or binary encoded as the type the RowDescription announces for the column. Then
	 * reports the end of the result, or that the limit came first. As in PostgreSQL, a limit
	 * reached with the last row comes first. Waits when the client is slow to read the rows.
	 *
	 * @param resultFormats Bind's result format codes, or null for text
	 * @param maxRows The most rows to send, or 0 for all
	 * @return true if the result has ended
	 */
	private boolean sendRows(ChannelHandlerContext ctx, ResultSet rs, short[] resultFormats, int maxRows) throws SQLException {
		ResultSetMetaData meta = rs.getMetaData();
		long rowCount = 0;
		ByteBuf batch = ctx.alloc().buffer();
		try {
			while (maxRows <= 0 || rowCount < maxRows) {
				boolean ended = !rs.next();
				control.check(); // before the end too, as rows can end early when stopped
				if (ended) {
					CommandComplete.select(rowCount).write(batch);
					return true;
				}
				DataRow.fromResultSet(rs, meta, resultFormats).write(batch);
				rowCount++;
				if (batch.readableBytes() >= ROW_BATCH_BYTES) {
					ctx.writeAndFlush(batch);
					batch = ctx.alloc().buffer();
					control.awaitClient(ctx.channel());
				}
			}
			PortalSuspended.INSTANCE.write(batch);
			return false;
		} finally {
			ctx.write(batch);
		}
	}

	// ========== Extended Query Protocol ==========

	/**
	 * Prepared statement info - stores the query and parameter types.
	 */
	private record PreparedStmt(String name, String query, int[] paramTypes) {}

	/**
	 * Portal info - a bound prepared statement ready for execution.
	 */
	private record Portal(PreparedStmt stmt, byte[][] paramValues, short[] paramFormats, short[] resultFormats) {}

	// Statements are named prepared statements (Parse creates these)
	private final Map<String, PreparedStmt> statements = new java.util.HashMap<>();
	// Portals are bound statements ready to execute (Bind creates these)
	private final Map<String, Portal> portals = new java.util.HashMap<>();
	// The JDBC statement prepared for each statement above, made on its first Execute and
	// reused for every later one: binding new values and executing again skips parsing and
	// planning. By identity: a statement parsed again under the same name is a new one.
	private record Kept(PreparedStatement statement, List<String> path) {}
	private final Map<PreparedStmt, Kept> jdbcStatements = new java.util.IdentityHashMap<>();

	/**
	 * The rest of a portal's rows, after an Execute that reached its limit. It owns the JDBC
	 * statement, which can have only one open result: meanwhile another portal of the same
	 * client statement prepares its own.
	 */
	private record Suspended(ResultSet rows, PreparedStmt stmt, Kept kept) {}

	// By portal name. As in PostgreSQL, these portals last until their transaction ends.
	private final Map<String, Suspended> suspended = new java.util.HashMap<>();

	/** Closes a portal's remaining rows, if it has any, and keeps their JDBC statement if it can be reused. */
	private void closeRows(String portalName) {
		Suspended rest = suspended.remove(portalName);
		if (rest == null) return;
		PreparedStmt stmt = rest.stmt();
		boolean reusable = statements.get(stmt.name()) == stmt && !jdbcStatements.containsKey(stmt);
		try {
			if (reusable) {
				jdbcStatements.put(stmt, rest.kept()); // first, so it is closed with the rest if this fails
				rest.rows().close();
			} else {
				rest.kept().statement().close(); // closes its rows
			}
		} catch (SQLException e) {
			log.warn("Error closing the rows of a portal", e);
		}
	}

	/** Drops every portal with rows left, at the end of their transaction. */
	private void closeSuspended() {
		for (String name : List.copyOf(suspended.keySet())) {
			portals.remove(name);
			closeRows(name);
		}
	}

	private List<String> currentPath() { return searchPath == null ? null : searchPath.current(); }

	private void handleParse(ChannelHandlerContext ctx, PgMessageDecoder.Parse parse) {
		if (!authenticated) {
			refuse(ctx, "28000", "not authenticated");
			return;
		}

		try {
			String name = parse.name();
			String query = parse.query();
			log.debug("Parse: name='{}', query='{}'", name, query);

			// Store the prepared statement, closing an existing one with the same name (PostgreSQL behavior)
			closeJdbcStatement(statements.put(name, new PreparedStmt(name, query, parse.paramTypes())));

			write(ctx, ParseComplete.INSTANCE);
		} catch (Exception e) {
			reportQueryFailure(e);
			writeExtendedError(ctx, ErrorResponse.fromException(e));
		}
	}

	private void handleBind(ChannelHandlerContext ctx, PgMessageDecoder.Bind bind) {
		if (!authenticated) {
			refuse(ctx, "28000", "not authenticated");
			return;
		}

		try {
			String portalName = bind.portal();
			String stmtName = bind.statement();
			log.debug("Bind: portal='{}', statement='{}', params={}", portalName, stmtName, bind.paramValues().length);

			// Find the prepared statement
			PreparedStmt stmt = statements.get(stmtName);
			if (stmt == null) {
				writeExtendedError(ctx, ErrorResponse.builder()
					.severity("ERROR")
					.code("26000") // invalid_sql_statement_name
					.message("prepared statement \"" + stmtName + "\" does not exist")
					.build());
				return;
			}

			// Close existing portal with same name (PostgreSQL behavior)
			portals.remove(portalName);
			closeRows(portalName);

			// Create the portal with bound parameters
			portals.put(portalName, new Portal(stmt, bind.paramValues(), bind.paramFormats(), bind.resultFormats()));

			write(ctx, BindComplete.INSTANCE);
		} catch (Exception e) {
			reportQueryFailure(e);
			writeExtendedError(ctx, ErrorResponse.fromException(e));
		}
	}

	private void handleDescribe(ChannelHandlerContext ctx, PgMessageDecoder.Describe describe) {
		if (!authenticated) {
			refuse(ctx, "28000", "not authenticated");
			return;
		}

		log.debug("Describe: type={}, name='{}'", (char) describe.type(), describe.name());

		try {
			if (describe.type() == 'S') {
				// Describe prepared statement
				PreparedStmt stmt = statements.get(describe.name());
				if (stmt == null) {
					writeExtendedError(ctx, ErrorResponse.builder()
						.severity("ERROR")
						.code("26000")
						.message("prepared statement \"" + describe.name() + "\" does not exist")
						.build());
					return;
				}

				RowDescription rows = stoppable(ctx, () -> describeRows(stmt));
				write(ctx, new ParameterDescription(stmt.paramTypes()));
				write(ctx, (rows == null) ? NoData.INSTANCE : rows);
			} else {
				// Describe portal
				Portal portal = portals.get(describe.name());
				if (portal == null) {
					writeExtendedError(ctx, ErrorResponse.builder()
						.severity("ERROR")
						.code("34000") // invalid_cursor_name
						.message("portal \"" + describe.name() + "\" does not exist")
						.build());
					return;
				}

				RowDescription rows = stoppable(ctx, () -> describeRows(portal.stmt()));
				write(ctx, (rows == null) ? NoData.INSTANCE : rows);
			}
		} catch (Exception e) {
			reportQueryFailure(e);
			writeExtendedError(ctx, ErrorResponse.fromException(e));
		} finally {
			if (describe.type() == 'P') closeDetachedPortalStatement(portals.get(describe.name()));
		}
	}

	private void handleExecute(ChannelHandlerContext ctx, PgMessageDecoder.Execute execute) {
		if (!authenticated) {
			refuse(ctx, "28000", "not authenticated");
			return;
		}

		String portalName = execute.portal();
		log.debug("Execute: portal='{}', maxRows={}", portalName, execute.maxRows());

		try {
			Portal portal = portals.get(portalName);
			if (portal == null) {
				writeExtendedError(ctx, ErrorResponse.builder()
					.severity("ERROR")
					.code("34000")
					.message("portal \"" + portalName + "\" does not exist")
					.build());
				return;
			}

			String query = portal.stmt().query();
			if (query == null || query.trim().isEmpty()) {
				write(ctx, new EmptyQueryResponse());
				return;
			}

			Suspended rest = suspended.get(portalName);
			if (rest == null) {
				// pgjdbc sends COMMIT, ROLLBACK and SET through the extended protocol
				if (sessionCommand(ctx, query, false)) return;
				stoppable(ctx, () -> {
					executePortal(ctx, portalName, portal, execute.maxRows());
					return null;
				});
			} else {
				requireTransactionNotFailed();
				boolean ended = stoppable(ctx, () -> sendRows(ctx, rest.rows(), portal.resultFormats(), execute.maxRows()));
				if (ended) closeRows(portalName);
			}
		} catch (ResultTypeChanged e) {
			log.debug("Execute error: {}", e.getMessage());
			// PostgreSQL's routine for this error, by which clients such as pgjdbc know to
			// prepare the statement again
			writeExtendedError(ctx, ErrorResponse.builder()
				.severity("ERROR")
				.code(e.getSQLState())
				.message(e.getMessage())
				.routine("RevalidateCachedQuery")
				.build());
		} catch (SQLException e) {
			reportQueryFailure(e);
			writeExtendedError(ctx, ErrorResponse.fromException(e));
		} catch (RuntimeException e) {
			// Runtime exceptions from Calcite (type coercion, etc.) are query errors
			log.warn("Query execution error: {}", e.getMessage(), e);
			writeExtendedError(ctx, ErrorResponse.fromException(e));
		} catch (Exception e) {
			log.error("Unexpected error during execute", e);
			writeExtendedError(ctx, ErrorResponse.fromException(e));
		} finally {
			closeDetachedPortalStatement(portals.get(portalName));
		}
	}

	/** A portal may outlive its named statement, but cannot keep an unreachable JDBC cache entry. */
	private void closeDetachedPortalStatement(Portal portal) {
		if (portal != null && statements.get(portal.stmt().name()) != portal.stmt()) {
			closeJdbcStatement(portal.stmt());
		}
	}

	/**
	 * Executes a portal's statement with its bound parameters, sending at most the given
	 * number of rows, or all for 0. If rows may remain, the portal is left suspended.
	 */
	private void executePortal(ChannelHandlerContext ctx, String portalName, Portal portal, int maxRows) throws SQLException {
		PreparedStmt stmt = portal.stmt();
		byte[][] paramValues = portal.paramValues();
		short[] paramFormats = portal.paramFormats();
		short[] resultFormats = portal.resultFormats();
		String sql = rewriteQuery(stmt.query());
		String jdbcSql = jdbcSql(sql);

		// A described portal must keep its result type even if it has no parameters, and one
		// with a row limit needs a statement that can stay open.
		if ((paramValues == null || paramValues.length == 0) && !jdbcStatements.containsKey(stmt)
				&& (maxRows <= 0 || !returnsRows(jdbcSql))) {
			executeQuery(ctx, stmt.query(), false, resultFormats);
			return;
		}

		int[] paramTypes = stmt.paramTypes();
		boolean kept = jdbcStatements.containsKey(stmt);
		PreparedStatement pstmt = keptStatement(stmt, jdbcSql);
		boolean hasResultSet;
		try {
			hasResultSet = bindAndExecute(pstmt, paramValues, paramFormats, paramTypes);
		} catch (SQLException | RuntimeException e) {
			// A table the kept statement uses has changed since it was prepared
			if (!kept || !isStalePlan(e)) throw e;
			pstmt = prepareAgain(stmt, pstmt, jdbcSql);
			hasResultSet = bindAndExecute(pstmt, paramValues, paramFormats, paramTypes);
		}
		if (hasResultSet) {
			ResultSet rs = pstmt.getResultSet();
			boolean open = false;
			try {
				open = !sendRows(ctx, rs, resultFormats, maxRows);
				if (open) suspended.put(portalName, new Suspended(rs, stmt, jdbcStatements.remove(stmt)));
			} finally {
				if (!open) rs.close();
			}
		} else {
			int updateCount = pstmt.getUpdateCount();
			String upperSql = sql.toUpperCase().trim();
			if (upperSql.startsWith("INSERT")) {
				write(ctx, CommandComplete.insert(updateCount));
			} else if (upperSql.startsWith("UPDATE")) {
				write(ctx, CommandComplete.update(updateCount));
			} else if (upperSql.startsWith("DELETE")) {
				write(ctx, CommandComplete.delete(updateCount));
			} else {
				write(ctx, new CommandComplete("OK"));
			}
		}
	}

	/** Binds the parameters of one execution to a statement, replacing those of the last, and executes it. */
	private static boolean bindAndExecute(PreparedStatement pstmt, byte[][] paramValues, short[] paramFormats, int[] paramTypes) throws SQLException {
		pstmt.clearParameters();
		ParameterMetaData inferred = null;
		for (int i = 0; paramValues != null && i < paramValues.length; i++) {
			byte[] value = paramValues[i];
			if (value == null) {
				pstmt.setNull(i + 1, java.sql.Types.NULL);
			} else {
				int oid = (paramTypes != null && i < paramTypes.length) ? paramTypes[i] : 0;

				if (!PgMessageDecoder.Bind.binary(paramFormats, i)) {
					// Text format - parse by the declared type, or the type the query implies
					if (oid == 0 || oid == PgType.UNKNOWN) {
						if (inferred == null) inferred = pstmt.getParameterMetaData();
						oid = inferredType(inferred, i + 1);
					}
					String strValue = new String(value, java.nio.charset.StandardCharsets.UTF_8);
					bindTextParameter(pstmt, i + 1, strValue, oid);
				} else {
					// Binary format - decode by the type the client declared in Parse
					bindBinaryParameter(pstmt, i + 1, value, oid);
				}
			}
		}
		return pstmt.execute();
	}

	/**
	 * Prepares a kept statement again after a table it uses changed (CAD039). Like PostgreSQL,
	 * the new JDBC statement replaces the old one only if it returns rows of the same
	 * description, since the client may decode rows by the old one. Otherwise the old one
	 * stays, so every execution fails with 0A000 until the client parses the statement again.
	 */
	private PreparedStatement prepareAgain(PreparedStmt stmt, PreparedStatement old, String jdbcSql) throws SQLException {
		PreparedStatement fresh = connection.prepareStatement(jdbcSql);
		if (!java.util.Objects.equals(describe(old), describe(fresh))) {
			fresh.close();
			throw new ResultTypeChanged();
		}
		jdbcStatements.put(stmt, new Kept(fresh, currentPath()));
		old.close();
		return fresh;
	}

	/** The RowDescription of a statement's rows, or null if it returns none. */
	private static RowDescription describe(PreparedStatement pstmt) throws SQLException {
		ResultSetMetaData meta = pstmt.getMetaData();
		return (meta == null) ? null : RowDescription.fromMetaData(meta);
	}

	/**
	 * Whether a statement returns rows: a query or EXPLAIN, by the kind Calcite's parser gives
	 * it. A prepared statement's metadata cannot say, since for DML it is Calcite's update
	 * count column. A statement that does not parse is taken to return rows, so preparing it
	 * reports the error.
	 */
	static boolean returnsRows(String jdbcSql) {
		try {
			org.apache.calcite.sql.SqlNode node = org.apache.calcite.sql.parser.SqlParser.create(jdbcSql,
				org.apache.calcite.sql.parser.SqlParser.config()
					.withParserFactory(convex.db.calcite.ConvexDdlExecutor.PARSER_FACTORY)).parseStmt();
			return node.isA(org.apache.calcite.sql.SqlKind.QUERY) || node.getKind() == org.apache.calcite.sql.SqlKind.EXPLAIN;
		} catch (org.apache.calcite.sql.parser.SqlParseException e) {
			return true;
		}
	}

	/**
	 * The RowDescription of a client's prepared statement, from the metadata of its kept JDBC
	 * statement, which preparing yields without executing anything. Null if the statement
	 * returns no rows.
	 */
	private RowDescription describeRows(PreparedStmt stmt) throws SQLException {
		if (PgTransactionControl.classify(stmt.query()) != null || deallocateTarget(stmt.query()) != null) return null;
		for (var setting : settings) {
			var command = setting.parse(stmt.query());
			if (command != null) return command.shows() ? setting.description() : null;
		}
		if (SET.matcher(stmt.query()).lookingAt()) return null;
		String sql = rewriteQuery(stmt.query());
		String jdbcSql = jdbcSql(sql);
		if (!returnsRows(jdbcSql)) return null;
		return describe(keptStatement(stmt, jdbcSql));
	}

	/** The JDBC statement kept for a client's prepared statement, prepared on first use. */
	private PreparedStatement keptStatement(PreparedStmt stmt, String jdbcSql) throws SQLException {
		var kept = jdbcStatements.get(stmt);
		if (kept == null) {
			kept = new Kept(connection.prepareStatement(jdbcSql), currentPath());
			jdbcStatements.put(stmt, kept);
		} else if (!Objects.equals(kept.path(), currentPath())) {
			// A different table can have the same name but a different row description.
			return prepareAgain(stmt, kept.statement(), jdbcSql);
		}
		return kept.statement();
	}

	/** A query with PostgreSQL's numbered parameters as JDBC's. */
	private static String jdbcSql(String sql) {
		return PgSqlScanner.replaceCode(sql, PARAMETER, "?");
	}

	private static boolean isStalePlan(Throwable e) {
		for (Throwable c = e; c != null; c = (c.getCause() == c) ? null : c.getCause()) {
			if (c instanceof StalePlanException) return true;
		}
		return false;
	}

	/** A kept statement, prepared again after its table changed, returns rows of another description. */
	private static final class ResultTypeChanged extends SQLException {
		private static final long serialVersionUID = 1L;

		ResultTypeChanged() {
			super("cached plan must not change result type", "0A000");
		}
	}

	/**
	 * Binds a parameter that arrived in binary format, decoding it by the type OID the
	 * client declared for it in the Parse message.
	 *
	 * <p>The PostgreSQL JDBC driver sends numbers in binary format: setLong arrives as
	 * the 8 bytes of an int8, not as the digits of the number. Binding those bytes as
	 * they are hands Calcite a byte string where it expects a number, and the statement
	 * fails. Types without a binary form in {@link PgBinaryCodec}, and parameters the
	 * client declared no type for, are bound as bytes as before.
	 */
	static void bindBinaryParameter(PreparedStatement pstmt, int index, byte[] value, int oid) throws SQLException {
		Object decoded = PgBinaryCodec.decode(value, oid);
		if (decoded instanceof Long l) pstmt.setLong(index, l);
		else if (decoded instanceof Double d) pstmt.setDouble(index, d);
		else if (decoded instanceof Boolean b) pstmt.setBoolean(index, b);
		else if (decoded instanceof java.math.BigDecimal n) pstmt.setBigDecimal(index, n);
		else if (decoded instanceof String s) pstmt.setString(index, s);
		else if (decoded instanceof Timestamp t) pstmt.setTimestamp(index, t);
		else if (decoded instanceof byte[] b) pstmt.setBytes(index, b);
		else pstmt.setBytes(index, value);
	}


	/**
	 * Binds a parameter that arrived in text format, parsing it as the given type the way
	 * PostgreSQL's input functions do: invalid input is 22P02 and out-of-range input 22003.
	 * Text that compares as a string is bound as one, and so are types without a parser
	 * here, as for binary format.
	 */
	static void bindTextParameter(PreparedStatement pstmt, int index, String value, int oid) throws SQLException {
		switch (oid) {
			case PgType.INT2 -> pstmt.setLong(index, parseInteger(value, Short.MIN_VALUE, Short.MAX_VALUE, "smallint"));
			case PgType.INT4 -> pstmt.setLong(index, parseInteger(value, Integer.MIN_VALUE, Integer.MAX_VALUE, "integer"));
			case PgType.INT8 -> pstmt.setLong(index, parseInteger(value, Long.MIN_VALUE, Long.MAX_VALUE, "bigint"));
			case PgType.OID -> pstmt.setLong(index, parseInteger(value, 0L, 0xffffffffL, "oid"));
			case PgType.FLOAT4 -> pstmt.setDouble(index, parseFloat(value, true));
			case PgType.FLOAT8 -> pstmt.setDouble(index, parseFloat(value, false));
			case PgType.NUMERIC -> pstmt.setBigDecimal(index, parseNumeric(value));
			case PgType.BOOL -> pstmt.setBoolean(index, parseBoolean(value));
			default -> pstmt.setString(index, value);
		}
	}

	/** The type the query implies for an undeclared parameter, as PostgreSQL infers it. */
	private static int inferredType(ParameterMetaData metaData, int index) throws SQLException {
		return switch (metaData.getParameterType(index)) {
			case java.sql.Types.TINYINT, java.sql.Types.SMALLINT -> PgType.INT2;
			case java.sql.Types.INTEGER -> PgType.INT4;
			case java.sql.Types.BIGINT -> PgType.INT8;
			case java.sql.Types.REAL -> PgType.FLOAT4;
			case java.sql.Types.FLOAT, java.sql.Types.DOUBLE -> PgType.FLOAT8;
			case java.sql.Types.DECIMAL, java.sql.Types.NUMERIC -> PgType.NUMERIC;
			case java.sql.Types.BOOLEAN -> PgType.BOOL;
			default -> PgType.UNKNOWN;
		};
	}

	private static final Pattern INTEGER_TEXT = Pattern.compile("[+-]?\\d+");
	private static final Pattern FLOAT_TEXT = Pattern.compile("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?");

	private static long parseInteger(String text, long min, long max, String type) throws SQLException {
		String s = text.strip();
		if (!INTEGER_TEXT.matcher(s).matches()) throw invalidInput(type, text);
		java.math.BigInteger v = new java.math.BigInteger(s);
		if (v.bitLength() > 63 || v.longValue() < min || v.longValue() > max) {
			throw new SQLException("value \"" + text + "\" is out of range for type " + type, "22003");
		}
		return v.longValue();
	}

	private static double parseFloat(String text, boolean single) throws SQLException {
		String type = single ? "real" : "double precision";
		String s = text.strip();
		switch (s.toLowerCase(java.util.Locale.ROOT)) {
			case "nan": return Double.NaN;
			case "infinity", "+infinity", "inf", "+inf": return Double.POSITIVE_INFINITY;
			case "-infinity", "-inf": return Double.NEGATIVE_INFINITY;
			default: break;
		}
		if (!FLOAT_TEXT.matcher(s).matches()) throw invalidInput(type, text);
		double v = single ? Float.parseFloat(s) : Double.parseDouble(s);
		// Overflow to infinity, or a non-zero value that underflows to zero
		boolean nonZero = s.replaceFirst("[eE].*", "").matches(".*[1-9].*");
		if (Double.isInfinite(v) || (v == 0.0 && nonZero)) {
			throw new SQLException("\"" + text + "\" is out of range for type " + type, "22003");
		}
		return v;
	}

	/** A decimal number, with an optional exponent. NaN and infinities have no exact value, so are invalid. */
	private static java.math.BigDecimal parseNumeric(String text) throws SQLException {
		String s = text.strip();
		if (!FLOAT_TEXT.matcher(s).matches()) throw invalidInput("numeric", text);
		try {
			return new java.math.BigDecimal(s);
		} catch (NumberFormatException e) {
			// The exponent is beyond the range of a BigDecimal scale
			throw new SQLException("value \"" + text + "\" is out of range for type numeric", "22003");
		}
	}

	/** PostgreSQL's boolean spellings: true, yes, on, 1 and their opposites, or unique prefixes. */
	private static boolean parseBoolean(String text) throws SQLException {
		String s = text.strip().toLowerCase(java.util.Locale.ROOT);
		if (!s.isEmpty()) {
			if ("true".startsWith(s) || "yes".startsWith(s) || s.equals("1") || (s.length() >= 2 && "on".startsWith(s))) return true;
			if ("false".startsWith(s) || "no".startsWith(s) || s.equals("0") || (s.length() >= 2 && "off".startsWith(s))) return false;
		}
		throw invalidInput("boolean", text);
	}

	private static SQLException invalidInput(String type, String text) {
		return new SQLException("invalid input syntax for type " + type + ": \"" + text + "\"", "22P02");
	}

	/**
	 * Runs {@code DEALLOCATE [PREPARE] name | ALL}, the SQL form of closing prepared
	 * statements, which clients such as PHP's PDO send. An unquoted name folds to lower
	 * case, as PostgreSQL folds identifiers; an unknown name is 26000.
	 *
	 * @return true if the statement was DEALLOCATE and has completed
	 */
	private boolean deallocate(ChannelHandlerContext ctx, String sql) throws SQLException {
		String target = deallocateTarget(sql);
		if (target == null) return false;
		if (target.isEmpty()) {
			for (PreparedStmt stmt : statements.values()) closeJdbcStatement(stmt);
			statements.clear();
			write(ctx, new CommandComplete("DEALLOCATE ALL"));
		} else {
			PreparedStmt stmt = statements.remove(target);
			if (stmt == null) throw new SQLException("prepared statement \"" + target + "\" does not exist", "26000");
			closeJdbcStatement(stmt);
			write(ctx, new CommandComplete("DEALLOCATE"));
		}
		return true;
	}

	/**
	 * The statement name a DEALLOCATE names: empty for ALL, null if the statement is not
	 * DEALLOCATE.
	 */
	static String deallocateTarget(String sql) throws SQLException {
		String s = sql.strip();
		while (s.endsWith(";")) s = s.substring(0, s.length() - 1).strip();
		String[] words = s.split("\\s+", 3);
		if (!words[0].equalsIgnoreCase("DEALLOCATE")) return null;
		String name = (words.length > 1 && words[1].equalsIgnoreCase("PREPARE"))
			? (words.length > 2 ? words[2] : "")
			: s.substring(words[0].length()).strip();
		if (name.isEmpty()) throw new SQLException("syntax error at end of input", "42601");
		if (name.length() > 1 && name.startsWith("\"") && name.endsWith("\"")) {
			return name.substring(1, name.length() - 1).replace("\"\"", "\"");
		}
		if (name.equalsIgnoreCase("ALL")) return "";
		return name.toLowerCase(java.util.Locale.ROOT);
	}

	private void handleClose(ChannelHandlerContext ctx, PgMessageDecoder.Close close) {
		log.debug("Close: type={}, name='{}'", (char) close.type(), close.name());

		if (close.type() == 'S') {
			closeJdbcStatement(statements.remove(close.name()));
		} else {
			portals.remove(close.name());
			closeRows(close.name());
		}

		write(ctx, CloseComplete.INSTANCE);
	}

	/** Query rejections are returned to the client; internal failures still alert operators. */
	private static void reportQueryFailure(Exception failure) {
		if (failure instanceof SQLException sql && !isInternalFailure(sql)) {
			log.debug("Query rejected",failure);
		} else {
			log.error("Unexpected query failure",failure);
		}
	}

	static boolean isInternalFailure(SQLException failure) {
		for (Throwable cause=failure;cause!=null;cause=cause.getCause()) {
			if (cause instanceof SQLException sql && sql.getSQLState()!=null) {
				String state=sql.getSQLState();
				// PostgreSQL internal errors and the JDBC boundary's unclassified failures.
				if (state.startsWith("XX") || state.startsWith("HY")) return true;
			}
			if (cause.getCause()==cause) break;
		}
		return false;
	}

	/** Sends an error that ends the connection. */
	void refuse(ChannelHandlerContext ctx, String code, String message) {
		write(ctx, ErrorResponse.builder()
			.severity("FATAL")
			.code(code)
			.message(message)
			.build());
		ctx.flush();
		close(ctx);
	}

	private void handleSync(ChannelHandlerContext ctx) {
		discardUntilSync = false;
		sendReadyForQuery(ctx);
	}

	/** Reports an error from an extended query message, discarding messages until Sync. */
	private void writeExtendedError(ChannelHandlerContext ctx, ErrorResponse error) {
		writeError(ctx, error);
		discardUntilSync = true;
	}

	private static boolean isDiscardable(Object msg) {
		return msg instanceof PgMessageDecoder.Parse || msg instanceof PgMessageDecoder.Bind
			|| msg instanceof PgMessageDecoder.Describe || msg instanceof PgMessageDecoder.Execute
			|| msg instanceof PgMessageDecoder.Close || msg instanceof PgMessageDecoder.Flush
			|| msg instanceof PgMessageDecoder.Query;
	}

	private void handleTerminate(ChannelHandlerContext ctx) {
		log.debug("Client terminated connection");
		closeConnectionAndChannel(ctx);
	}

	/** Closes the connection and then the channel, which closes even if the connection fails to. */
	private void closeConnectionAndChannel(ChannelHandlerContext ctx) {
		Cleanup cleanup = new Cleanup();
		cleanup.run(this::closeConnection);
		cleanup.run(() -> close(ctx));
		cleanup.finish();
	}

	/** Closes the channel. Later messages from the client are ignored. */
	private void close(ChannelHandlerContext ctx) {
		closed = true;
		ctx.close();
	}

	private void write(ChannelHandlerContext ctx, PgMessage msg) {
		ByteBuf buf = ctx.alloc().buffer();
		msg.write(buf);
		ctx.write(buf);
	}

	/** Closes the JDBC statement prepared for a statement that is closed or replaced, if there is one. */
	private void closeJdbcStatement(PreparedStmt stmt) {
		var kept = jdbcStatements.remove(stmt);
		if (kept != null) {
			try {
				kept.statement().close();
			} catch (SQLException e) {
				log.warn("Error closing prepared statement", e);
			}
		}
	}

	private void closeConnection() {
		// A statement that fails to close, by any exception, leaves the rest and the connection to close
		Cleanup cleanup = new Cleanup();
		for (String portal : List.copyOf(suspended.keySet())) cleanup.run(() -> closeRows(portal));
		for (PreparedStmt stmt : new java.util.ArrayList<>(jdbcStatements.keySet())) {
			cleanup.run(() -> closeJdbcStatement(stmt));
		}
		Connection c = connection;
		connection = null;
		if (c != null) {
			cleanup.run(() -> {
				try {
					c.close();
				} catch (SQLException e) {
					log.warn("Error closing connection", e);
				}
			});
		}
		cleanup.finish();
	}

	@Override
	public void channelInactive(ChannelHandlerContext ctx) {
		closeConnection();
	}

	@Override
	public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
		report(cause);
		closeConnectionAndChannel(ctx);
	}

	/** Logs a failure that ends a connection. */
	static void report(Throwable cause) {
		if (cause instanceof CorruptedFrameException) {
			// Invalid remote input is a rejected connection, not a server fault.
			log.debug("Rejected malformed PostgreSQL frame",cause);
		} else if (cause instanceof IOException) {
			log.debug("Lost the connection to a client",cause);
		} else {
			log.error("Protocol error",cause);
		}
	}

	/**
	 * EmptyQueryResponse - sent when an empty query string is received.
	 */
	private static class EmptyQueryResponse extends PgMessage {
		@Override
		public byte getType() {
			return EMPTY_QUERY;
		}

		@Override
		public void write(ByteBuf buf) {
			buf.writeByte(EMPTY_QUERY);
			buf.writeInt(4);
		}
	}
}
