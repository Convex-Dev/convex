package convex.node;

import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.api.Convex;
import convex.core.ErrorCodes;
import convex.core.Result;
import convex.core.cpos.CPoSConstants;
import convex.core.crypto.AKeyPair;
import convex.core.data.AccountKey;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Cells;
import convex.core.data.Format;
import convex.core.data.Vectors;
import convex.core.exceptions.BadFormatException;
import convex.core.exceptions.ResultException;
import convex.core.exceptions.StoreException;
import convex.core.lang.RT;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.message.MessageType;
import convex.core.message.AConnection;
import convex.core.message.ChallengeSigner;
import convex.core.store.AStore;
import convex.core.store.Persister;
import convex.core.util.Cleanup;
import convex.core.util.LatestUpdateQueue;
import convex.core.util.ThreadUtils;
import convex.core.util.Utils;
import convex.lattice.cursor.Root;
import convex.net.PeerConnectionException;

/**
 * Isolated connection and publication policy group for one lattice node.
 *
 * <p>A propagator owns every external route assigned to the group, its bounded
 * CAD036 protocol endpoint, serving store, publication filter,
 * novelty tracking and broadcast worker. A node normally has one group, while
 * multiple groups may expose different filtered views without sharing queues,
 * connection state or acquisition capability.</p>
 *
 * <p>A propagator replicates and merges nothing. Complete inbound values are
 * decoded, acquired and projected inside this boundary before being offered to
 * {@link NodeServer}, which hands them to the host and its applications to merge
 * and then writes the durable node root. Once that commit succeeds the node
 * notifies every propagator independently; each announces the published root
 * through its own projection. Failure in one group is contained and cannot
 * prevent another group from seeing the update.</p>
 *
 * <p>The group's store is a serving and novelty cache. DATA_REQUEST responses can
 * resolve only cells materialised in this exact store. The node alone writes the
 * node root; a propagator never writes a store root of its own.</p>
 *
 * <p><b>Threading.</b> Start and close take no lock. The owning node, or the
 * application for a group it runs on its own, calls them one after the other.
 * Triggers, inbound messages and failure reports may arrive on any thread.</p>
 */
public class LatticePropagator implements Closeable {

	private static final Logger log = LoggerFactory.getLogger(LatticePropagator.class.getName());

	/**
	 * Serving store for novelty tracking and peer data resolution. Missing data
	 * requests for an announced value are resolved only from this store. A
	 * propagator never writes this store's root.
	 */
	private final AStore store;

	/**
	 * Connection manager for outbound peer connections and broadcast.
	 */
	private final LatticeConnectionManager connectionManager;

	/** Limits and timing selected by the calling application for this group. */
	private final LatticePropagatorConfig config;

	/** Projection applied before any value crosses this propagator's store boundary. */
	private LatticeFilter<ACell> filter = value -> value;
	/** Last unfiltered snapshot, retained so a live filter change can rebuild the view. */
	private ACell lastSource;

	/** Owning node, set at attachment; inbound values are handed to it for its host. */
	private NodeServer<?> node;

	/** Connection-facing endpoint created when this group is attached to a node. */
	private LatticeProtocolEndpoint endpoint;

	/** Endpoint configuration retained until attachment. */
	private ChallengeSigner transportSigner;
	private Predicate<Message> applicationMessageHandler;
	private InboundLatticeListener inboundLatticeListener;
	private volatile LatticeGroupPolicy policy=LatticeGroupPolicy.DEFAULT;
	private volatile BiConsumer<AConnection,AccountKey> inboundAuthenticationListener;

	/** Background publication worker. */
	private Thread propagationThread;

	/** Whether this group's workers are running. */
	private volatile boolean running = false;

	/** Serialises observable lifecycle and failure reporting. */
	private final Object statusLock=new Object();
	private volatile Status status=new Status(State.NEW,0L,null);
	private volatile CompletableFuture<Failure> nextFailureFuture=new CompletableFuture<>();

	/**
	 * Queue for receiving lattice values to process.
	 * Uses LatestUpdateQueue which only stores the most recent value,
	 * coalescing rapid updates into a single processing of the latest state.
	 * Safe because lattice values are monotonic (V2 >= V1 implies V1 is subsumed).
	 */
	private final LatestUpdateQueue<ACell> triggerQueue = new LatestUpdateQueue<>();

	/** Maximum encoded body size for one outbound delta or DATA-ahead chunk. */
	private volatile int maxDeltaMessageSize = LatticePropagatorConfig.DEFAULT_MAX_MESSAGE_SIZE;

	/** Maximum combined encoded bodies materialised for one eager delta broadcast. */
	private volatile int maxDeltaBroadcastSize =
		LatticePropagatorConfig.DEFAULT_MAX_DELTA_BROADCAST_SIZE;

	/**
	 * Cursor holding the last value announced to this propagator's store.
	 *
	 * <p>This is the propagator's cached view of what it has published — the
	 * store-backed snapshot it most recently announced. LATTICE_QUERY
	 * responses are served from this cursor, so peers only see data this
	 * propagator has actually committed. NodeServer exposes this view only to
	 * connections assigned to this propagator; reverse DATA_REQUEST resolution
	 * uses the same store. Delta novelty is computed against it.</p>
	 *
	 * <p>Each propagator owns its own announced cursor. This keeps query and data
	 * access scoped to one store. Filtering and store materialisation complete
	 * before this cursor advances.</p>
	 */
	private final Root<ACell> announcedCursor = new Root<>();

	/**
	 * Timestamp of last broadcast. Volatile because explicit standalone publication
	 * and the background propagation worker may both update it.
	 */
	private volatile long lastBroadcastTime = 0L;

	/**
	 * Milliseconds between periodic root announcements, from the group's
	 * configuration.
	 */
	private final long rootAnnouncementInterval;

	/**
	 * Timestamp of the last root announcement, periodic or on demand. Volatile
	 * because an announcement on demand may come from any thread.
	 */
	private volatile long lastRootAnnouncementTime = 0L;

	/**
	 * Count of broadcasts sent. Atomic because both the caller's thread and
	 * the background thread may increment.
	 */
	private final java.util.concurrent.atomic.AtomicLong broadcastCount = new java.util.concurrent.atomic.AtomicLong();

	/**
	 * Count of root announcements sent, periodic or on demand. Atomic because an
	 * announcement on demand may come from any thread.
	 */
	private final java.util.concurrent.atomic.AtomicLong rootAnnouncementCount = new java.util.concurrent.atomic.AtomicLong();

	/**
	 * Serialises this group's serving-store materialisation and announcement
	 * cursor. A propagator never writes a store root.
	 */
	private final Object writeLock = new Object();

	/**
	 * Creates a propagator group with default limits.
	 *
	 * @param store serving store for delta tracking and data resolution
	 * @param connectionManager connection manager for outbound routes
	 */
	public LatticePropagator(AStore store, LatticeConnectionManager connectionManager) {
		this(store,connectionManager,LatticePropagatorConfig.create());
	}

