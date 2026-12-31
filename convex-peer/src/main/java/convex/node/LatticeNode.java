package convex.node;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import convex.api.Convex;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.message.AConnection;
import convex.core.message.ChallengeSigner;
import convex.core.message.Message;
import convex.core.store.AStore;
import convex.core.util.Cleanup;
import convex.lattice.LatticeHost;
import convex.net.PeerConnectionException;
import convex.net.PeerName;
import convex.net.PeerResolver;
import convex.net.PeerTarget;

/**
 * Optional TCP networking for an existing host, with dynamically created
 * propagator groups. Owns the server, groups and listeners, but not their stores.
 * Inbound connections are denied unless
 * the caller selects a policy through {@link #getListener()} or explicitly calls
 * {@link #serveAllInbound(LatticePropagator)}. Further listeners, from
 * {@link #addListener(NodeConfig)}, deny until given a selector or connection handler,
 * and close when removed or with the node.
 *
 * <p>The node takes no lock of its own. Its identity, serving policy and peer
 * methods never wait, so network callbacks such as a listener's selector may call
 * them. Launch, close, and adding or removing a listener or a group wait for
 * sockets, groups or the host: the application calls them from management code, one
 * after another, and never from a callback those waits depend on.</p>
 *
 * <p>For custom transports, assemble {@link NodeServer} and
 * {@link LatticeListener} directly. This convenience owns no domain policy.</p>
 *
 * @param <V> Hosted root value type
 */
public final class LatticeNode<V extends ACell> implements Closeable {

	/** How long a kept peer is retried without success before it is given up, by default. */
	public static final Duration DEFAULT_KEEP_PERIOD=Duration.ofMinutes(10);

	private final NodeServer<V> server;
	/**
	 * This node's groups, which every listener of the node reads as the groups it may
	 * assign connections to. A group is added once attached and removed before its
	 * listeners close its sockets.
	 */
	private final Set<LatticePropagator> groups=ConcurrentHashMap.newKeySet();
	private final LatticeListener listener;
	/** Every listener this node opens and closes, its own first. */
	private final List<LatticeListener> listeners=new CopyOnWriteArrayList<>();
	/** The configured identity; groups get only its signer. */
	private volatile Identity identity=Identity.NONE;
	/** The resolver for peer names, or null until set or first used. */
	private final AtomicReference<PeerResolver> peerResolver=new AtomicReference<>();
	/** Peers kept by {@link #keepPeer}, stopped with their group or the node. */
	private final Map<CompletableFuture<Void>,LatticePropagator> keptPeers=new ConcurrentHashMap<>();

	/** A primary DID with the key pair, if configured as one, and the signer proving it. */
	private record Identity(AString did,AKeyPair keyPair,ChallengeSigner signer) {
		static final Identity NONE=new Identity(null,null,null);
	}

	/** Assembles networking without starting workers or opening a socket. */
	public LatticeNode(LatticeHost<V> host,NodeConfig config) {
		server=new NodeServer<>(host,config);
		listener=new LatticeListener(config,groups);
		listeners.add(listener);
	}

	/** Configures a primary did:key identity, or clears it when both arguments are null. */
	public LatticeNode<V> setIdentity(AString did,AKeyPair keyPair) {
		return setIdentity(did,keyPair,DIDKeyAuthorizer.STRICT);
	}

	/**
	 * Configures the primary DID and a key authorised for it, as
	 * {@link #setIdentity(AString, ChallengeSigner, DIDKeyAuthorizer)} does with a
	 * signer for the key in the lattice challenge context. Pass null for both DID and
	 * key to clear the default.
	 */
	public LatticeNode<V> setIdentity(AString did,AKeyPair keyPair,DIDKeyAuthorizer authorizer) {
		ChallengeSigner signer=(keyPair==null)?null
			:ChallengeSigner.create(keyPair,Message.LATTICE_PEER_CHALLENGE_CONTEXT);
		identity=checkedIdentity(did,keyPair,signer,authorizer);
		return this;
	}

	/**
	 * Configures the primary DID and a signer proving a key authorised for it, so the
	 * node never holds the key pair. The authoriser must use authenticated resolution
	 * data for indirect DIDs. The binding is checked before changing configuration; no
	 * network resolution is performed here. New groups get this signer; existing
	 * groups retain their independently configured transport identities. Pass null for
	 * both DID and signer to clear the default.
	 *
	 * @throws IllegalArgumentException if the key is not authorised for the DID, or the
	 *         signer is for another challenge context
	 */
	public LatticeNode<V> setIdentity(AString did,ChallengeSigner signer,DIDKeyAuthorizer authorizer) {
		identity=checkedIdentity(did,null,signer,authorizer);
		return this;
	}

