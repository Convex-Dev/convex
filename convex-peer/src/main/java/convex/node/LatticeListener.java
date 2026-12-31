package convex.node;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.ErrorCodes;
import convex.core.Result;
import convex.core.data.Strings;
import convex.core.message.AConnection;
import convex.core.message.Message;
import convex.core.util.Cleanup;
import convex.core.util.Utils;
import convex.net.AServer;
import convex.net.IncomingHandler;
import convex.net.impl.netty.NettyServer;

/**
 * Application-owned TCP transport with one handler per inbound connection.
 * The standard selector assigns lattice traffic to one {@link LatticePropagator};
 * a connection handler may instead serve an application without any propagator.
 *
 * <p>The listener owns socket acceptance and handler selection. For standard
 * lattice routing, the selected propagator owns queue admission, trust,
 * acquisition, statistics, serving store and eventual route upgrade.
 * The listener never decodes a lattice value,
 * accesses a serving store or calls {@link NodeServer}; it may inspect only a
 * bounded top-level envelope to return a correlated admission denial.</p>
 *
 * <p>A calling application may register several propagators with one listener,
 * or give different propagators independent listeners. Registration grants
 * only eligibility for the application selector; it does not attach, start or
 * close a propagator. For lattice routing, the application must start the
 * authoritative node and its attached groups before opening this listener. At
 * shutdown, call {@link #stopAccepting()}, close those groups so their final
 * broadcasts can leave over established inbound sockets, then call {@link #close()}.
 * Closing is final: a closed listener cannot be launched again.</p>
 *
 * <p>The listener takes no lock. Its owner launches and closes it, one after the
 * other. Network threads assign connections while the owner registers and revokes
 * groups; a connection that arrives as its group is revoked is turned away.</p>
 */
public final class LatticeListener implements Closeable {

	private static final Logger log=LoggerFactory.getLogger(LatticeListener.class);
	private static final String UNAVAILABLE_GROUP="Inbound propagation policy selected an unavailable group";

	private final NodeConfig config;
	/** The address to bind, or null for every network interface. */
	private final InetAddress bindAddress;
	private final Set<LatticePropagator> allowedPropagators;
	/** Whether the eligible groups are a {@link LatticeNode}'s, which only the node changes. */
	private final boolean nodeGroups;
	private final ConcurrentHashMap<AConnection,LatticePropagator> assignments=
		new ConcurrentHashMap<>();
	private final Set<AConnection> connections=ConcurrentHashMap.newKeySet();
	private volatile Function<AConnection,LatticePropagator> selector;
	private volatile Function<AConnection,IncomingHandler> connectionHandler;
	private volatile AServer server;
	private volatile Integer port;
	private boolean launchStarted;
	private volatile boolean closed;
	private volatile boolean running;
	private volatile boolean accepting;

	/**
	 * Creates a TCP lattice listener. No propagator group is admitted until it
	 * is explicitly registered and selected.
	 *
	 * @param config host limits, bind address and port, or {@code null} for defaults
	 * @throws IllegalArgumentException if the bind address is invalid
	 */
	public LatticeListener(NodeConfig config) {
		this(config,ConcurrentHashMap.newKeySet(),false);
	}

	/**
	 * Creates a listener of a node, which may assign connections to the node's groups.
	 * The node adds and removes them in {@code groups}, which all its listeners share,
	 * and calls {@link #revoke(LatticePropagator)} on each listener after removing one.
	 */
	LatticeListener(NodeConfig config,Set<LatticePropagator> groups) {
		this(config,groups,true);
	}

	private LatticeListener(NodeConfig config,Set<LatticePropagator> groups,boolean nodeGroups) {
		this.config=(config==null) ? NodeConfig.create() : config;
		this.bindAddress=this.config.getBindAddress();
		this.port=this.config.getPort();
		this.allowedPropagators=groups;
		this.nodeGroups=nodeGroups;
	}