	/**
	 * Creates a propagator group with application-supplied limits. Identity,
	 * admission, projection and application hooks are optional policy configured
	 * through the setters, including while running.
	 *
	 * @param store serving store for delta tracking and data resolution
	 * @param connectionManager connection manager for outbound routes
	 * @param config queue, transport and publication limits
	 */
	public LatticePropagator(AStore store,LatticeConnectionManager connectionManager,
			LatticePropagatorConfig config) {
		if (store == null) throw new IllegalArgumentException("Store must not be null");
		if (connectionManager == null) throw new IllegalArgumentException("ConnectionManager must not be null");
		if (config==null) throw new IllegalArgumentException("Propagation config must not be null");
		this.store = store;
		this.connectionManager = connectionManager;
		this.config=config;
		// Fail while the application is composing the group, before attachment can
		// open any endpoint resource.
		config.getInboundShutdownTimeout();
		this.rootAnnouncementInterval=config.getRootAnnouncementInterval();
		this.maxDeltaMessageSize=config.getMaxDeltaMessageSize();
		this.maxDeltaBroadcastSize=config.getMaxDeltaBroadcastSize();
		connectionManager.setMaxDesiredPeers(config.getMaxDesiredPeers());
		connectionManager.setPeerTargets(config.getAmbientPeers(),config.getActivePeers());
		connectionManager.setKeepAlive(config.getKeepAlive());
		connectionManager.setInboundMessageLimits(
			config.getMaxMessageSize(),config.getMaxTrustedMessageSize());
		connectionManager.setDataRequestLimit(config.getMaxDataRequests());
		connectionManager.bindGroup(this,store);
	}

	/**
	 * Creates a propagator group with a new connection manager and default limits.
	 *
	 * @param store serving store for delta tracking and peer data resolution
	 */
	public LatticePropagator(AStore store) {
		this(store,new LatticeConnectionManager(store),LatticePropagatorConfig.create());
	}

	/**
	 * Creates a propagator group with a new connection manager and
	 * application-supplied limits.
	 *
	 * @param store serving store for delta tracking and peer data resolution
	 * @param config queue, transport and publication limits
	 */
	public LatticePropagator(AStore store,LatticePropagatorConfig config) {
		this(store,new LatticeConnectionManager(store),config);
	}

	/** Observable lifecycle of one propagator group. */
	public enum State {
		/** Constructed and not started. */
		NEW,
		/** Group resources are starting. */
		STARTING,
		/** Group workers are active. */
		RUNNING,
		/** Group resources are shutting down. */
		STOPPING,
		/** Group resources have stopped or failed to start. */
		STOPPED
	}

	/**
	 * One contained propagation-group failure.
	 *
	 * @param sequence monotonically increasing failure sequence
	 * @param operation operation which failed
	 * @param cause contained failure
	 * @param timestamp wall-clock time in milliseconds
	 */
	public record Failure(long sequence,String operation,Throwable cause,long timestamp) {}

	/**
	 * Immutable operational snapshot for one propagator group.
	 *
	 * @param state current lifecycle state
	 * @param failureCount contained failures since construction
	 * @param lastFailure most recent contained failure, or {@code null}
	 */
	public record Status(State state,long failureCount,Failure lastFailure) {
		/**
		 * Returns whether the group's workers are active.
		 *
		 * @return {@code true} while the group is running
		 */
		public boolean isOperational() {
			return state==State.RUNNING;
		}

		/**
		 * Returns whether this group has reported a contained failure.
		 *
		 * @return {@code true} after at least one contained failure
		 */
		public boolean hasFailures() {
			return failureCount>0L;
		}
	}

	/**
	 * Returns the current lifecycle and failure snapshot.
	 *
	 * @return immutable status snapshot
	 */
	public Status getStatus() {
		return status;
	}

	/**
	 * Returns a future for the next contained failure after this call.
	 *
	 * @return next failure signal
	 */
	public CompletableFuture<Failure> nextFailure() {
		return nextFailureFuture;
	}

	private void transition(State state) {
		synchronized (statusLock) {
			Status current=status;
			status=new Status(state,current.failureCount(),current.lastFailure());
		}
		if (state==State.STOPPED) failAnnounceWaits();
	}

	/** Records a contained component failure without throwing into the node host. */
	final void recordFailure(String operation,Throwable cause) {
		if (cause==null) return;
		CompletableFuture<Failure> signal;
		Failure failure;
		synchronized (statusLock) {
			Status current=status;
			Failure previous=current.lastFailure();
			if (previous!=null && previous.cause()==cause
					&& java.util.Objects.equals(previous.operation(),operation)) return;
			long sequence=current.failureCount()+1L;
			failure=new Failure(sequence,operation,cause,Utils.getCurrentTimestamp());
			status=new Status(current.state(),sequence,failure);
			signal=nextFailureFuture;
			nextFailureFuture=new CompletableFuture<>();
		}
		try {
			signal.complete(failure);
		} catch (Throwable observerFailure) {
			Utils.checkRequestFailure(observerFailure);
			// Health observers are application policy too. Reporting degradation must
			// not turn it into a NodeServer failure.
			log.warn("Propagation failure observer failed",observerFailure);
		}
	}

	/**
	 * Attaches this already-configured policy group to its authoritative node.
	 * Attachment supplies only the merge destination and creates the group's own
	 * protocol endpoint; it does not inherit policy from the node.
	 */
	@SuppressWarnings("unchecked")
	void attach(NodeServer<?> node) {
		synchronized (writeLock) {
			if (running) throw new IllegalStateException("Cannot attach a running propagator");
			if (node==null) throw new IllegalArgumentException("Owning node must not be null");
			if (this.node!=null && this.node!=node) {
				throw new IllegalStateException("Propagator is already attached to another node");
			}
			this.node=node;
			if (endpoint==null) endpoint=new LatticeProtocolEndpoint(this,node,config);
			connectionManager.setInboundProbe(endpoint::probe,endpoint::retireConnection);
			endpoint.setTransportSigner(transportSigner);
			endpoint.setApplicationMessageHandler(applicationMessageHandler);
			endpoint.setInboundLatticeListener(inboundLatticeListener);
		}
	}

	// ========== Configuration ==========

	/** Public transport identity used for possession proofs, or null when unconfigured. */
	public AccountKey getTransportKey() {
		synchronized (writeLock) {
			return transportSigner==null?null:transportSigner.getAccountKey();
		}
	}

	/**
	 * Sets the key used by this group's challenge/response endpoint, as
	 * {@link #setTransportSigner} does with a signer for it in the lattice challenge
	 * context.
	 *
	 * @param keyPair transport identity, or {@code null} for unverified outbound routes
	 */
	public void setTransportKeyPair(AKeyPair keyPair) {
		setTransportSigner((keyPair==null)?null
			:ChallengeSigner.create(keyPair,Message.LATTICE_PEER_CHALLENGE_CONTEXT));
	}

	/**
	 * Sets the signer this group proves its transport identity with, for its
	 * challenge/response endpoint and the peers its connection manager dials. The
	 * group holds no key pair, so it can sign challenges and answers and nothing else.
	 * Changes apply to subsequent handshakes; existing routes are not reauthenticated.
	 *
	 * @param signer signer in the lattice challenge context, or {@code null} for
	 *        unverified outbound routes
	 * @throws IllegalArgumentException if the signer is for another challenge context
	 */
	public void setTransportSigner(ChallengeSigner signer) {
		synchronized (writeLock) {
			connectionManager.setChallengeSigner(signer);
			this.transportSigner=signer;
			if (endpoint!=null) endpoint.setTransportSigner(signer);
		}
	}