	private static Identity checkedIdentity(AString did,AKeyPair keyPair,ChallengeSigner signer,
			DIDKeyAuthorizer authorizer) {
		if (did==null && signer==null) return Identity.NONE;
		if (did==null || signer==null || authorizer==null
				|| !authorizer.safeAuthorises(did,signer.getAccountKey())) {
			throw new IllegalArgumentException("Node key is not authorised for its primary DID");
		}
		if (!Message.LATTICE_PEER_CHALLENGE_CONTEXT.equals(signer.getContext())) {
			throw new IllegalArgumentException("Lattice peers need a signer in the lattice challenge context");
		}
		return new Identity(did,keyPair,signer);
	}

	/** Primary DID, or null when no identity is configured. */
	public AString getDID() { return identity.did(); }

	/** The key pair configured as the primary identity, or null, including when a signer was. */
	public AKeyPair getKeyPair() { return identity.keyPair(); }

	/**
	 * Creates and registers a group with default limits, as
	 * {@link #createPropagator(LatticePropagatorConfig)} does. The node's configuration
	 * is not inherited: a node and its groups read separate configurations.
	 */
	public LatticePropagator createPropagator() {
		return createPropagator(LatticePropagatorConfig.create());
	}

	/**
	 * Creates and registers a group that publishes the host's value unfiltered, as
	 * {@link #createPropagator(LatticePropagatorConfig, LatticeFilter)} does.
	 *
	 * @param config the group's route, queue and publication limits
	 */
	public LatticePropagator createPropagator(LatticePropagatorConfig config) {
		return createPropagator(config,value -> value);
	}

	/**
	 * Creates and registers a group over the host store with the given limits and
	 * publication filter, starting it if already running. Every listener of this node
	 * may assign connections to it. It proves the node's configured identity through
	 * the node's challenge signer, never holding the key pair, or has none without an
	 * identity. The group can override this through
	 * {@link LatticePropagator#setTransportSigner(ChallengeSigner)}.
	 *
	 * @param config the group's route, queue and publication limits
	 * @param filter what the group publishes of the host's value, as
	 *        {@link LatticePropagator#setPublicationFilter} takes it
	 * @throws IllegalArgumentException if the filter is null
	 */
	public LatticePropagator createPropagator(LatticePropagatorConfig config,LatticeFilter<V> filter) {
		return createPropagator(server.getStore(),config,filter,LatticeGroupPolicy.DEFAULT);
	}

	/**
	 * Creates a group with its serving store, projection and access rules in
	 * place before attachment, even on a running node. Use a separate store for
	 * each audience: readers can request any cell held there by hash.
	 *
	 * @param servingStore caller-owned store, kept open until the group closes
	 * @param config group limits
	 * @param filter projection of the host's published value
	 * @param policy group access decisions
	 * @return the registered group
	 */
	public LatticePropagator createPropagator(AStore servingStore,LatticePropagatorConfig config,
			LatticeFilter<V> filter,LatticeGroupPolicy policy) {
		if (filter==null) throw new IllegalArgumentException("Publication filter must not be null");
		var propagator=new LatticePropagator(servingStore,config);
		propagator.setPolicy(policy);
		propagator.setTransportSigner(identity.signer());
		propagator.setPublicationFilter(filter);
		server.addPropagator(propagator);
		groups.add(propagator);
		return propagator;
	}

	/** Revokes inbound assignments on every listener and closes this group; other groups continue running. */
	public boolean removePropagator(LatticePropagator propagator) {
		if (propagator==null) throw new IllegalArgumentException("Propagator must not be null");
		stopKeeping(propagator);
		// Every listener reads this set, so removal stops new assignments on all of them
		if (groups.remove(propagator)) {
			for (LatticeListener each:listeners) each.revoke(propagator);
		}
		return server.removePropagator(propagator);
	}

