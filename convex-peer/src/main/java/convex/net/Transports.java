package convex.net;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;

import convex.core.Constants;
import convex.core.data.AccountKey;
import convex.core.exceptions.BadFormatException;
import convex.core.message.AConnection;
import convex.core.message.Message;
import convex.net.impl.netty.NettyConnection;
import convex.net.impl.nio.Connection;
import convex.peer.Config;

/** Built-in transports and endpoint parsing. Unqualified addresses use TCP. */
public final class Transports {

	private Transports() {}

	public static final Transport NETTY = new NettyTransport("tcp", () -> null, true, null);

	public static final Transport NIO = new NIOTransport(null);

	public static final Transport TCP = Config.USE_NETTY_CLIENT ? NETTY : NIO;

	/** Uses the JVM's configured key and trust stores, resolved on connection. */
	public static final Transport TLS = new NettyTransport("tls", Transports::defaultSSLContext, true, null);

	/** TLS with an explicitly supplied trust policy; hostname verification is retained. */
	public static Transport tls(SSLContext context) {
		return tls(context,null);
	}

	/** As {@link #tls(SSLContext)}, connecting where the lookup resolves the endpoint's host. */
	static Transport tls(SSLContext context, HostLookup lookup) {
		Objects.requireNonNull(context);
		return new NettyTransport("tls", () -> context, true, lookup);
	}

	/**
	 * TLS authenticated by a certificate signed directly by the expected peer key.
	 * DNS names, IP addresses and public CAs do not establish identity in this mode.
	 */
	public static Transport tls(AccountKey expectedPeer) {
		return tls(expectedPeer,null);
	}

	private static Transport tls(AccountKey expectedPeer, HostLookup lookup) {
		Objects.requireNonNull(expectedPeer);
		return new NettyTransport("tls", () -> {
			try {
				SSLContext context=SSLContext.getInstance("TLS");
				context.init(null,new TrustManager[] {new PeerTrustManager(expectedPeer)},null);
				return context;
			} catch (GeneralSecurityException | BadFormatException e) {
				throw new IOException("Unable to initialise peer-key TLS",e);
			}
		}, false, lookup);
	}

	/**
	 * Resolves an endpoint's host to the one address a transport connects to. The
	 * transport looks the host up nowhere else, so the address returned is the address
	 * dialled, while TLS still verifies the host as the endpoint names it.
	 */
	@FunctionalInterface
	public interface HostLookup {
		/**
		 * @param host host of the endpoint, as its URI gives it
		 * @return the address to connect to
		 * @throws IOException if the host does not resolve, or to no address that may be dialled
		 */
		InetAddress resolve(String host) throws IOException;
	}

	/** Supplies a TLS context on each connection, or null for plain TCP. */
	@FunctionalInterface
	private interface ContextSource {
		SSLContext get() throws IOException;
	}

	/** A Netty stream transport, which pauses a connection's reading when its delivery asks to wait. */
	private record NettyTransport(String scheme, ContextSource context, boolean verifyHostname, HostLookup lookup)
			implements Transport {
		@Override
		public AConnection connect(URI endpoint, Consumer<Message> receiveAction, int limit)
				throws IOException, InterruptedException {
			return connectWithDelivery(endpoint, message -> {
				receiveAction.accept(message);
				return null;
			}, limit);
		}

		@Override
		public AConnection connectWithDelivery(URI endpoint, Function<Message, Predicate<Message>> delivery, int limit)
				throws IOException, InterruptedException {
			InetSocketAddress address=socketAddress(endpoint, scheme, lookup);
			return NettyConnection.connectWithDelivery(address, delivery, limit, context.get(), verifyHostname);
		}
	}

	/** The NIO TCP transport, which pauses a connection's reading when its delivery asks to wait. */
	private static final class NIOTransport implements Transport {
		private final HostLookup lookup;

		NIOTransport(HostLookup lookup) {
			this.lookup=lookup;
		}

		@Override
		public AConnection connect(URI endpoint, Consumer<Message> receiveAction, int limit)
				throws IOException, TimeoutException {
			return connectWithDelivery(endpoint, message -> {
				receiveAction.accept(message);
				return null;
			}, limit);
		}

		@Override
		public AConnection connectWithDelivery(URI endpoint, Function<Message, Predicate<Message>> delivery, int limit)
				throws IOException, TimeoutException {
			return Connection.connectWithDelivery(socketAddress(endpoint, "tcp", lookup), delivery, limit);
		}
	}

	public static SSLContext defaultSSLContext() throws IOException {
		try {
			return SSLContext.getDefault();
		} catch (NoSuchAlgorithmException e) {
			throw new IOException("Unable to initialise the default TLS context", e);
		}
	}

	/** Selects a built-in transport. Unknown schemes never fall back to TCP. */
	public static Transport forEndpoint(URI endpoint) {
		return forEndpoint(endpoint,null);
	}