	/**
	 * Sets the projection applied before this group materialises or broadcasts a view.
	 * Rebuilds an existing view before returning. Failure retains the previous filter
	 * and view. Already transmitted data and cached cells are not revoked.
	 *
	 * @param filter publication projection
	 * @param <V> projected lattice value type
	 */
	@SuppressWarnings("unchecked")
	public <V extends ACell> void setPublicationFilter(LatticeFilter<V> filter) {
		if (filter==null) throw new IllegalArgumentException("Publication filter must not be null");
		try {
			processSnapshot(null,(LatticeFilter<ACell>)filter);
		} catch (IOException e) {
			throw new StoreException("Unable to update propagation view",e);
		}
	}

	/** @return the current access policy for this group */
	public LatticeGroupPolicy getPolicy() {
		return policy;
	}

	/**
	 * Replaces this group's access policy, including for established connections.
	 * Decisions apply to subsequent reads and broadcasts. A push in flight is
	 * checked again before merge. Already queued sends and acquired cells may
	 * remain. Changing policy alone never initiates a handshake or creates a route.
	 *
	 * @param policy new policy, or {@link LatticeGroupPolicy#DEFAULT} to restore the default
	 */
	public synchronized void setPolicy(LatticeGroupPolicy policy) {
		this.policy=java.util.Objects.requireNonNull(policy);
	}

	/** Null permits the read. Both query and hash serving use this same decision. */
	Result readRefusal(AConnection connection) {
		try {
			if (policy.allowsRead(connection==null ? null : connection.getTrustedKey())) return null;
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			recordFailure("read policy",e);
			return Result.error(ErrorCodes.EXCEPTION,"Read policy failed");
		}
		return Result.error(ErrorCodes.TRUST,"Lattice read refused");
	}

	/** Whether the policy refuses a read or a push from a connection that has proved no key. */
	boolean refusesUnverified() {
		try {
			LatticeGroupPolicy current=policy;
			return !current.allowsRead(null) || !current.allowsPush(null);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			recordFailure("access policy",e);
			return true;
		}
	}

	/** A failure for one recipient must not stop publication to the others. */
	boolean allowsUpdates(AccountKey key) {
		try {
			return policy.allowsUpdates(key);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			recordFailure("update policy",e);
			return false;
		}
	}

	boolean shouldAuthenticate(AccountKey claimedKey) {
		try {
			return policy.shouldAuthenticate(claimedKey);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			recordFailure("authentication policy",e);
			return false;
		}
	}

	/**
	 * Sets the handler for complete application messages arriving through this group.
	 *
	 * @param handler application handler, or {@code null} to reject extension messages
	 */
	public void setApplicationMessageHandler(Predicate<Message> handler) {
		synchronized (writeLock) {
			this.applicationMessageHandler=handler;
			if (endpoint!=null) endpoint.setApplicationMessageHandler(handler);
		}
	}

	/**
	 * Sets the post-merge observer for values received through this group.
	 *
	 * @param listener observer, or {@code null} for none
	 */
	public void setInboundLatticeListener(InboundLatticeListener listener) {
		synchronized (writeLock) {
			this.inboundLatticeListener=listener;
			if (endpoint!=null) endpoint.setInboundLatticeListener(listener);
		}
	}

	/**
	 * Sets the observer of connections on which the remote node has proved its key. It
	 * is called once for each inbound connection, with the key, before the connection
	 * becomes a route and before the node learns that it was believed. It decides
	 * nothing: the group's policy says what the node may do, which may be nothing. It
	 * runs on the thread that checked the proof, so it must be quick. A failure is
	 * recorded and changes nothing else.
	 *
	 * @param listener observer, or {@code null} for none
	 */
	public void setInboundAuthenticationListener(BiConsumer<AConnection,AccountKey> listener) {
		this.inboundAuthenticationListener=listener;
	}

	/** Reports a key proved on an inbound connection. */
	void inboundAuthenticated(AConnection connection,AccountKey key) {
		BiConsumer<AConnection,AccountKey> listener=inboundAuthenticationListener;
		if (listener==null) return;
		try {
			listener.accept(connection,key);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			recordFailure("inbound authentication listener",e);
		}
	}

	/**
	 * Selects which challengers to authenticate. A verified connection becomes
	 * a return route automatically only when the group permits updates.
	 *
	 * @param admission keys to admit, or {@code null} to admit none, the default
	 * @deprecated Use {@link LatticeGroupPolicy#withAuthentication} together with
	 * {@link #setPolicy}. A subsequent policy replaces this decision too.
	 */
	@Deprecated
	public synchronized void setChallengerAdmission(Predicate<AccountKey> admission) {
		setPolicy(policy.withAuthentication(admission==null ? key -> false : admission));
	}

	/**
	 * Configures the encoded body limit for outbound delta chunks.
	 *
	 * @param limit maximum encoded bytes per chunk
	 */
	public void setMaxDeltaMessageSize(int limit) {
		if (limit<1 || limit>CPoSConstants.MAX_MESSAGE_LENGTH) {
			throw new IllegalArgumentException("Delta message limit must be between 1 and "
				+CPoSConstants.MAX_MESSAGE_LENGTH+": "+limit);
		}
		this.maxDeltaMessageSize=limit;
		if (maxDeltaBroadcastSize<limit) maxDeltaBroadcastSize=limit;
	}

	/**
	 * Returns the encoded body limit for outbound delta chunks.
	 *
	 * @return maximum encoded bytes per chunk
	 */
	public int getMaxDeltaMessageSize() {
		return maxDeltaMessageSize;
	}

	/**
	 * Configures the total encoded working-set limit for one eager delta.
	 *
	 * @param limit maximum combined encoded bytes
	 */
	public void setMaxDeltaBroadcastSize(int limit) {
		if (limit<maxDeltaMessageSize || limit>CPoSConstants.MAX_MESSAGE_LENGTH) {
			throw new IllegalArgumentException("Delta broadcast limit must be between "
				+maxDeltaMessageSize+" and "+CPoSConstants.MAX_MESSAGE_LENGTH+": "+limit);
		}
		this.maxDeltaBroadcastSize=limit;
	}

	/**
	 * Returns the encoded working-set limit for one eager delta.
	 *
	 * @return maximum combined encoded bytes
	 */
	public int getMaxDeltaBroadcastSize() {
		return maxDeltaBroadcastSize;
	}

	// ========== Accessors ==========

	/**
	 * Returns the connection manager owned by this propagator.
	 *
	 * @return connection manager owned by this group
	 */
	public LatticeConnectionManager getConnectionManager() {
		return connectionManager;
	}

	/**
	 * Returns the serving store owned by this propagator.
	 *
	 * @return serving, acquisition and novelty store
	 */
	public AStore getStore() {
		return store;
	}

	/**
	 * Assigns a physically inbound connection to this propagator group.
	 * Assignment permits this endpoint to process the connection; it does not
	 * authenticate the remote node or add an outbound route.
	 */
	public void attachInboundConnection(AConnection connection) {
		requireEndpoint().attachInbound(connection);
	}