	/**
	 * Adds a listener on another port, with its own physical limits, for groups that
	 * should be reached separately, such as a trusted or replication port. Every group
	 * of this node may be assigned through it, but it denies every connection until
	 * given a selector. The node opens it with its own listener, or at once if already
	 * running, and closes it whenever it closes its own.
	 *
	 * @param config the listener's port, bind address and physical limits
	 * @return the listener, for its selector
	 * @throws IOException if the node is running and the listener cannot bind or start;
	 *         it is then not added
	 * @throws InterruptedException if opening it is interrupted
	 */
	public LatticeListener addListener(NodeConfig config) throws IOException,InterruptedException {
		return addListener(config,null);
	}

	/**
	 * Adds a listener as {@link #addListener(NodeConfig)} does, with the selector it
	 * uses from its first connection.
	 *
	 * @param selector assigns each connection to one of this node's groups, or null to
	 *        deny every connection for now
	 */
	public LatticeListener addListener(NodeConfig config,Function<AConnection,LatticePropagator> selector)
			throws IOException,InterruptedException {
		var added=new LatticeListener(config,groups);
		added.setSelector(selector);
		listeners.add(added);
		// Before the server runs, launch opens it with the others
		if (server.isRunning()) {
			try {
				added.launch();
			} catch (IOException | InterruptedException | RuntimeException | Error e) {
				listeners.remove(added);
				throw e;
			}
		}
		return added;
	}

	/**
	 * Removes a listener added to this node and closes it for good. Its port is free
	 * again when this returns, and every connection it accepted is closed at once, with
	 * any message still queued to be sent. The groups it assigned connections to stay
	 * open, as do connections accepted by other listeners or opened by this node.
	 *
	 * @param listener listener that {@link #addListener(NodeConfig)} returned
	 * @return whether this node had the listener
	 * @throws IllegalArgumentException if it is the node's own listener, which stays
	 *         until the node closes
	 */
	public boolean removeListener(LatticeListener listener) {
		if (listener==this.listener) throw new IllegalArgumentException("A node's own listener closes with the node");
		if (!listeners.remove(listener)) return false;
		listener.close();
		return true;
	}

	/**
	 * Sets how this node resolves peer names. The default resolves {@code did:key} and
	 * {@code did:web} and keeps no node records; a node that keeps them supplies a
	 * resolver that locates peers by key.
	 */
	public LatticeNode<V> setPeerResolver(PeerResolver resolver) {
		if (resolver==null) throw new IllegalArgumentException("Peer resolver must not be null");
		peerResolver.set(resolver);
		return this;
	}

	/** The resolver for peer names, created on first use if none was set. */
	public PeerResolver getPeerResolver() {
		PeerResolver resolver=peerResolver.get();
		if (resolver!=null) return resolver;
		// Racing first uses may each create one; all but the first installed are discarded
		PeerResolver created=PeerResolver.create();
		PeerResolver installed=peerResolver.compareAndExchange(null,created);
		return (installed==null) ? created : installed;
	}

	/**
	 * Makes one attempt to connect a group to a peer by its name: resolves the name,
	 * then admits the peer through the group's connection manager, as
	 * {@link LatticeConnectionManager#connectPeer(PeerTarget)} does. The route is not
	 * redialled; see {@link #keepPeer} for a peer to keep.
	 *
	 * @param propagator group to connect
	 * @param name peer name, as {@link PeerResolver#parse(String)} reads it
	 * @return future completing with the admitted connection, or failing with a
	 *         {@link convex.net.PeerConnectionException} saying why the name could not be
	 *         resolved or the peer admitted, as the connection manager's failures are
	 */
	public CompletableFuture<Convex> connectPeer(LatticePropagator propagator,PeerName name) {
		PeerResolver resolver=getPeerResolver();
		return resolver.resolve(name).thenCompose(target -> propagator.getConnectionManager().connectPeer(target));
	}

	/**
	 * Keeps a group connected to a peer it names, with the default period, as
	 * {@link #keepPeer(LatticePropagator, PeerName, Convex, Duration)} does.
	 */
	public CompletableFuture<Void> keepPeer(LatticePropagator propagator,PeerName name,Convex admitted) {
		return keepPeer(propagator,name,admitted,DEFAULT_KEEP_PERIOD);
	}