	/**
	 * Registers a propagator group as an eligible target of this transport.
	 * The listener does not take lifecycle ownership of the group.
	 *
	 * @param propagator group which may receive accepted connections
	 * @throws IllegalStateException on a {@link LatticeNode}'s listener, whose groups
	 *         are the node's
	 */
	public void registerPropagator(LatticePropagator propagator) {
		if (propagator==null) throw new IllegalArgumentException("Propagator must not be null");
		requireOwnGroups();
		allowedPropagators.add(propagator);
	}

	/**
	 * Revokes a group's eligibility and closes its assigned sockets on this listener.
	 * May be called while running. Other groups, listeners and the propagator itself
	 * remain live. Already accepted protocol work may complete in the group.
	 *
	 * @param propagator group to unregister
	 * @return {@code true} if registered, or {@code false} if already absent
	 * @throws IllegalStateException on a {@link LatticeNode}'s listener, whose groups
	 *         are the node's
	 */
	public boolean unregisterPropagator(LatticePropagator propagator) {
		if (propagator==null) throw new IllegalArgumentException("Propagator must not be null");
		requireOwnGroups();
		if (!allowedPropagators.remove(propagator)) return false;
		revoke(propagator);
		return true;
	}

	/**
	 * Closes a group's sockets on this listener once the group has been removed from
	 * the groups this listener serves.
	 */
	void revoke(LatticePropagator propagator) {
		ArrayList<AConnection> connections=new ArrayList<>();
		this.connections.forEach(connection -> {
			if (assignments.get(connection)==propagator || propagator.ownsInboundConnection(connection)) connections.add(connection);
		});
		for (AConnection connection:connections) {
			try {
				connection.close();
			} catch (Throwable e) {
				Utils.checkRequestFailure(e);
				propagator.recordFailure("listener unregistration",e);
				log.warn("Unable to close unregistered group's inbound connection",e);
			} finally {
				removeConnection(connection);
			}
		}
	}

	private void requireOwnGroups() {
		if (nodeGroups) {
			throw new IllegalStateException(
				"A lattice node's listener serves the node's groups: add or remove them through the node");
		}
	}

	/**
	 * Configures the application policy used on each socket's first message.
	 * The returned group must have been registered with this listener.
	 * Changes affect new assignments; established sockets keep their group until
	 * closed or the group is unregistered. Restores standard routing for future
	 * connections if a custom connection handler factory was configured.
	 *
	 * @param selector assignment policy, or {@code null} to deny every connection
	 */
	public void setSelector(Function<AConnection,LatticePropagator> selector) {
		this.selector=selector;
		this.connectionHandler=null;
	}

	/**
	 * Chooses a handler once per accepted connection, before receiving messages.
	 * The non-blocking factory may return null to close the connection. Handlers
	 * receive messages before lattice decoding or acquisition and may delegate to
	 * {@link LatticePropagator#accept(AConnection)}. A wrapper owns its delegate and
	 * must close it. Matching replies complete outstanding requests first.
	 *
	 * <p>Changes affect new connections only. A null factory restores the standard
	 * selector, as does {@link #setSelector(Function)}. Custom factories explicitly
	 * choose their destinations; the registered-group restriction belongs to the
	 * standard selector. A socket's lattice traffic must use at most one group.
	 *
	 * <p>To use the standard lattice handler directly:
	 * <pre>{@code listener.setConnectionHandler(group::accept);}</pre>
	 * The group must be attached and running before connections arrive. An embedder
	 * using {@link LatticeNode} can retain the default handler by calling
	 * {@link LatticeNode#serveAllInbound(LatticePropagator)} instead.
	 *
	 * @param factory handler factory, or {@code null} to restore selector routing
	 * @see IncomingHandler
	 */
	public void setConnectionHandler(Function<AConnection,IncomingHandler> factory) {
		this.connectionHandler=factory;
	}