	/**
	 * Assigns a connection and returns its standard lattice message handler.
	 * A listener may wrap the handler to inspect or reject messages before any
	 * acquisition or merge. The wrapper must close this handler on disconnect.
	 * Assignment does not authenticate the remote; a connection's lattice traffic
	 * must belong to at most one propagator. No handler is allocated per message.
	 * The group must be attached to a running node and accepting connections.
	 *
	 * @param connection physical inbound connection
	 * @return handler for this connection, owned by the caller
	 * @throws IllegalArgumentException if the connection is null
	 * @throws IllegalStateException if the group is unattached or not accepting
	 *         connections, or the connection is closed
	 * @see LatticeListener#setConnectionHandler(java.util.function.Function)
	 */
	public convex.net.IncomingHandler accept(AConnection connection) {
		LatticeProtocolEndpoint protocol=requireEndpoint();
		protocol.attachInbound(connection);
		return new convex.net.IncomingHandler() {
			@Override public Predicate<Message> handle(Message message) {
				if (message.getConnection()!=connection) throw new IllegalArgumentException("Message belongs to another connection");
				return protocol.deliver(message);
			}
			@Override public void close() { protocol.removeConnection(connection); }
		};
	}

	/** Returns whether this group owns the supplied physical inbound connection. */
	boolean ownsInboundConnection(AConnection connection) {
		return endpoint!=null && endpoint.ownsInbound(connection);
	}

	/**
	 * Delivers one transport message without blocking the transport event loop.
	 * Custom inbound transports call this only after assigning the message's
	 * physical connection with {@link #attachInboundConnection(AConnection)}.
	 *
	 * @param message inbound message carrying its physical connection
	 * @return backpressure predicate, or {@code null} when delivery was accepted
	 */
	public Predicate<Message> deliverIncomingMessage(Message message) {
		return requireEndpoint().deliver(message);
	}

	/**
	 * Releases all state held by this group for a closed physical connection.
	 * Custom transports must call this when a previously assigned connection
	 * disconnects.
	 *
	 * @param connection disconnected physical connection
	 */
	public void removeInboundConnection(AConnection connection) {
		if (endpoint!=null) endpoint.removeConnection(connection);
	}

	/** Package-visible maintenance hook for deterministic endpoint tests. */
	void sweepClosedInboundConnections() {
		if (endpoint!=null) endpoint.sweepClosedConnections();
	}

	/**
	 * Starts non-blocking possession verification for an assigned inbound
	 * connection. The caller vouches for {@code expectedKey} on this connection; a
	 * P2P node does so when the connection delivers that key's own valid signed
	 * NodeInfo. Desired-peer membership is not required. On success, the full-duplex
	 * socket becomes an authenticated outbound route; callers may await
	 * {@link LatticeConnectionManager#whenInboundConnectionUpgraded(AccountKey)}. A
	 * connection that has closed, as one can just after delivering its last value, is
	 * left alone.
	 *
	 * @param connection assigned physical inbound connection
	 * @param expectedKey expected remote transport key
	 * @throws IllegalStateException if an open connection belongs to another group
	 */
	public void authenticateInboundRoute(AConnection connection,AccountKey expectedKey) {
		requireEndpoint().authenticateInbound(connection,expectedKey);
	}

	/**
	 * Returns the keys this group's inbound connections are being challenged for:
	 * vouched for by {@link #authenticateInboundRoute}, not yet proven. A key leaves
	 * this set once its challenge ends, after a successful one has upgraded the route.
	 *
	 * @return defensive set of claimed keys
	 */
	public Set<AccountKey> getAuthenticatingInboundKeys() {
		LatticeProtocolEndpoint result=endpoint;
		return (result==null)?new HashSet<>():result.authenticatingInboundKeys();
	}

	/**
	 * Returns aggregate ingress counters for this attached policy group.
	 *
	 * @return immutable counter snapshot
	 */
	public InboundStats getInboundStats() {
		LatticeProtocolEndpoint.InboundStats stats=requireEndpoint().getInboundStats();
		return new InboundStats(stats.connections(),stats.messagesReceived(),stats.mergesAccepted(),
			stats.mergesRejected(),stats.decodeErrors());
	}

	/**
	 * Immutable aggregate of connection-scoped ingress counters.
	 *
	 * @param connections connections for which statistics are retained
	 * @param messagesReceived messages accepted by the endpoint dispatcher
	 * @param mergesAccepted complete values accepted at the merge boundary
	 * @param mergesRejected complete values rejected at the merge boundary
	 * @param decodeErrors messages rejected during decoding or acquisition
	 */
	public record InboundStats(long connections,long messagesReceived,long mergesAccepted,
		long mergesRejected,long decodeErrors) {}

	/**
	 * Returns aggregate inbound queue and backpressure statistics for this attached
	 * policy group.
	 *
	 * @return immutable queue snapshot
	 */
	public InboundQueueStats getInboundQueueStats() {
		FairInboundQueue.QueueSnapshot stats=requireEndpoint().getInboundQueueStats();
		return new InboundQueueStats(stats.queuedMessages(),stats.queuedBytes(),
			stats.maxObservedMessages(),stats.maxObservedBytes(),stats.backpressured(),
			stats.activeConnections());
	}

	/**
	 * Returns per-connection ingress and queue statistics for one connection in this
	 * attached policy group.
	 *
	 * @param connection physical connection to inspect
	 * @return immutable per-connection statistics snapshot
	 */
	public ConnectionInboundStats getInboundConnectionStats(AConnection connection) {
		LatticeProtocolEndpoint.ConnectionInboundStats stats=
			requireEndpoint().getInboundConnectionStats(connection);
		return new ConnectionInboundStats(stats.messagesReceived(),stats.mergesAccepted(),
			stats.mergesRejected(),stats.decodeErrors(),stats.backpressured(),
			stats.queuedMessages(),stats.queuedBytes(),stats.maxObservedMessages(),
			stats.maxObservedBytes());
	}

	/**
	 * Immutable aggregate of inbound fair-queue occupancy and backpressure counters.
	 *
	 * @param queuedMessages messages currently queued across all connections
	 * @param queuedBytes encoded bytes currently queued across all connections
	 * @param maxObservedMessages peak queued message count observed
	 * @param maxObservedBytes peak queued encoded bytes observed
	 * @param backpressured non-blocking offers refused due to per-connection or global limits
	 * @param activeConnections connections currently holding queued messages
	 */
	public record InboundQueueStats(int queuedMessages,long queuedBytes,int maxObservedMessages,
		long maxObservedBytes,long backpressured,int activeConnections) {}

	/**
	 * Immutable per-connection ingress and fair-queue statistics.
	 *
	 * @param messagesReceived messages dispatched from this connection
	 * @param mergesAccepted complete lattice values accepted from this connection
	 * @param mergesRejected values rejected from this connection
	 * @param decodeErrors malformed messages from this connection
	 * @param backpressured non-blocking offers refused for this connection
	 * @param queuedMessages messages currently queued for this connection
	 * @param queuedBytes encoded bytes currently queued for this connection
	 * @param maxObservedMessages peak queued message count observed for this connection
	 * @param maxObservedBytes peak queued encoded bytes observed for this connection
	 */
	public record ConnectionInboundStats(long messagesReceived,long mergesAccepted,
		long mergesRejected,long decodeErrors,long backpressured,int queuedMessages,
		long queuedBytes,int maxObservedMessages,long maxObservedBytes) {}

	/** Synchronous protocol hook retained for deterministic package tests. */
	void handleIncomingMessage(Message message) {
		requireEndpoint().handle(message);
	}

	/** Delivers reverse traffic from an admitted outbound route as the connection manager does, for package tests. */
	Predicate<Message> receiveFromManagedOutbound(Convex peer,Message message) {
		return requireEndpoint().receiveFromManagedOutbound(peer,message);
	}

	private LatticeProtocolEndpoint requireEndpoint() {
		LatticeProtocolEndpoint result=endpoint;
		if (result==null) throw new IllegalStateException("Propagator is not attached to a NodeServer");
		return result;
	}

