package convex.db.psql;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import javax.net.ssl.SSLContext;

import convex.core.util.Cleanup;
import convex.core.util.Shutdown;

/**
 * PostgreSQL wire protocol server backed by Convex SQL.
 *
 * <p>This server allows PostgreSQL clients (psql, JDBC drivers, etc.) to
 * connect and execute SQL queries against a Convex database.
 *
 * <p>Usage:
 * <pre>
 * // Create and register a Convex database
 * ConvexDB cdb = ConvexDB.create(RowLWW::merge);
 * cdb.database("mydb");
 * cdb.register("mydb");
 *
 * // Start the PostgreSQL server
 * PgServer server = PgServer.builder()
 *     .port(5432)
 *     .database("mydb")
 *     .build();
 * server.start();
 *
 * // Connect with psql:
 * // psql -h localhost -p 5432 -d mydb
 * </pre>
 */
public class PgServer {

	private static final Logger log = LoggerFactory.getLogger(PgServer.class);

	/** Default bind host: local/loopback so databases are not exposed to the network by accident. */
	public static final String DEFAULT_BIND_HOST = "127.0.0.1";

	private final String bindHost;
	private final InetAddress bindAddress;
	private final boolean loopbackBind;
	private int port;
	private final String database;
	private final String username;
	private final String password;
	private final boolean allowTrustAuth;
	private final SSLContext sslContext;
	private final boolean allowPlaintext;
	private final Supplier<Connection> connectionSupplier;
	private final boolean pgCatalog;
	private final int queryThreads;
	private final int maxConnections;
	private final long statementTimeoutMillis;

	private PgQueryPool queryPool;
	private PgSessions sessions;
	private EventLoopGroup bossGroup;
	private EventLoopGroup workerGroup;
	private Channel serverChannel;
	private final AtomicBoolean running = new AtomicBoolean(false);

	private PgServer(Builder builder) {
		this.bindHost = builder.bindHost;
		InetAddress[] resolved = resolveBindAddresses(builder.bindHost);
		this.bindAddress = resolved[0];
		this.loopbackBind = allLoopback(resolved);
		this.port = builder.port;
		this.database = builder.database;
		this.username = builder.username;
		this.password = builder.password;
		this.allowTrustAuth = builder.allowTrustAuth;
		this.sslContext = builder.sslContext;
		this.allowPlaintext = builder.allowPlaintext;
		this.pgCatalog = builder.pgCatalog;
		this.queryThreads = builder.queryThreads;
		this.maxConnections = builder.maxConnections;
		this.statementTimeoutMillis = builder.statementTimeout.toMillis();

		boolean hasPassword = password != null && !password.isEmpty();
		if (!loopbackBind && !hasPassword && !allowTrustAuth) {
			throw new IllegalStateException(
				"Refusing trust authentication on non-loopback bind address '" + bindHost
				+ "': set a password, bind to a loopback address, or enable allowTrustAuth(true) explicitly");
		}

		Supplier<Connection> source = builder.connectionSupplier;
		if (source == null) {
			// Default: connect via Convex JDBC driver
			source = () -> {
				try {
					return DriverManager.getConnection("jdbc:convex:database=" + database);
				} catch (SQLException e) {
					throw new RuntimeException("Failed to connect to database: " + database, e);
				}
			};
		}
		Supplier<Connection> connections = source;
		this.connectionSupplier = builder.readOnly ? () -> {
			Connection connection = connections.get();
			try {
				connection.setReadOnly(true);
				return connection;
			} catch (SQLException | RuntimeException e) {
				try { connection.close(); } catch (SQLException close) { e.addSuppressed(close); }
				throw new RuntimeException("Cannot open read-only database connection", e);
			}
		} : source;
	}

