package convex.restapi.handler;

import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.io.WindowRateControl;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;

import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;

/**
 * Reusable Jetty connector setup offering HTTP/1.1 alongside cleartext HTTP/2 (h2c),
 * both by HTTP/1.1 {@code Upgrade: h2c} and with prior knowledge (#847).
 *
 * <p>Intended for any Convex or downstream Javalin HTTP server ({@code RESTServer},
 * {@code DLFSServer}, etc.) that runs behind TLS termination or on local/internal
 * networks. Public-server HTTP/2 limits (concurrent streams per connection, header
 * size bounds, and control-frame rate limiting) are applied by default.</p>
 */
public final class HttpConnector {

	/** Maximum concurrent HTTP/2 streams permitted on a single TCP connection. */
	public static final int DEFAULT_MAX_CONCURRENT_STREAMS = 128;

	/** Maximum HTTP/2 control-frame rate events per second per connection (Rapid Reset protection). */
	public static final int DEFAULT_RATE_CONTROL_EVENTS_PER_SECOND = 100;

	/** Maximum request header size in bytes (16 KB), applied to HTTP/1.1 and HTTP/2. */
	public static final int DEFAULT_REQUEST_HEADER_SIZE = 16 * 1024;

	/** Maximum HTTP/2 header block fragment size in bytes (8 KB). */
	public static final int DEFAULT_MAX_HEADER_BLOCK_FRAGMENT = 8 * 1024;

	private HttpConnector() {}

	/**
	 * Installs an HTTP/1.1 + h2c connector bound to all interfaces on the given port.
	 *
	 * @param config Javalin configuration being built
	 * @param port Port to listen on (0 for ephemeral)
	 */
	public static void install(JavalinConfig config, int port) {
		install(config, null, port);
	}

	/**
	 * Installs an HTTP/1.1 + h2c connector bound to the given host and port.
	 *
	 * @param config Javalin configuration being built
	 * @param bindHost Network interface/host to bind, or null for all interfaces
	 * @param port Port to listen on (0 for ephemeral)
	 */
	public static void install(JavalinConfig config, String bindHost, int port) {
		config.jetty.addConnector((jettyServer, httpConfig) ->
			create(jettyServer, httpConfig, bindHost, port));
	}

	/**
	 * Builds a Jetty {@link ServerConnector} supporting HTTP/1.1 and cleartext HTTP/2 (h2c)
	 * with conservative public-server limits and minimal platform threads (1 acceptor,
	 * 1 selector) suited to virtual-thread request handling.
	 *
	 * @param jettyServer Target Jetty server
	 * @param baseConfig Base HTTP configuration (may be null)
	 * @param bindHost Network interface/host to bind, or null for all interfaces
	 * @param port Port to listen on (0 for ephemeral)
	 * @return Configured connector
	 */
	public static ServerConnector create(Server jettyServer, HttpConfiguration baseConfig,
			String bindHost, int port) {
		HttpConfiguration httpConfig = (baseConfig != null) ? new HttpConfiguration(baseConfig) : new HttpConfiguration();
		httpConfig.setSendServerVersion(false);
		httpConfig.setSendXPoweredBy(false);
		httpConfig.setRequestHeaderSize(DEFAULT_REQUEST_HEADER_SIZE);

		HttpConnectionFactory http1 = new HttpConnectionFactory(httpConfig);

		// Decline h2c Upgrade on requests carrying a body (RFC 9113 §3.2): avoids
		// buffering or desynchronising streaming/chunked POST/PUT bodies during 101
		// switching; prior-knowledge h2c and bodyless upgrades (GET/OPTIONS) still use HTTP/2.
		HTTP2CServerConnectionFactory h2c = new HTTP2CServerConnectionFactory(httpConfig) {
			@Override
			public Connection upgradeConnection(org.eclipse.jetty.server.Connector connector, EndPoint endPoint,
					MetaData.Request request, HttpFields.Mutable response101) {
				if (request.getContentLength() > 0 || request.getHttpFields().contains(HttpHeader.TRANSFER_ENCODING)) {
					return null;
				}
				return super.upgradeConnection(connector, endPoint, request, response101);
			}
		};
		h2c.setMaxConcurrentStreams(DEFAULT_MAX_CONCURRENT_STREAMS);
		h2c.setMaxHeaderBlockFragment(DEFAULT_MAX_HEADER_BLOCK_FRAGMENT);
		h2c.setRateControlFactory(new WindowRateControl.Factory(DEFAULT_RATE_CONTROL_EVENTS_PER_SECOND));

		// HTTP/1.1 first so it remains the default protocol; h2c handles Upgrade and prior knowledge
		ServerConnector connector = new ServerConnector(jettyServer, 1, 1, http1, h2c);
		if (bindHost != null) {
			connector.setHost(bindHost);
		}
		connector.setPort(port);
		return connector;
	}

	/**
	 * Resolves the request authority ({@code host} or {@code host:port}) consistently
	 * across HTTP/1.1 ({@code Host} header) and HTTP/2 ({@code :authority} pseudo-header),
	 * honouring {@code X-Forwarded-Host} when present.
	 *
	 * @param ctx Javalin request context
	 * @return Authority string, defaulting to {@code "localhost"} if absent
	 */
	public static String requestAuthority(Context ctx) {
		String host = ctx.header("X-Forwarded-Host");
		if (host != null && !host.isBlank()) return host;
		host = ctx.host();
		if (host != null && !host.isBlank()) return host;
		String name = ctx.req().getServerName();
		if (name == null || name.isBlank()) return "localhost";
		int port = ctx.req().getServerPort();
		String scheme = ctx.scheme();
		boolean defaultPort = port <= 0
			|| ("http".equalsIgnoreCase(scheme) && port == 80)
			|| ("https".equalsIgnoreCase(scheme) && port == 443);
		return defaultPort ? name : name + ":" + port;
	}
}
