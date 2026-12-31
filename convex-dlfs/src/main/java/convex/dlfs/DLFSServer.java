package convex.dlfs;

import java.io.Closeable;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.Objects;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.auth.did.DIDVerifier;
import convex.core.crypto.AKeyPair;
import convex.core.data.Maps;
import convex.core.util.Utils;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.fs.DLPath;
import convex.peer.auth.PeerAuth;
import convex.restapi.auth.AuthMiddleware;
import convex.restapi.handler.GracefulStop;
import convex.restapi.handler.HttpConnector;
import convex.restapi.handler.HttpMethodFilter;
import convex.restapi.handler.RequestBody;
import convex.restapi.mcp.McpServer;
import io.javalin.Javalin;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;

/**
 * WebDAV and MCP transport for locally routed DLFS drives, with an optional
 * directory event stream.
 *
 * <p>Creates a lightweight Javalin HTTP server with a {@link DLFSWebDAV}
 * handler and optional Ed25519 JWT bearer token authentication via
 * {@link AuthMiddleware}.
 *
 * <p>The supplied {@link DLFSDriveManager} determines which identities reach
 * which detached or lattice-backed drive collections. Drives appear as
 * top-level directories under {@code /dlfs/}. This server owns only its HTTP
 * lifecycle; application sync, durability and store lifecycle remain bootstrap
 * policy.</p>
 */
public class DLFSServer implements Closeable {
	/** Default bind host: DLFS is private/local unless an application explicitly exposes it. */
	public static final String DEFAULT_BIND_HOST = "127.0.0.1";
	/** Default upper bound for any HTTP request body. */
	public static final long DEFAULT_MAX_REQUEST_SIZE = 64L * 1024 * 1024;

	private static final Logger log = LoggerFactory.getLogger(DLFSServer.class);

	private final DLFSDriveManager driveManager;
	private final DLFSWebDAV webdav;
	private final McpServer mcpServer;
	private final DlfsMcpTools mcpTools;
	private final PeerAuth peerAuth;
	private String bindHost = DEFAULT_BIND_HOST;
	private long maxRequestSize = DEFAULT_MAX_REQUEST_SIZE;
	private Javalin app;
	private boolean watchEnabled;
	/** Null unless the event stream is enabled and the server is running. */
	private DLFSWatchAPI watches;
	private Consumer<Exception> failureHandler;

	/**
	 * Replaces default logging of unhandled HTTP failures with a per-server reporter.
	 * Must be configured before start. Receives the original exception on a request
	 * thread and must not throw; the request still receives HTTP 500.
	 */
	public DLFSServer onFailure(Consumer<Exception> handler) {
		if (app!=null) throw new IllegalStateException("Server already started");
		failureHandler=Objects.requireNonNull(handler);
		return this;
	}

	private DLFSServer(DLFSDriveManager driveManager, PeerAuth peerAuth) {
		this.driveManager = driveManager;
		this.peerAuth = peerAuth;
		this.webdav = new DLFSWebDAV(driveManager);
		// Configured authentication should never silently leave mutations open.
		this.webdav.setRequireAuthForWrites(peerAuth != null);
		this.mcpServer = new McpServer(Maps.of(
			"name", "dlfs-mcp",
			"title", "DLFS MCP",
			"version", Utils.getVersion()
		));
		this.mcpTools = new DlfsMcpTools(driveManager).setRequireAuthForWrites(peerAuth != null);
		mcpTools.registerAll(mcpServer);
	}

	/**
	 * Creates an unauthenticated DLFS transport over application-supplied routing.
	 *
	 * @param driveManager Local identity and drive routing policy
	 * @return New DLFSServer instance
	 */
	public static DLFSServer create(DLFSDriveManager driveManager) {
		if (driveManager==null) throw new IllegalArgumentException("Drive manager cannot be null");
		return new DLFSServer(driveManager,null);
	}