	/**
	 * Keeps a group connected to a peer the operator named. The name is resolved again
	 * before every reconnection, after the peer could not be reached or its route went,
	 * with a backoff between attempts. A peer unreachable for a whole period is given up
	 * and reported; each lost route starts a new period.
	 *
	 * @param propagator group to connect
	 * @param name peer name, as {@link PeerResolver#parse(String)} reads it
	 * @param admitted a connection to the peer already admitted, or null to connect first
	 * @param giveUpAfter period without success after which the peer is given up
	 * @return future failing with a {@link convex.net.PeerConnectionException} once the
	 *         peer is given up, or with the fault that stopped keeping it; cancelled if an
	 *         attempt is abandoned, as when the node closes; cancel it to stop keeping the
	 *         peer and release its route
	 */
	public CompletableFuture<Void> keepPeer(LatticePropagator propagator,PeerName name,Convex admitted,
			Duration giveUpAfter) {
		PeerKeeper keeper=new PeerKeeper(propagator.getConnectionManager(),getPeerResolver(),name,
			giveUpAfter.toMillis(),() -> System.nanoTime()/1_000_000L,
			(delay,task) -> {
				// Cancelling the pending retry removes its timer too, so none outlives the node
				CompletableFuture<Void> due=new CompletableFuture<Void>().completeOnTimeout(null,delay,TimeUnit.MILLISECONDS);
				due.thenRunAsync(task);
				return due;
			});
		keptPeers.put(keeper.kept,propagator);
		keeper.kept.whenComplete((value,error) -> {
			keptPeers.remove(keeper.kept);
			if (error==null) return;
			Throwable cause=PeerConnectionException.unwrap(error);
			if (!(cause instanceof CancellationException) && !(cause instanceof PeerConnectionException)) {
				org.slf4j.LoggerFactory.getLogger(LatticeNode.class)
					.warn("Stopped keeping peer {} after an unexpected failure",name,cause);
			}
		});
		keeper.start(admitted);
		return keeper.kept;
	}

	/** Stops keeping the peers of one group, or of every group when null. */
	private void stopKeeping(LatticePropagator propagator) {
		for (var entry:keptPeers.entrySet()) {
			if (propagator==null || entry.getValue()==propagator) entry.getKey().cancel(false);
		}
	}

	/**
	 * Explicitly serves this group's view to all inbound connections on this node's
	 * own listener. The group's policy decides access to the view. Assignment alone
	 * grants no authentication or outbound route. New assignments use this
	 * group; established sockets keep their existing assignment. Private deployments
	 * can configure the listener's selector instead.
	 *
	 * @param propagator group whose view will be served
	 * @return this node
	 * @throws IllegalArgumentException if the group was not created by this node, or
	 *         has been removed
	 * @see LatticeListener#setConnectionHandler(java.util.function.Function)
	 */
	public LatticeNode<V> serveAllInbound(LatticePropagator propagator) {
		if (propagator==null || !groups.contains(propagator)) {
			throw new IllegalArgumentException("Propagator does not belong to this network");
		}
		listener.setSelector(connection -> propagator);
		return this;
	}

	/** Starts publication before accepting connections on any listener. Failed launch closes owned resources. */
	public LatticeNode<V> launch() throws IOException,InterruptedException {
		try {
			server.launch();
			for (LatticeListener each:listeners) each.launch();
			return this;
		} catch (IOException | InterruptedException | RuntimeException | Error e) {
			try {
				close();
			} catch (Throwable failure) {
				if (failure!=e) e.addSuppressed(failure);
			}
			throw e;
		}
	}

	/** The server attached to the original host. */
	public NodeServer<V> getServer() { return server; }

	/** This node's own listener, on the port its configuration names, for an explicit inbound selection policy. */
	public LatticeListener getListener() { return listener; }

	/** Actual bound address of this node's own listener, or null when listening is disabled. */
	public InetSocketAddress getHostAddress() { return listener.getHostAddress(); }

	/**
	 * Stops accepting new inbound connections on every listener, closes the server
	 * (which sends what the host has published to outbound and upgraded inbound
	 * routes and detaches from the host), then closes every listener for good.
	 * Every step always runs; the first failure is thrown, with any later one
	 * suppressed. A service checkpoints its host before closing the node, so peers
	 * receive that checkpoint; see convex-peer/docs/SHUTDOWN.md.
	 */
	@Override
	public void close() throws IOException {
		Cleanup cleanup=new Cleanup();
		cleanup.run(() -> stopKeeping(null));
		for (LatticeListener each:listeners) cleanup.run(each::stopAccepting);
		cleanup.run(server::close);
		for (LatticeListener each:listeners) cleanup.run(each::close);
		cleanup.finish(IOException.class);
	}
}