	/** Known peer keys take precedence over location-based TLS authentication. */
	public static Transport forEndpoint(URI endpoint, AccountKey expectedPeer) {
		if (endpoint.getScheme()==null) throw new IllegalArgumentException("Transport scheme required: " + endpoint);
		return switch (endpoint.getScheme().toLowerCase(Locale.ROOT)) {
			case "tcp" -> TCP;
			case "tls" -> expectedPeer==null ? TLS : tls(expectedPeer);
			default -> throw new IllegalArgumentException("Unsupported transport: " + endpoint.getScheme());
		};
	}

	/**
	 * Selects a built-in transport that connects where a lookup resolves the endpoint's
	 * host, so a caller can decide which address a name may lead to.
	 *
	 * @param endpoint transport endpoint
	 * @param expectedPeer key the peer is expected to prove, or null
	 * @param lookup resolves the endpoint's host, or null to resolve it as usual
	 * @return transport for the endpoint
	 */
	public static Transport forEndpoint(URI endpoint, AccountKey expectedPeer, HostLookup lookup) {
		if (lookup==null) return forEndpoint(endpoint,expectedPeer);
		if (endpoint.getScheme()==null) throw new IllegalArgumentException("Transport scheme required: " + endpoint);
		return switch (endpoint.getScheme().toLowerCase(Locale.ROOT)) {
			case "tcp" -> Config.USE_NETTY_CLIENT ? new NettyTransport("tcp", () -> null, true, lookup) : new NIOTransport(lookup);
			case "tls" -> expectedPeer==null ? new NettyTransport("tls", Transports::defaultSSLContext, true, lookup)
				: tls(expectedPeer,lookup);
			default -> throw new IllegalArgumentException("Unsupported transport: " + endpoint.getScheme());
		};
	}

	/** Parses a URI, URL, socket address, hostname or host:port without doing DNS. */
	public static URI endpoint(Object address) {
		if (address instanceof InetSocketAddress socket) {
			try {
				return new URI("tcp", null, socket.getHostString(), socket.getPort(), null, null, null);
			} catch (URISyntaxException e) {
				throw new IllegalArgumentException("Invalid socket address: " + socket, e);
			}
		}
		if (!(address instanceof URI || address instanceof URL || address instanceof String)) {
			throw new IllegalArgumentException("Expected a peer URI or socket address");
		}
		String text=address.toString().trim();
		URI uri=URI.create(text.contains("://") ? text : "tcp://" + text);
		if (uri.getHost()==null || uri.getRawUserInfo()!=null || uri.getRawFragment()!=null) {
			throw new IllegalArgumentException("Invalid peer endpoint: " + uri);
		}
		return uri;
	}

	/**
	 * Parses a peer an operator names by address: a {@code tcp://} or {@code tls://}
	 * URI, or {@code host[:port]} for TCP. A missing port is the default peer port,
	 * written into the endpoint. A DID is a name {@link PeerResolver} resolves, so one is
	 * refused here rather than read as a host name.
	 *
	 * @param peer peer address as the operator wrote it
	 * @return the peer's transport endpoint with its port, without DNS resolution
	 * @throws IllegalArgumentException if the peer is not named by such an endpoint
	 */
	public static URI peerEndpoint(String peer) {
		if (peer==null) throw new IllegalArgumentException("Peer address required");
		String text=peer.trim();
		if (text.regionMatches(true,0,"did:",0,4)) {
			throw new IllegalArgumentException("A DID is not a peer address: "+text);
		}
		URI endpoint;
		try {
			endpoint=endpoint(text);
			forEndpoint(endpoint);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Invalid peer address "+text+": "+e.getMessage(),e);
		}
		if (endpoint.getRawQuery()!=null || (endpoint.getRawPath()!=null && !endpoint.getRawPath().isEmpty())) {
			throw new IllegalArgumentException("Invalid peer address "+text+": a peer endpoint has no path or query");
		}
		int port=endpoint.getPort();
		if (port<0) {
			try {
				return new URI(endpoint.getScheme(),null,endpoint.getHost(),Constants.DEFAULT_PEER_PORT,null,null,null);
			} catch (URISyntaxException e) {
				throw new IllegalArgumentException("Invalid peer address "+text,e);
			}
		}
		if (port<1 || port>65535) {
			throw new IllegalArgumentException("Invalid peer address "+text+": a port is from 1 to 65535");
		}
		return endpoint;
	}

	/** Native stream transports have no path, query or user information. */
	static InetSocketAddress socketAddress(URI endpoint, String scheme, HostLookup lookup) throws IOException {
		if (!scheme.equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost()==null
				|| endpoint.getRawUserInfo()!=null || endpoint.getRawQuery()!=null
				|| endpoint.getRawFragment()!=null
				|| (endpoint.getRawPath()!=null && !endpoint.getRawPath().isEmpty())) {
			throw new IllegalArgumentException("Invalid " + scheme + " endpoint: " + endpoint);
		}
		int port=endpoint.getPort();
		if (port<0) port=Constants.DEFAULT_PEER_PORT;
		if (lookup==null) return new InetSocketAddress(endpoint.getHost(), port);
		// Built from the address, so nothing looks the host up again, under the
		// endpoint's own host name, which is what TLS verifies
		String host=endpoint.getHost();
		return new InetSocketAddress(InetAddress.getByAddress(host,lookup.resolve(host).getAddress()), port);
	}
}