	// ========== Peer Management ==========

	/**
	 * Submits an existing outbound peer client for admission under a known
	 * identity. The connection manager applies challenge policy and binds admitted
	 * data access to this group's serving store.
	 *
	 * @param peerKey expected remote node key
	 * @param peer connected client to admit
	 * @return future completed with the admitted client after any required identity
	 *         challenge, or exceptionally when admission fails
	 */
	public CompletableFuture<Convex> addPeer(AccountKey peerKey, Convex peer) {
		return connectionManager.addPeer(peerKey, peer);
	}

	/**
	 * Removes a peer by identity, closing the connection if active.
	 *
	 * @param peerKey remote node key
	 */
	public void removePeer(AccountKey peerKey) {
		connectionManager.removePeer(peerKey);
	}

	/**
	 * Returns a snapshot of admitted manager-owned outbound clients. Upgraded
	 * listener-owned routes are not represented as {@link Convex} clients.
	 *
	 * @return defensive copy of the peer set
	 */
	public Set<Convex> getPeers() {
		return connectionManager.getPeers();
	}

	/**
	 * Returns whether this group's workers are active.
	 *
	 * @return {@code true} while the group is running
	 */
	public boolean isRunning() { return running; }

	/**
	 * Returns the number of delta broadcast sequences initiated since start.
	 *
	 * @return initiated delta broadcast count
	 */
	public long getBroadcastCount() { return broadcastCount.get(); }

	/**
	 * Returns the latest store-backed view served by this group.
	 *
	 * @return last announced value, or {@code null} before the first announcement
	 */
	public ACell getLastAnnouncedValue() { return announcedCursor.get(); }

	/**
	 * Future completing with the next value announced by this propagator, whatever
	 * it is. Capture it <em>before</em> triggering the change. An announcement
	 * already in progress completes it, possibly with an older value; to wait for a
	 * particular state, use {@link #whenAnnounced(Predicate)}. Completes, like
	 * {@code whenAnnounced}, once the value is served and its broadcast queued.
	 *
	 * @return future for the next announced store-backed value
	 */
	public CompletableFuture<ACell> nextAnnounce() { return nextAnnounceFuture; }

	/**
	 * Future completing with a value this group has announced that satisfies the
	 * condition: the latest announced value if it already does, otherwise the first
	 * later one that does. Each announced value is tested; consecutive updates may
	 * coalesce, so test for the state wanted rather than for one exact value.
	 *
	 * <p>Completes only once that value is served from this group's store and its
	 * delta broadcast, if the group has routes, is queued, so
	 * {@link #getBroadcastCount()} and the served view already include it. Delivery
	 * to peers is not implied.</p>
	 *
	 * <p>The condition runs on the announcing thread, which may hold the host's
	 * publication lock: keep it to a quick, non-blocking test. A condition that
	 * throws fails this future only. A wait still pending when the group stops fails;
	 * cancel the future to stop waiting earlier.</p>
	 *
	 * @param condition test of an announced value
	 * @return future for the first announced value satisfying the condition
	 */
	public CompletableFuture<ACell> whenAnnounced(Predicate<? super ACell> condition) {
		if (condition==null) throw new IllegalArgumentException("Condition must not be null");
		AnnounceWait wait=new AnnounceWait(condition,new CompletableFuture<>());
		ACell current;
		synchronized (announceWaits) {
			announceWaits.add(wait);
			current=completedAnnounce;
		}
		wait.future.whenComplete((value,error) -> {
			synchronized (announceWaits) { announceWaits.remove(wait); }
		});
		if (current!=null) wait.offer(current);
		// After registering, so a stop between the two still fails this wait
		if (getStatus().state()==State.STOPPED) wait.fail();
		return wait.future;
	}

	/**
	 * Future completing with the latest value this group has announced, or the
	 * first one if it has announced none yet, as {@link #whenAnnounced(Predicate)}
	 * does with a condition every value satisfies.
	 *
	 * @return future for an announced value
	 */
	public CompletableFuture<ACell> whenAnnounced() {
		return whenAnnounced(value -> true);
	}

	/** A pending {@link #whenAnnounced(Predicate)}. */
	private record AnnounceWait(Predicate<? super ACell> condition,CompletableFuture<ACell> future) {
		void offer(ACell value) {
			if (future.isDone()) return;
			boolean matched;
			try {
				matched=condition.test(value);
			} catch (Throwable e) {
				// The caller's condition failed: that fails the caller's wait alone
				Utils.checkRequestFailure(e);
				future.completeExceptionally(e);
				return;
			}
			if (matched) future.complete(value);
		}

		void fail() {
			future.completeExceptionally(new IllegalStateException("Propagator group stopped"));
		}
	}

	/** Records an announcement whose broadcast is queued, and offers it to pending waits. */
	private void completeAnnounce(long sequence,ACell value) {
		List<AnnounceWait> waiting;
		synchronized (announceWaits) {
			// Announcements complete outside the publication lock, possibly out of order
			if (sequence>completedSequence) {
				completedSequence=sequence;
				completedAnnounce=value;
			}
			if (announceWaits.isEmpty()) return;
			waiting=List.copyOf(announceWaits);
		}
		for (AnnounceWait wait:waiting) wait.offer(value);
	}

	/** Fails waits still pending once the group has stopped. */
	private void failAnnounceWaits() {
		List<AnnounceWait> waiting;
		synchronized (announceWaits) {
			waiting=List.copyOf(announceWaits);
		}
		for (AnnounceWait wait:waiting) wait.fail();
	}

	/**
	 * Future for the next announce. Swapped under {@link #writeLock} in
	 * {@link #processSnapshot}, completed outside it (dependent actions must
	 * not run while holding the pipeline lock).
	 */
	private volatile CompletableFuture<ACell> nextAnnounceFuture = new CompletableFuture<>();

	/** Pending {@link #whenAnnounced(Predicate)} waits; also guards the two fields below. */
	private final ArrayList<AnnounceWait> announceWaits=new ArrayList<>();

	/** Latest announced value whose broadcast is queued, or null before the first. */
	private ACell completedAnnounce;
	private long completedSequence;

	/** Orders announcements; guarded by {@link #writeLock}. */
	private long announceSequence;
	/**
	 * Cursor holding the last value announced by this propagator. See
	 * {@link #announcedCursor} for ownership and security semantics.
	 *
	 * @return announced-value cursor
	 */
	public Root<ACell> getAnnouncedCursor() { return announcedCursor; }
	/**
	 * Returns the wall-clock time of this group's last delta broadcast.
	 *
	 * @return epoch time in milliseconds, or zero before the first broadcast
	 */
	public long getLastBroadcastTime() { return lastBroadcastTime; }

	/**
	 * Returns the wall-clock time of this group's last root announcement, periodic
	 * or on demand.
	 *
	 * @return epoch time in milliseconds, or zero before the first announcement
	 */
	public long getLastRootAnnouncementTime() { return lastRootAnnouncementTime; }

	/**
	 * Returns the number of root announcements sent, periodic or on demand.
	 *
	 * @return root-announcement count
	 */
	public long getRootAnnouncementCount() { return rootAnnouncementCount.get(); }