	/**
	 * Creates an authenticated DLFS transport over application-supplied routing.
	 *
	 * @param driveManager Local identity and drive routing policy
	 * @param peerAuth Authentication verifier and audience policy
	 * @return New DLFSServer instance
	 */
	public static DLFSServer createAuthenticated(DLFSDriveManager driveManager, PeerAuth peerAuth) {
		if (driveManager==null) throw new IllegalArgumentException("Drive manager cannot be null");
		if (peerAuth==null) throw new IllegalArgumentException("Authentication policy cannot be null");
		return new DLFSServer(driveManager,peerAuth);
	}

	/**
	 * Creates an authenticated DLFS transport whose audience is the supplied key.
	 *
	 * <p>The key configures HTTP authentication only. It is not implicitly used as
	 * a lattice signing key; bootstrap code may choose the same key for both roles.</p>
	 *
	 * @param driveManager Local identity and drive routing policy
	 * @param audienceKey Key defining the accepted authentication audience
	 * @return New DLFSServer instance
	 */
	public static DLFSServer createWithAudience(DLFSDriveManager driveManager,
			AKeyPair audienceKey) {
		if (audienceKey==null) throw new IllegalArgumentException("Authentication audience key cannot be null");
		return createAuthenticated(driveManager,PeerAuth.createWithDIDAudience(audienceKey));
	}

	/**
	 * Creates an explicitly process-local server for tests and demonstrations.
	 *
	 * @return Unauthenticated server with a detached in-memory drive registry
	 */
	public static DLFSServer createEphemeral() {
		return create(DLFSDriveManager.createEphemeral());
	}

	/**
	 * Creates an explicitly process-local authenticated server.
	 *
	 * @param audienceKey Key defining the accepted authentication audience
	 * @return Authenticated server with a detached in-memory drive registry
	 */
	public static DLFSServer createEphemeralWithAudience(AKeyPair audienceKey) {
		return createWithAudience(DLFSDriveManager.createEphemeral(),audienceKey);
	}

	/**
	 * Starts the server on the specified port.
	 *
	 * @param port Port number (0 for random)
	 */
	public void start(int port) {
		if (app != null) throw new IllegalStateException("Server already started");
		mcpServer.setMaxRequestBytes(maxRequestSize);
		AuthMiddleware auth=peerAuth==null?null:new AuthMiddleware(peerAuth);
		var streams=watchEnabled?new DLFSWatchAPI():null;
		Javalin newApp = Javalin.create(config -> {
			config.http.maxRequestSize = maxRequestSize;
			config.concurrency.useVirtualThreads = true;

			HttpMethodFilter.install(config);
			GracefulStop.install(config);
			RequestBody.installDrain(config);
			HttpConnector.install(config, bindHost, port);

			RoutesConfig routes = config.routes;
			if (failureHandler!=null) routes.exception(Exception.class,(failure,ctx) -> {
				try { failureHandler.accept(failure); }
				finally { ctx.status(500).result("Internal Server Error"); }
			});
			routes.exception(IllegalArgumentException.class, (e, ctx) ->
				ctx.status(400).result("Bad Request: " + e.getMessage()));
			// A drive refuses a write from its file system or from the storage below it
			routes.exception(ReadOnlyFileSystemException.class, (e, ctx) -> refuseReadOnly(ctx));
			routes.exception(ReadOnlyCursorException.class, (e, ctx) -> refuseReadOnly(ctx));

			// Wire auth middleware if key pair provided (with audience checking)
			if (auth!=null) routes.before(auth.handler());

			// Request/response logging
			routes.before(ctx -> {
				if (!log.isDebugEnabled()) return;
				String method = ctx.req().getMethod();
				String uri = ctx.req().getRequestURI();
				String dest = ctx.header("Destination");
				String depth = ctx.header("Depth");
				StringBuilder sb = new StringBuilder();
				sb.append("--> ").append(method).append(" ").append(uri);
				if (dest != null) sb.append("  Destination: ").append(dest);
				if (depth != null) sb.append("  Depth: ").append(depth);
				log.debug(sb.toString());
			});
			routes.after(ctx -> {
				log.debug("<-- {} {} {}", ctx.status(), ctx.req().getMethod(), ctx.req().getRequestURI());
			});

			webdav.addRoutes(routes);
			if (streams!=null) routes.get("/api/v1/dlfs/watch/<path>",ctx->{
				var identity=AuthMiddleware.getIdentity(ctx);
				if (ctx.header("Authorization")!=null && identity==null) {
					ctx.status(401);
					return;
				}
				var request=webdav.parseDrivePath(ctx);
				var path=webdav.resolveFilePath(ctx,request);
				if (path==null) { ctx.status(404); return; }
				if (!(path instanceof DLPath directory)) { ctx.status(501); return; }
				// Never follow a renamed or replaced mount, or outlive a bearer token.
				streams.watch(ctx,directory,()->(identity==null || identity.equals(auth.authenticate(ctx)))
						&& directory.equals(webdav.resolveFilePath(ctx,request)));
			});
			mcpServer.addRoutes(routes);
		});

		newApp.start();
		watches=streams;
		app = newApp;
	}