	/**
	 * Opens the listener, or does nothing if it is already open. A negative port
	 * represents an intentionally absent inbound transport and completes launch
	 * without binding a socket.
	 *
	 * @throws IOException if the transport cannot bind or start
	 * @throws InterruptedException if launch is interrupted
	 * @throws IllegalStateException if the listener is closed, or an earlier launch failed
	 */
	public void launch() throws IOException,InterruptedException {
		if (closed) throw new IllegalStateException("Listener is closed");
		if (running) return;
		requireNotLaunched("launch");
		launchStarted=true;
		if (port!=null && port<0) {
			accepting=true;
			running=true;
			return;
		}
		NettyServer netty=new NettyServer(port);
		netty.setBindAddress(bindAddress);
		netty.setConnectionHandler(this::acceptConnection);
		netty.setDisconnectAction(this::removeConnection);
		netty.setMaxClientConnections(config.getMaxConnections());
		netty.setMaxMessageLength(config.getMaxMessageSize());
		server=netty;
		accepting=true;
		try {
			netty.launch();
			port=netty.getPort();
			running=true;
		} catch (IOException | InterruptedException | RuntimeException | Error e) {
			accepting=false;
			server=null;
			try {
				netty.close();
			} catch (Throwable closeFailure) {
				// The launch failure stays primary
				e.addSuppressed(closeFailure);
			}
			throw e;
		}
	}

	private void requireNotLaunched(String operation) {
		if (launchStarted) {
			throw new IllegalStateException(operation+" must precede listener launch");
		}
	}

	private IncomingHandler acceptConnection(AConnection connection) {
		connections.add(connection);
		if (closed || !accepting) return null;
		Function<AConnection,IncomingHandler> factory=connectionHandler;
		return (factory==null) ? new SelectedHandler(connection) : factory.apply(connection);
	}

	/** Legacy selection stays lazy; an established connection calls its cached handler. */
	private final class SelectedHandler implements IncomingHandler {
		private final AConnection connection;
		private LatticePropagator propagator;
		private IncomingHandler target;

		SelectedHandler(AConnection connection) { this.connection=connection; }

		@Override public Predicate<Message> handle(Message message) {
			if (target==null) {
				if (!accepting) return reject(message,UNAVAILABLE_GROUP);
				Selection selection=select(connection);
				propagator=selection.propagator();
				if (propagator==null) return reject(message,selection.rejection());
				try {
					target=propagator.accept(connection);
				} catch (Throwable e) {
					Utils.checkRequestFailure(e);
					// A group removed meanwhile turns connections away as it closes: no failure
					if (!accepting || !allowedPropagators.contains(propagator)) return reject(message,UNAVAILABLE_GROUP);
					return containFailure(connection,propagator,e);
				}
				// A connection's messages arrive one at a time, so nothing else assigns it.
				// Revoking the group removes it before collecting its sockets, so checking after
				// assigning turns the connection away here, or revocation releases it.
				assignments.put(connection,propagator);
				if (!accepting || !allowedPropagators.contains(propagator)) {
					target.close();
					target=null;
					removeConnection(connection);
					return reject(message,UNAVAILABLE_GROUP);
				}
			}
			try {
				return target.handle(message);
			} catch (Throwable e) {
				Utils.checkRequestFailure(e);
				return containFailure(connection,propagator,e);
			}
		}

		@Override public void close() {
			if (target!=null) target.close();
		}
	}

	private Predicate<Message> containFailure(AConnection connection,
			LatticePropagator propagator,Throwable failure) {
		propagator.recordFailure("inbound delivery",failure);
		log.warn("Propagator group failed while receiving; closing its connection: {}: {}",
			failure.getClass().getSimpleName(),failure.getMessage());
		log.debug("Inbound delivery failure",failure);
		assignments.remove(connection,propagator);
		try {
			propagator.removeInboundConnection(connection);
		} catch (Throwable cleanupFailure) {
			Utils.checkRequestFailure(cleanupFailure);
			if (cleanupFailure!=failure) failure.addSuppressed(cleanupFailure);
		}
		try {
			connection.close();
		} catch (RuntimeException closeFailure) {
			log.debug("Unable to close failed propagation connection",closeFailure);
		}
		return null;
	}