	/**
	 * Starts the PostgreSQL server.
	 */
	public void start() throws InterruptedException {
		if (!running.compareAndSet(false, true)) {
			throw new IllegalStateException("Server is already running");
		}

		// Use daemon threads so JVM can exit cleanly when server isn't stopped explicitly
		io.netty.util.concurrent.DefaultThreadFactory bossFactory =
			new io.netty.util.concurrent.DefaultThreadFactory("pg-boss", true);
		io.netty.util.concurrent.DefaultThreadFactory workerFactory =
			new io.netty.util.concurrent.DefaultThreadFactory("pg-worker", true);
		bossGroup = new NioEventLoopGroup(1, bossFactory);
		workerGroup = new NioEventLoopGroup(0, workerFactory);
		PgQueryPool pool = queryPool = new PgQueryPool(queryThreads);
		PgSessions open = sessions = new PgSessions(maxConnections);

		try {
			ServerBootstrap b = new ServerBootstrap();
			b.group(bossGroup, workerGroup)
				.channel(NioServerSocketChannel.class)
				.childHandler(new ChannelInitializer<SocketChannel>() {
					@Override
					protected void initChannel(SocketChannel ch) {
						var control = new PgQueryControl(pool);
						var protocol = new PgProtocolHandler(connectionSupplier, username, password, sslContext,
							allowPlaintext, pgCatalog, control, statementTimeoutMillis);
						ch.pipeline().addLast(
							new PgMessageDecoder(sslContext != null),
							new PgSession(open, pool, control, protocol)
						);
					}
				})
				.option(ChannelOption.SO_BACKLOG, 128)
				.option(ChannelOption.SO_REUSEADDR, true)
				.childOption(ChannelOption.SO_KEEPALIVE, true)
				.childOption(ChannelOption.TCP_NODELAY, true)
				// Netty's default allocator on recent versions is the newer
				// "adaptive" one, whose chunk-release path can throw
				// NoClassDefFoundError: io/netty/buffer/FreeChunkEvent on
				// first use under some classloading setups (e.g. a shaded/
				// relocated jar) — a first-load failure the JVM then
				// permanently caches, silently abandoning whatever buffer
				// that worker thread was mid-write on. The practical symptom
				// is a client hanging forever on an otherwise-ordinary query,
				// with nothing but that one log line (easy to miss, often on
				// an unrelated-looking thread) to explain it.
				// PooledByteBufAllocator is the older, extremely well-tested
				// allocator used across most production Netty deployments
				// for years — pin to it explicitly rather than relying on
				// Netty's own default.
				.childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT);

			ChannelFuture f = b.bind(bindAddress, port).sync();
			serverChannel = f.channel();

			// Capture actual port (useful when binding to port 0)
			InetSocketAddress addr = (InetSocketAddress) serverChannel.localAddress();
			this.port = addr.getPort();
			String boundHost = addr.getAddress().getHostAddress();

			log.info("PostgreSQL server started on {}:{}{}", boundHost, this.port,
				sslContext == null ? "" : (allowPlaintext ? " with TLS offered" : " with TLS required"));
			if (password != null && !password.isEmpty() && (sslContext == null || allowPlaintext)) {
				log.warn("Passwords can reach this PostgreSQL server unencrypted: require TLS to protect them");
			}
			log.info("Database: {}", database);
			log.info("Connect with: psql -h {} -p {} -d {}", loopbackBind ? "localhost" : boundHost, port, database);

		} catch (Exception e) {
			running.set(false);
			shutdown();
			throw e;
		}
	}

	/**
	 * Starts the server and blocks until it's closed.
	 */
	public void startAndWait() throws InterruptedException {
		start();
		awaitClose();
	}

	/**
	 * Blocks until the started server closes, so a caller can act between the server
	 * accepting connections and waiting on it.
	 *
	 * @throws IllegalStateException if the server has not been started
	 * @throws InterruptedException if interrupted while waiting
	 */
	public void awaitClose() throws InterruptedException {
		if (serverChannel == null) throw new IllegalStateException("PgServer has not been started");
		serverChannel.closeFuture().sync();
	}

	/**
	 * Stops the server, along with any statements it is running.
	 */
	public void stop() {
		if (running.compareAndSet(true, false)) {
			log.info("Stopping PostgreSQL server...");
			shutdown();
		}
	}

	private void shutdown() {
		Channel channel = serverChannel;
		EventLoopGroup workers = workerGroup;
		EventLoopGroup boss = bossGroup;
		PgSessions open = sessions;
		PgQueryPool pool = queryPool;
		serverChannel = null;
		sessions = null;
		queryPool = null;
		workerGroup = null;
		bossGroup = null;
		// A failure closing the listening socket still leaves both thread groups to stop
		Cleanup cleanup = new Cleanup();
		if (channel != null) cleanup.run(() -> await(channel.close(), 5));
		// Sessions end first, as they need the network threads to do so
		if (open != null) cleanup.run(() -> endSessions(open, pool));
		if (workers != null) cleanup.run(() -> await(workers.shutdownGracefully(0, 2, TimeUnit.SECONDS), 3));
		if (boss != null) cleanup.run(() -> await(boss.shutdownGracefully(0, 2, TimeUnit.SECONDS), 3));
		cleanup.finish();
	}

	private static void endSessions(PgSessions sessions, PgQueryPool pool) {
		try {
			if (sessions.close(3000)) pool.close();
			// What is left still ends by itself, and then so do the pool's threads
			else log.warn("PostgreSQL server stopped before all its statements ended");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** Waits up to the given time for a shutdown step; an interrupt ends the wait and is kept. */
	private static void await(io.netty.util.concurrent.Future<?> step, long seconds) {
		try {
			step.await(seconds, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * Returns true if the server is running.
	 */
	public boolean isRunning() {
		return running.get();
	}

	/**
	 * Returns the port the server is listening on.
	 */
	public int getPort() {
		return port;
	}

	/**
	 * Returns the bind address the server is configured to listen on.
	 */
	public String getBindAddress() {
		Channel channel = serverChannel;
		if (channel != null && channel.localAddress() instanceof InetSocketAddress addr) {
			return addr.getAddress().getHostAddress();
		}
		return bindAddress.getHostAddress();
	}

	/**
	 * Resolves a bind address string, rejecting blank or unresolvable values.
	 */
	private static InetAddress[] resolveBindAddresses(String host) {
		if (host == null || host.isBlank()) {
			throw new IllegalArgumentException("Bind address must not be null or blank");
		}
		try {
			InetAddress[] addresses = InetAddress.getAllByName(host);
			if (addresses.length == 0) {
				throw new IllegalArgumentException("Bind address did not resolve: " + host);
			}
			return addresses;
		} catch (UnknownHostException e) {
			throw new IllegalArgumentException("Invalid bind address: " + host, e);
		}
	}

	private static boolean allLoopback(InetAddress[] addresses) {
		for (InetAddress address : addresses) {
			if (!address.isLoopbackAddress()) return false;
		}
		return true;
	}

	/**
	 * Returns a new builder for creating a PgServer.
	 */
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Builder for PgServer.
	 */
	public static class Builder {
		private String bindHost = DEFAULT_BIND_HOST;
		private int port = 5432;
		private String database = "convex";
		private String username = null;
		private String password = null;
		private boolean allowTrustAuth = false;
		private SSLContext sslContext = null;
		private boolean allowPlaintext = false;
		private Supplier<Connection> connectionSupplier = null;
		private boolean readOnly = false;
		private boolean pgCatalog = true;
		private int queryThreads = Runtime.getRuntime().availableProcessors();
		private int maxConnections = 1000;
		private Duration statementTimeout = Duration.ZERO;

		/**
		 * Sets the most threads that can run SQL at once. Default is the number of processors.
		 * Further queries wait their turn. One that waits for its client to read rows does not count.
		 */
		public Builder queryThreads(int threads) {
			if (threads < 1) throw new IllegalArgumentException("At least one query thread is needed: " + threads);
			queryThreads = threads;
			return this;
		}

		/**
		 * Sets the most clients that can be connected at once. Default is 1000. Further
		 * clients are refused with SQLSTATE 53300.
		 */
		public Builder maxConnections(int connections) {
			if (connections < 1) throw new IllegalArgumentException("At least one connection is needed: " + connections);
			maxConnections = connections;
			return this;
		}

		/**
		 * Sets how long a statement can take before it fails with SQLSTATE 57014, counting any
		 * wait for a query thread. Default is zero, for no limit. Clients can choose another
		 * for their own session with {@code SET statement_timeout}.
		 */
		public Builder statementTimeout(Duration timeout) {
			if (timeout.isNegative()) throw new IllegalArgumentException("Negative statement timeout: " + timeout);
			statementTimeout = timeout;
			return this;
		}

		/** Install PostgreSQL discovery views on each Convex connection. Enabled by default. */
		public Builder pgCatalog(boolean enabled) {
			pgCatalog = enabled;
			return this;
		}

		/**
		 * Sets the network interface/address to bind. Default is {@value PgServer#DEFAULT_BIND_HOST}.
		 * Binding to a non-loopback address requires a password unless {@link #allowTrustAuth(boolean)}
		 * is explicitly enabled.
		 */
		public Builder bindAddress(String host) {
			if (host == null || host.isBlank()) {
				throw new IllegalArgumentException("Bind address must not be null or blank");
			}
			this.bindHost = host;
			return this;
		}

		/**
		 * Serves queries through read-only JDBC connections. Convex JDBC rejects writes
		 * with SQLSTATE 25006; this does not prevent writes through other bindings.
		 * A custom supplier must return fresh connections that enforce read-only mode.
		 *
		 * @param readOnly Whether this server refuses SQL writes (default false)
		 * @return This builder
		 */
		public Builder readOnly(boolean readOnly) {
			this.readOnly = readOnly;
			return this;
		}

		/**
		 * Sets the port to listen on. Default is 5432.
		 */
		public Builder port(int port) {
			this.port = port;
			return this;
		}

		/**
		 * Sets the database name. Default is "convex".
		 */
		public Builder database(String database) {
			this.database = database;
			return this;
		}

		/**
		 * Sets the required username for authentication. If null or empty, any username is accepted.
		 */
		public Builder username(String username) {
			this.username = username;
			return this;
		}

		/**
		 * Sets a password for authentication. If null or empty, trust authentication is used
		 * on loopback addresses; non-loopback addresses refuse trust authentication unless
		 * {@link #allowTrustAuth(boolean)} is explicitly enabled.
		 */
		public Builder password(String password) {
			this.password = password;
			return this;
		}

		/**
		 * Explicitly allows unauthenticated trust access when binding to a non-loopback
		 * address. Default is false. Loopback addresses allow trust authentication without
		 * setting this flag.
		 */
		public Builder allowTrustAuth(boolean allow) {
			this.allowTrustAuth = allow;
			return this;
		}

		/**
		 * Offers TLS with the given context, which presents the server's identity
		 * (see {@link convex.core.crypto.TLS}). Clients that send SSLRequest are
		 * upgraded to TLS before their startup message. If null (the default), TLS
		 * is not offered and SSLRequest is declined.
		 */
		public Builder sslContext(SSLContext context) {
			this.sslContext = context;
			return this;
		}

		/**
		 * Sets whether clients that do not request TLS are admitted when TLS is
		 * offered. Default is false: they are refused, as by PostgreSQL's hostssl.
		 */
		public Builder allowPlaintext(boolean allow) {
			this.allowPlaintext = allow;
			return this;
		}

		/**
		 * Sets a custom connection supplier. If not set, connections are
		 * obtained via the Convex JDBC driver.
		 */
		public Builder connectionSupplier(Supplier<Connection> supplier) {
			this.connectionSupplier = supplier;
			return this;
		}

		/**
		 * Builds the PgServer.
		 */
		public PgServer build() {
			return new PgServer(this);
		}
	}

	/**
	 * Main entry point for running the server standalone.
	 */
	public static void main(String[] args) throws Exception {
		String bind = DEFAULT_BIND_HOST;
		int port = 5432;
		String database = "convex";
		String username = null;
		String password = null;
		boolean allowTrustAuth = false;
		Builder builder = PgServer.builder();

		// Parse command line arguments
		for (int i = 0; i < args.length; i++) {
			switch (args[i]) {
				case "-b", "--bind" -> bind = args[++i];
				case "-p", "--port" -> port = Integer.parseInt(args[++i]);
				case "-d", "--database" -> database = args[++i];
				case "-u", "--user" -> username = args[++i];
				case "--password" -> password = args[++i];
				case "--allow-trust-auth" -> allowTrustAuth = true;
				case "--query-threads" -> builder.queryThreads(Integer.parseInt(args[++i]));
				case "--max-connections" -> builder.maxConnections(Integer.parseInt(args[++i]));
				case "--statement-timeout" -> builder.statementTimeout(Duration.ofMillis(Long.parseLong(args[++i])));
				case "-h", "--help" -> {
					System.out.println("Usage: PgServer [-b address] [-p port] [-d database] [-u user] [--password pass] [--allow-trust-auth]"
						+ " [--query-threads n] [--max-connections n] [--statement-timeout ms]");
					System.out.println("  -b, --bind             Address to bind (default: " + DEFAULT_BIND_HOST + ")");
					System.out.println("  -p, --port             Port to listen on (default: 5432)");
					System.out.println("  -d, --database         Database name (default: convex)");
					System.out.println("  -u, --user             Required username (optional)");
					System.out.println("      --password         Required password (optional on loopback; required otherwise)");
					System.out.println("      --allow-trust-auth Explicitly allow unauthenticated access on non-loopback addresses");
					System.out.println("      --query-threads    Most queries to run at once (default: number of processors)");
					System.out.println("      --max-connections  Most clients connected at once (default: 1000)");
					System.out.println("      --statement-timeout Milliseconds a statement can take (default: 0, no limit)");
					return;
				}
			}
		}

		PgServer server = builder
			.bindAddress(bind)
			.port(port)
			.database(database)
			.username(username)
			.password(password)
			.allowTrustAuth(allowTrustAuth)
			.build();

		// Before the stores close, rather than concurrently as a JVM hook of its own would run
		Shutdown.addHook(Shutdown.SERVICE,server::stop);

		server.startAndWait();
	}
}