	/**
	 * Returns the time between this group's periodic root announcements, set by
	 * {@link LatticePropagatorConfig#ROOT_ANNOUNCEMENT_INTERVAL}.
	 *
	 * @return interval in milliseconds, or zero when the group never announces on a timer
	 */
	public long getRootAnnouncementInterval() { return rootAnnouncementInterval; }

	// ========== Lifecycle ==========

	/**
	 * Starts this group's connection manager, protocol endpoint and publication
	 * worker. Attached groups are normally started by their {@link NodeServer}.
	 */
	public void start() {
		if (running) {
			log.warn("LatticePropagator already running");
			return;
		}

		transition(State.STARTING);
		LatticeProtocolEndpoint protocol=endpoint;
		try {
			if (protocol!=null) {
				connectionManager.setPeerMessageDelivery((peer,message) ->
					protocol.receiveFromManagedOutbound(peer,message));
			}
			connectionManager.start();
			if (protocol!=null) protocol.start();

			triggerQueue.open();
			running = true;
			lastBroadcastTime = 0L;
			lastRootAnnouncementTime = 0L;
			broadcastCount.set(0L);

			propagationThread = new Thread(this::propagationLoop, "Lattice propagator thread");
			propagationThread.setDaemon(true);
			propagationThread.start();
		} catch (RuntimeException | Error failure) {
			running=false;
			recordFailure("launch",failure);
			Cleanup cleanup=new Cleanup();
			if (protocol!=null) cleanup.run(protocol::close);
			cleanup.run(connectionManager::close);
			cleanup.run(() -> transition(State.STOPPED));
			try {
				cleanup.finish(IOException.class);
			} catch (Throwable cleanupFailure) {
				// The launch failure stays primary
				failure.addSuppressed(cleanupFailure);
			}
			throw failure;
		}

		transition(State.RUNNING);
		log.debug("LatticePropagator started");
	}

	/**
	 * Triggers a final value and shuts down gracefully.
	 *
	 * <p>The propagator processes any remaining queued values (including the
	 * final value if non-null) before stopping, then waits for the resulting
	 * broadcasts to be written to its routes before closing them. This is the only
	 * blocking handoff in the group. Both waits share the group's shutdown timeout;
	 * delivery to peers stays best effort.</p>
	 *
	 * @param finalValue final value to process before stopping, or {@code null}
	 */
	public void triggerAndClose(ACell finalValue) {
		transition(State.STOPPING);
		Cleanup cleanup=new Cleanup();
		if (!running && propagationThread == null) {
			cleanup.run(() -> closeRoutes(0L));
			transition(State.STOPPED);
			cleanup.finish();
			return;
		}
		long timeout=config.getInboundShutdownTimeout();
		long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeout);

		synchronized (triggerQueue) {
			// Seal ordinary offers before the final drain. A notification already
			// holding a node snapshot must not enqueue after shutdown has finished.
			running = false;
			if (finalValue != null) triggerQueue.offer(finalValue);
			// Wakes a waiting worker. Never interrupt it: it may be inside store
			// I/O, and NIO closes an interrupted thread's file channel for every
			// user of the store (#776).
			triggerQueue.close();
		}

		if (propagationThread != null) {
			// An interrupt does not cut the drain short: it is restored once the wait is over
			if (!ThreadUtils.joinUninterruptibly(propagationThread,
					Duration.ofNanos(Math.max(0L,deadline-System.nanoTime())))) {
				log.warn("LatticePropagator thread did not drain within timeout, leaving it to finish");
			}
			propagationThread = null;
		}

		// Drain any values the loop did not consume. The loop's exit check
		// (running || !queue.isEmpty()) can observe running==false before the
		// final value above lands in the queue, and exit without processing it —
		// which would silently lose the last writes on a clean shutdown.
		// processSnapshot is callable from any thread (serialised by writeLock),
		// so this drain is safe even if the thread had to be abandoned after the
		// join timeout.
		cleanup.run(this::drainTriggerQueue);