	private static void refuseReadOnly(Context ctx) {
		ctx.status(403).result("Forbidden: this drive is read-only");
	}

	/**
	 * Sets the network interface/address to bind. Must be called before start.
	 * The default is {@value #DEFAULT_BIND_HOST}; exposing DLFS is an explicit choice.
	 */
	public DLFSServer setBindHost(String host) {
		if (app != null) throw new IllegalStateException("Server already started");
		if (host == null || host.isBlank()) throw new IllegalArgumentException("Bind host is required");
		this.bindHost = host;
		return this;
	}

	/**
	 * Experimental. Sets whether to serve directory changes as an HTTP event stream
	 * under {@code /api/v1/dlfs/watch/}, to anyone who can read the drive over WebDAV.
	 * Off by default, when the endpoint does not exist. Must be called before start.
	 */
	public DLFSServer setWatchEnabled(boolean enabled) {
		if (app != null) throw new IllegalStateException("Server already started");
		this.watchEnabled = enabled;
		return this;
	}

	/** Sets the maximum accepted HTTP request body size. Must be called before start. */
	public DLFSServer setMaxRequestSize(long bytes) {
		if (app != null) throw new IllegalStateException("Server already started");
		if (bytes <= 0) throw new IllegalArgumentException("Maximum request size must be positive");
		this.maxRequestSize = bytes;
		webdav.setMaxFileSize(bytes);
		return this;
	}

	/**
	 * Gets the port the server is listening on.
	 */
	public int getPort() {
		if (app == null) throw new IllegalStateException("Server not started");
		return app.port();
	}

	/**
	 * Gets the drive manager.
	 */
	public DLFSDriveManager getDriveManager() {
		return driveManager;
	}

	/**
	 * Gets the WebDAV handler.
	 */
	public DLFSWebDAV getWebDAV() {
		return webdav;
	}

	/**
	 * Gets the MCP server. External modules can register additional tools.
	 */
	public McpServer getMcpServer() {
		return mcpServer;
	}

	/**
	 * Sets how the signatures of UCANs presented to the MCP tools are verified. The
	 * default is {@link DIDVerifier#CONVEX}, which verifies {@code did:key} issuers.
	 * Must be called before start.
	 */
	public DLFSServer setDIDVerifier(DIDVerifier verifier) {
		if (app != null) throw new IllegalStateException("Server already started");
		mcpTools.setDIDVerifier(verifier);
		return this;
	}

	/** Applies the same mutation-authentication policy to WebDAV and MCP. */
	public DLFSServer setRequireAuthForWrites(boolean require) {
		if (app != null) throw new IllegalStateException("Server already started");
		webdav.setRequireAuthForWrites(require);
		mcpTools.setRequireAuthForWrites(require);
		return this;
	}

	@Override
	public void close() {
		if (app != null) {
			if (watches!=null) watches.close();
			app.stop();
			watches=null;
			app = null;
		}
	}

}