	/** Best-effort correlated denial; optimistic pushes are simply rejected. */
	private Predicate<Message> reject(Message message,String reason) {
		boolean returned=false;
		try {
			// Decode only the bounded top-level protocol envelope so a correlated
			// denial can be returned. No serving store is supplied, so this cannot
			// acquire or traverse partial lattice data.
			message.getPayload(null);
			if (message.getRequestID()!=null) {
				returned=message.returnResult(Result.error(ErrorCodes.TRUST,
					Strings.create(reason)));
			}
		} catch (Exception ignored) {
			// The frame may be malformed or have no usable return path.
		}
		// Closing gives malformed and optimistic frames a prompt, bounded denial
		// instead of retaining an unassigned socket indefinitely.
		if (!returned) message.closeConnection();
		// Rejection was handled. A non-null predicate means backpressure and would
		// cause the transport to retry the same denied frame.
		return null;
	}

	private record Selection(LatticePropagator propagator,String rejection) {}

	private Selection select(AConnection connection) {
		Function<AConnection,LatticePropagator> policy=selector;
		if (policy==null) return new Selection(null,"No propagation policy is configured");
		try {
			LatticePropagator selected=policy.apply(connection);
			if (selected==null) return new Selection(null,"No propagation policy admits this connection");
			if (!allowedPropagators.contains(selected)) {
				log.warn("Inbound policy selected a propagator not registered with this listener");
				return new Selection(null,UNAVAILABLE_GROUP);
			}
			return new Selection(selected,null);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			log.warn("Inbound propagation policy failed for {}; connection denied: {}: {}",
				connection.getRemoteAddress(),e.getClass().getSimpleName(),e.getMessage());
			log.debug("Inbound propagation policy failure",e);
			return new Selection(null,"Inbound propagation policy failed");
		}
	}

	/** Releases the assignment and delegates all connection cleanup to its owner. */
	private void removeConnection(AConnection connection) {
		connections.remove(connection);
		LatticePropagator propagator=assignments.remove(connection);
		if (propagator==null) return;
		try {
			propagator.removeInboundConnection(connection);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			log.warn("Propagator group failed during connection cleanup: {}: {}",
				e.getClass().getSimpleName(),e.getMessage());
			log.debug("Connection cleanup failure",e);
		}
	}

	/** Returns the configured port, or the actual bound port after launch. */
	public Integer getPort() {
		return port;
	}

	/** Returns the bound TCP address, or {@code null} when no socket is open. */
	public InetSocketAddress getHostAddress() {
		AServer current=server;
		return current==null ? null : current.getHostAddress();
	}

	/** Returns whether launch completed and the listener has not been closed. */
	public boolean isRunning() {
		return running;
	}

	/**
	 * Stops accepting new TCP connections and new group assignments while leaving
	 * established sockets open until {@link #close()}. Allows a closing node to
	 * write its final broadcasts to peers that connected to it before tearing down
	 * their sockets. Safe to call before launch, after close, or more than once.
	 */
	public void stopAccepting() {
		accepting=false;
		running=false;
		AServer current=server;
		if (current!=null) current.stopAccepting();
	}

	/** Closes the listener for good; closing again does nothing. */
	@Override
	public void close() {
		closed=true;
		accepting=false;
		AServer current=server;
		server=null;
		running=false;
		Cleanup cleanup=new Cleanup();
		if (current!=null) cleanup.run(current::close);
		for (AConnection connection:Set.copyOf(assignments.keySet())) {
			cleanup.run(() -> removeConnection(connection));
		}
		cleanup.finish();
	}
}