		// Let the final broadcasts leave: closing a route discards what it still queues
		cleanup.run(() -> closeRoutes(Math.max(0L,
			TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime()))));

		transition(State.STOPPED);
		log.debug("LatticePropagator closed (sent {} delta broadcasts, {} root announcements)",
			broadcastCount, rootAnnouncementCount);
		cleanup.finish();
	}

	private void drainTriggerQueue() {
		ACell remaining;
		while ((remaining = triggerQueue.poll()) != null) {
			processSnapshotSafe(remaining);
		}
	}

	/**
	 * Drains ingress and publication work and closes this group's inbound sockets
	 * and outbound routes. Stores remain caller-owned. To also remove the group
	 * from its node's lifecycle and notifications, use
	 * {@link NodeServer#removePropagator(LatticePropagator)}.
	 */
	@Override
	public void close() {
		Cleanup cleanup=new Cleanup();
		// Stop admitting protocol work and drain what was accepted, while the
		// publication worker still runs so those merges are announced. Established
		// inbound sockets stay open until final broadcasts are written to them.
		cleanup.run(this::stopEndpointIngress);
		cleanup.run(() -> triggerAndClose(null));
		cleanup.run(this::closeEndpointConnections);
		cleanup.finish();
	}

	private void stopEndpointIngress() {
		if (endpoint==null) return;
		try {
			endpoint.stopIngress();
		} catch (IOException e) {
			recordFailure("ingress shutdown",e);
			log.warn("Unable to drain propagation protocol endpoint cleanly",e);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			recordFailure("ingress shutdown",e);
			log.warn("Unable to stop propagation protocol endpoint cleanly",e);
		}
	}

	private void closeEndpointConnections() {
		if (endpoint==null) return;
		try {
			endpoint.closeInboundConnections();
		} catch (IOException e) {
			recordFailure("ingress shutdown",e);
			log.warn("Unable to close propagation inbound connections cleanly",e);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			recordFailure("ingress shutdown",e);
			log.warn("Unable to close propagation inbound connections cleanly",e);
		}
	}

	/**
	 * Closes manager-owned routes, even when the group was never started, once their
	 * sent messages are written or the timeout passes.
	 */
	private void closeRoutes(long timeout) {
		try {
			connectionManager.close(timeout);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			recordFailure("route shutdown",e);
			log.warn("Unable to close propagation routes cleanly",e);
		}
	}

	// ========== Trigger API ==========

	/**
	 * Triggers processing of the given lattice value.
	 *
	 * <p>Non-blocking: the value is queued and processed by the background thread.
	 * Uses LatestUpdateQueue which automatically coalesces rapid triggers —
	 * safe because lattice values are monotonic (V2 >= V1 implies V1 is subsumed).</p>
	 *
	 * @param value lattice value to process; {@code null} is ignored
	 */
	public void triggerBroadcast(ACell value) {
		if (value == null) return;
		synchronized (triggerQueue) {
			if (!running) return;
			triggerQueue.offer(value);
		}
	}

	// ========== Propagation Loop ==========

	/**
	 * Main propagation loop. Processes authoritative node notifications from the
	 * trigger queue through this group's projection, materialisation and broadcast.
	 *
	 * <p>When {@code running} is false, switches to drain mode: processes
	 * remaining queued values without waiting, then exits.
	 */
	private void propagationLoop() {
		try {
			while (running || !triggerQueue.isEmpty()) {
				try {
					ACell value;
					if (running) {
						// A timed poll even with announcements off: closing the queue ends it
						long wait=(rootAnnouncementInterval>0) ? rootAnnouncementInterval : Long.MAX_VALUE;
						value = triggerQueue.poll(wait, TimeUnit.MILLISECONDS);
					} else {
						// Drain mode: non-blocking poll, exit when empty
						value = triggerQueue.poll();
						if (value == null) break;
					}

					if (value != null) {
						processSnapshotSafe(value);
					}

					// Periodic root announcement only while running
					if (running) {
						maybeAnnounceRoot(Utils.getCurrentTimestamp());
					}

				} catch (InterruptedException e) {
					// Drain remaining items before exiting
					ACell remaining;
					while ((remaining = triggerQueue.poll()) != null) {
						processSnapshotSafe(remaining);
					}
					break;
				} catch (Throwable e) {
					Utils.checkRequestFailure(e);
					log.warn("Unexpected propagation loop failure: {}: {}",e.getClass().getSimpleName(),e.getMessage());
					log.debug("Propagation loop failure",e);
					if (!running) break;
				}
			}
		} catch (Error e) {
			// A failure of the JVM itself: stop publishing, and say so
			log.error("Propagation group stopped publishing",e);
			recordFailure("publication processing",e);
		}
		log.debug("LatticePropagator loop ended");
	}

	/**
	 * Publishes one value as {@link #processSnapshot} does, recording a failure as this
	 * group's instead of throwing it, unless it is a failure of the JVM itself.
	 */
	private void processSnapshotSafe(ACell value) {
		try {
			processSnapshot(value);
		} catch (Throwable e) {
			// A failure publishing one value belongs to this policy group. It must never
			// terminate NodeServer publication or another propagator's worker.
			Utils.checkRequestFailure(e);
			recordFailure("publication",e);
			log.warn("Isolated propagation policy failure: {}: {}",e.getClass().getSimpleName(),e.getMessage());
			log.debug("Propagation policy failure",e);
		}
	}

	/**
	 * Processes one published root through this group's output pipeline:
	 * <ol>
	 *   <li>Project the value through this group's publication filter</li>
	 *   <li>Announce it to the serving store and collect novelty</li>
	 *   <li>Broadcast a best-effort delta to the group's routes</li>
	 * </ol>
	 *
	 * <p>The value is replicated exactly as given: the host's applications have
	 * already merged it, and a propagator performs no merge of its own. Announcement
	 * always runs so that served references are store-backed. Network encoding and
	 * queuing are best effort.</p>
	 *
	 * <p>Callable directly for deterministic tests. Attached nodes normally schedule
	 * it on this group's worker using {@link #triggerBroadcast(ACell)}. Calls are
	 * serialised by {@link #writeLock}.</p>
	 *
	 * @param value published root to process; must not be {@code null}
	 * @return announced store-backed value
	 * @throws IOException if announcement fails
	 */
	public ACell processSnapshot(ACell value) throws IOException {
		return processSnapshot(value,null);
	}

	/** A replacement filter reprojects the latest source under the same publication lock. */
	private ACell processSnapshot(ACell value,LatticeFilter<ACell> replacement) throws IOException {
		CompletableFuture<ACell> announceFuture;
		long sequence;
		synchronized (writeLock) {
			if (replacement!=null) {
				value=lastSource;
				if (value==null) {
					filter=replacement;
					return null;
				}
			}
			ACell source=value;
			// Projection precedes every outbound operation.
			value = (replacement==null?filter:replacement).filter(value);
			if (value == null) throw new IllegalArgumentException("Lattice filter returned null");

			// 1. Announce to store (writes cells, collects novelty for delta)
			// An authenticated inbound connection upgraded to an outbound route is a route
			// like any other; getPeers() alone misses a group whose only peer dialled in.
			boolean hasPeers=connectionManager.hasPropagationRoutes();
			NoveltyCollector noveltyCollector=hasPeers
				?new NoveltyCollector(maxDeltaBroadcastSize):null;
			value = Cells.announce(value, noveltyCollector, store);

			// The store-backed root becomes externally visible before best-effort network
			// encoding. A failed delta must therefore still be eligible for periodic
			// root announcement and must still complete the caller's publication future.
			lastSource=source;
			if (replacement!=null) filter=replacement;
			// The cursor holds the cells this store returned. Announcing an equal value
			// again is not a write, so the cursor switches to its cells as a persist does.
			ACell announced=value;
			announcedCursor.set(announced);
			announcedCursor.persist(new Persister() {
				@SuppressWarnings("unchecked")
				@Override
				public <T extends ACell> T persist(T held) {
					return Cells.equals(held,announced)?(T)announced:held;
				}
			});
			announceFuture = nextAnnounceFuture;
			nextAnnounceFuture = new CompletableFuture<>();
			sequence = ++announceSequence;

			// 2. Broadcast to peers. Background triggers are already coalesced by
			// LatestUpdateQueue; an explicitly processed snapshot must not be dropped.
			if (hasPeers) {
				try {
					broadcastDelta(value,noveltyCollector.getCells());
				} catch (RuntimeException e) {
					log.warn("Unable to encode or queue lattice delta; periodic root announcement will retry",e);
				}
			}
		}
		completeAnnounce(sequence,value);
		announceFuture.complete(value);
		return value;
	}

	/** Sends one bounded delta, or DATA-ahead chunks followed by a root announcement. */
	private void broadcastDelta(ACell value, ArrayList<ACell> novelty) {
		// Embedded cells already travel inside their nearest non-embedded parent and
		// are invalid as trailing multi-cell children.
		novelty.removeIf(ACell::isEmbedded);
		if (!value.isEmbedded()
				&& (novelty.isEmpty() || !novelty.get(novelty.size() - 1).equals(value))) {
			novelty.add(value);
		}

		AVector<ACell> emptyPath = Vectors.empty();
		AVector<?> payload = Vectors.create(MessageTag.LATTICE_VALUE,emptyPath,value);
		Message rootMessage = Message.create(MessageType.LATTICE_VALUE, payload, payload.getEncoding());
		if (rootMessage.getMessageData().count()>maxDeltaMessageSize) {
			log.warn("Lattice root announcement exceeds delta message limit of {} bytes; "
				+"the periodic root announcement will recover",maxDeltaMessageSize);
			return;
		}
		ArrayList<ACell> delta = new ArrayList<>(novelty.size()+1);
		delta.addAll(novelty);
		delta.add(payload);

		List<Message> messages;
		if (Format.getDeltaEncodingLength(delta)<=maxDeltaMessageSize) {
			Blob deltaData=Format.encodeDelta(delta,maxDeltaMessageSize);
			messages=List.of(Message.create(MessageType.LATTICE_VALUE,payload,deltaData));
		} else {
			try {
				long dataBudget=maxDeltaBroadcastSize-rootMessage.getMessageData().count();
				messages=(dataBudget>0)
					?new ArrayList<>(Message.createDataMessages(
						novelty,maxDeltaMessageSize,dataBudget))
					:new ArrayList<>();
				messages.add(rootMessage);
			} catch (IllegalArgumentException e) {
				// A single non-embedded cell may exceed an application-selected chunk
				// limit. Announce the root only and let the receiver pull that branch.
				messages=List.of(rootMessage);
			}
		}

		connectionManager.broadcastSequence(messages);
		lastBroadcastTime = Utils.getCurrentTimestamp();
		broadcastCount.incrementAndGet();
	}

	// ========== Root Announcement ==========

	/**
	 * Announces this group's root to every route now, changed or not: the last value
	 * announced into its serving store, top cell only. A peer whose copy differs
	 * fetches the cells it lacks by hash; a peer that already holds it merges
	 * nothing. The periodic announcement calls this, and an announcement made here
	 * restarts its interval. It may be called from any thread and never waits on the
	 * network.
	 *
	 * @return number of routes the announcement was queued to; zero when the group
	 *         has no routes or has announced nothing into its store yet
	 */
	public int announceRoot() {
		if (!connectionManager.hasPropagationRoutes()) return 0;
		Message message = createRootAnnouncement();
		if (message == null) return 0;
		int routes = connectionManager.broadcast(message);
		lastRootAnnouncementTime = Utils.getCurrentTimestamp();
		rootAnnouncementCount.incrementAndGet();
		log.debug("Sent root announcement ({} bytes) to {} routes", message.getMessageData().count(), routes);
		return routes;
	}

	/** Announces the root once the interval has passed since the last announcement. */
	private void maybeAnnounceRoot(long currentTime) {
		if (rootAnnouncementInterval==0) return;
		if (currentTime-lastRootAnnouncementTime < rootAnnouncementInterval) return;
		try {
			announceRoot();
		} catch (Exception e) {
			log.warn("Error during root announcement", e);
		}
	}

	/**
	 * Creates a root announcement for the last value successfully announced to this
	 * propagator's serving store. A triggered value is deliberately not externally
	 * visible until {@link Cells#announce(ACell, Consumer, AStore)} has completed.
	 */
	Message createRootAnnouncement() {
		ACell value = announcedCursor.get();
		if (value == null) return null;
		AVector<ACell> emptyPath = Vectors.empty();
		AVector<?> payload = Vectors.create(MessageTag.LATTICE_VALUE,emptyPath,value);
		// The value may be encoded as an indirect ref; DATA_REQUEST resolution is
		// safe because announcedCursor advances only after the store is populated.
		return Message.create(MessageType.LATTICE_VALUE, payload, payload.getEncoding());
	}

	/** Sends the latest announced root as a confirmed push. See {@link #pushPath}. */
	public CompletableFuture<Result> push(Convex peer) {
		return pushPath(peer);
	}

	/**
	 * Sends one value from the latest projected, store-backed view to the same
	 * remote path. The caller chooses the recipient explicitly. The automatic
	 * update rule does not apply. The receiving group still admits the push, and
	 * any requests for missing cells are subject to this group's read policy.
	 *
	 * @param peer client to send to, managed by this group for missing-cell recovery
	 * @param path keys from the announced root, empty for the whole view
	 * @return the receiver's result, or a local {@code :MISSING} without sending
	 *         if the selected value is absent or nil
	 */
	public CompletableFuture<Result> pushPath(Convex peer,ACell... path) {
		if (peer==null) return CompletableFuture.failedFuture(new IllegalArgumentException("Peer cannot be null"));
		ACell value=RT.getIn(announcedCursor.get(),path);
		if (value==null) {
			return CompletableFuture.completedFuture(Result.error(ErrorCodes.MISSING,"No announced value at path"));
		}
		return connectionManager.withPeer(peer.getVerifiedPeer(),true,
			() -> LatticeTransfer.pushPublished(peer,value,path,maxDeltaMessageSize));
	}

	// ========== Pull (Fetch from Peers) ==========

	/**
	 * Pulls the latest lattice value from a specific peer into this propagator's store.
	 *
	 * <p>Sends a LATTICE_QUERY to the peer, acquires the full value tree into
	 * this propagator's store via {@link Convex#acquire}, then returns that
	 * store-backed value to the caller.</p>
	 *
	 * <p>This method deliberately performs no merge, root publication or broadcast.
	 * The acquired value must go through {@link NodeServer} to the host, whose
	 * applications merge it, before anything is re-propagated. Persisting the raw
	 * peer value here could demote a root already dominating it.</p>
	 *
	 * @param peer manager-owned peer client to query
	 * @return future completing with the acquired value
	 */
	public CompletableFuture<ACell> pull(Convex peer) {
		return pullPath(peer);
	}

	/**
	 * Pulls one path of a peer's latest lattice value into this propagator's
	 * store. Path selection scopes transfer and storage work; it is not an
	 * access-control boundary.
	 *
	 * <p>The caller must not mutate {@code path} while the returned operation is
	 * outstanding.</p>
	 *
	 * @param peer manager-owned peer client to query
	 * @param path path within the peer's announced lattice value; empty selects the root
	 * @return future completing with the acquired value, or {@code null} when absent;
	 *         it fails as {@link #pullPath(Convex, boolean, ACell...)} describes
	 */
	public CompletableFuture<ACell> pullPath(Convex peer, ACell... path) {
		return pullPath(peer,false,path);
	}

	/**
	 * Pulls one path as {@link #pullPath(Convex, ACell...)} does. Background pulls
	 * retain outstanding work but do not earn active-peer priority.
	 *
	 * <p>The future fails with a checked exception for an outcome of normal operation:
	 * {@link PeerConnectionException} if the peer is not connected,
	 * {@link ResultException} if the peer answers with an error or the request fails,
	 * as when the connection closes or the reply does not arrive within the client's
	 * timeout, {@link BadFormatException} if the peer's value or the cells it supplies
	 * are not valid, and {@link java.util.concurrent.TimeoutException} if missing cells
	 * are not acquired in time. It fails with an unchecked exception only for a fault, and
	 * is cancelled if the work is abandoned. No thread waits for the peer.</p>
	 */
	public CompletableFuture<ACell> pullPath(Convex peer,boolean background,ACell... path) {
		if (peer == null) {
			return CompletableFuture.failedFuture(new IllegalArgumentException("Peer cannot be null"));
		}
		return connectionManager.withPeer(peer.getVerifiedPeer(),!background,
			() -> LatticeTransfer.pullPath(peer,store,path));
	}

	/**
	 * Acquires a value over the group's authenticated inbound route, subject to
	 * its admission policy. Like {@link #pullPath(Convex, ACell...)}, this
	 * returns untrusted data. The caller supplies the validating merge.
	 * @param key authenticated node
	 * @param path path in its announced view
	 * @return acquired value or null for an absent path
	 */
	public CompletableFuture<ACell> pullInboundPath(AccountKey key,ACell... path) {
		return requireEndpoint().pullInboundPath(key,path);
	}

	/**
	 * Pulls the latest lattice value from all admitted manager-owned peer clients.
	 *
	 * <p>Sends LATTICE_QUERY to each connected peer in parallel, acquires their
	 * values into this propagator's store. The returned values remain unmerged;
	 * {@link NodeServer} hands them to the host and its applications.</p>
	 *
	 * @return future containing all acquired values when every pull is complete
	 */
	public CompletableFuture<List<ACell>> pullAll() {
		Set<Convex> peerSet = connectionManager.getPeers();
		if (peerSet.isEmpty()) {
			return CompletableFuture.completedFuture(List.of());
		}

		List<CompletableFuture<ACell>> futures = new ArrayList<>();
		for (Convex peer : peerSet) {
			if (peer != null && peer.isConnected()) {
				futures.add(pull(peer));
			}
		}

		if (futures.isEmpty()) {
			return CompletableFuture.completedFuture(List.of());
		}

		return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
			.thenApply(v -> {
				List<ACell> acquired = new ArrayList<>(futures.size());
				for (CompletableFuture<ACell> future : futures) {
					acquired.add(future.join());
				}
				return acquired;
			});
	}
}
