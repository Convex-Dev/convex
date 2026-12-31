package convex.node;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.api.Convex;
import convex.core.Result;
import convex.core.data.ACell;
import convex.core.data.AccountKey;
import convex.core.exceptions.StoreException;
import convex.core.lang.RT;
import convex.core.store.AStore;
import convex.core.util.Cleanup;
import convex.core.util.Utils;
import convex.lattice.LatticeHost;
import convex.lattice.cursor.AForkableCursor;
import convex.net.PeerConnectionException;
import convex.net.RequestFailures;

/**
 * Replicates one host's published root.
 *
 * <p>{@code NodeServer} is replication only. It hands incoming values to its
 * {@link LatticeHost}, which delegates them to the applications configured to
 * receive them, and it publishes the host's root to its propagator groups. It
 * holds no lattice, no merge policy and no applications of its own: assemble the
 * host and its applications first, for example with {@link RelayHost}, then
 * construct the node from the host. The host owns retention and durability;
 * the node owns replication notification. It does not own peer sets, connection
 * trust, protocol decoding, missing-cell acquisition, publication filtering,
 * sockets or transport lifecycle. Those are policies and
 * resources of {@link LatticePropagator} and application-owned transports such as
 * {@link LatticeListener}.</p>
 *
 * <p>The calling application explicitly adds each
 * propagator with {@link #addPropagator(LatticePropagator)}.
 * Attaching connects the group to this node for publication and inbound
 * delivery. It does not copy a transport key or filters into the group. A node
 * with no propagators is a valid local, store-backed node. Groups may be added,
 * configured and removed while running.</p>
 *
 * <p>The calling application separately owns transport composition. It may
 * register one or more attached groups with a shared {@link LatticeListener},
 * give groups independent transports, or run this node without networking.
 * Transports must be closed before this server so no new ingress reaches groups
 * while they drain.</p>
 *
 * <p><b>Threading.</b> Lifecycle calls take no lock. The application launches,
 * closes, and adds or removes groups from management code, one call after another,
 * never from a group's message handler or a publication callback; a lifecycle call
 * made while launch runs fails. Host syncs, inbound deliveries and pulls may run on
 * any thread.</p>
 *
 * <p><b>Failure isolation.</b> Host-root publication is the mandatory part of a
 * host sync. Propagator initialisation, notification, worker and shutdown
 * failures are contained and logged independently; one propagator group
 * cannot fail a host sync or another group. Only
 * failures of the node store are surfaced by this class; transport failures
 * remain visible to their application owner.</p>
 *
 * @param <V> host root value type
 */
public class NodeServer<V extends ACell> implements Closeable {

	private static final Logger log=LoggerFactory.getLogger(NodeServer.class);

	private final RequestFailures mergeFailures=new RequestFailures(log);
	private final AStore store;
	private final NodeConfig config;
	private final AForkableCursor<V> cursor;
	private final LatticeHost<V> host;
	/** Immutable snapshots let publication proceed independently of group removal. */
	private volatile List<LatticePropagator> propagators=List.of();
	private final Set<LatticePropagator> attachedPropagators=ConcurrentHashMap.newKeySet();

	private final Function<V,V> publisher=this::publishApplicationRoot;

	/** Complete lifecycle for resources owned by the node host. */
	enum LifecycleState {
		NEW, STARTING, RUNNING, STOPPING, STOPPED
	}

	private volatile LifecycleState lifecycleState=LifecycleState.NEW;

	/**
	 * Replicates an already-assembled host. Its state, policy and applications
	 * remain as supplied; launch does not reload the store. Open or create the host
	 * and configure its applications first; {@link RelayHost} assembles the common
	 * case of a host with one live application over a whole lattice. The node
	 * installs its publication pipeline at launch and owns attached propagation
	 * resources, not the store. Closing or failed launch detaches its publication
	 * callback, leaving the host available for local use or another server.
	 *
	 * @param host assembled host with a non-null cell store
	 * @param config node transport configuration, or {@code null} for defaults
	 */
	public NodeServer(LatticeHost<V> host,NodeConfig config) {
		this.host=Objects.requireNonNull(host,"Host must not be null");
		this.store=Objects.requireNonNull(host.store(),"NodeServer requires a host cell store");
		this.cursor=host.cursor();
		this.config=(config==null) ? NodeConfig.create() : config;
	}

	/** Replicates an already-assembled host with default node configuration. */
	public NodeServer(LatticeHost<V> host) {
		this(host,null);
	}

	/**
	 * Publishes the host's current root, starts every attached policy group
	 * independently. The host owner decides when to flush the retained state.
	 *
	 * @throws IOException if node store initialisation fails
	 */
	public void launch() throws IOException,InterruptedException {
		validateLaunchRequest();
		lifecycleState=LifecycleState.STARTING;
		try {
			configurePublicationPipeline();
			seedPropagationViews();
			startPropagationServices();
			lifecycleState=LifecycleState.RUNNING;
			log.debug("NodeServer started with {} propagator group(s)",
				propagators.size());
		} catch (IOException | RuntimeException | Error e) {
			abortFailedLaunch(e);
			throw e;
		}
	}

	private void validateLaunchRequest() {
		if (lifecycleState==LifecycleState.RUNNING || lifecycleState==LifecycleState.STARTING) {
			throw new IllegalStateException("NodeServer is already running");
		}
		if (lifecycleState==LifecycleState.STOPPING) {
			throw new IllegalStateException("NodeServer shutdown is incomplete");
		}
	}

	private void configurePublicationPipeline() {
		host.attachPublisher(publisher);
	}

	private void seedPropagationViews() throws IOException {
		ACell announced=syncSnapshot(false);
		for (LatticePropagator propagator:propagators) {
			runIsolated(propagator,"initial view materialisation",
				() -> propagator.processSnapshot(announced));
		}
	}

	private void startPropagationServices() {
		for (LatticePropagator propagator:propagators) {
			runIsolated(propagator,"launch",propagator::start);
		}
	}

	private void abortFailedLaunch(Throwable failure) {
		lifecycleState=LifecycleState.STOPPING;
		for (LatticePropagator propagator:propagators) {
			try {
				propagator.close();
			} catch (Throwable cleanupFailure) {
				addCleanupFailure(failure,cleanupFailure);
			}
		}
		lifecycleState=LifecycleState.STOPPED;
		host.detachPublisher(publisher);
	}

	private static void addCleanupFailure(Throwable failure,Throwable cleanupFailure) {
		if (failure!=cleanupFailure) failure.addSuppressed(cleanupFailure);
	}

	/** Sends the attached group's latest announced root to a peer for a confirmed merge. */
	public CompletableFuture<Result> push(LatticePropagator group,Convex peer) {
		return pushPath(group,peer);
	}

	/**
	 * Sends a subtree of the attached group's announced view to the same remote path.
	 * Does not sync the host or publish pending edits.
	 * @see LatticePropagator#pushPath(Convex, ACell...)
	 */
	public CompletableFuture<Result> pushPath(LatticePropagator group,Convex peer,ACell... path) {
		requireAttached(group);
		return group.pushPath(peer,path);
	}

	/**
	 * Pulls a complete root through an explicitly chosen propagator group and
	 * delivers it to the host. Configured applications may keep their
	 * results private; only already-published host state is persisted and propagated.
	 *
	 * @param source group whose serving store receives acquired cells
	 * @param peer manager-owned peer client to query through {@code source}
	 * @return future containing host state after delivery and host sync; this does
	 *         not acknowledge publication of private application results
	 */
	public CompletableFuture<V> pull(LatticePropagator source,Convex peer) {
		requireAttached(source);
		return source.pull(peer).thenApply(acquired -> {
			requireAttached(source);
			mergePulledValue(acquired);
			host.sync();
			return cursor.get();
		});
	}

	/**
	 * Pulls one path through an explicitly chosen propagator group.
	 * Path selection and handling belong to configured applications. A successful
	 * pull does not force application publication.
	 *
	 * @param source group whose serving store receives acquired cells
	 * @param peer manager-owned peer client to query through {@code source}
	 * @param path path within remote and local roots; empty selects the root
	 * @return future containing the host value at {@code path}
	 */
	public CompletableFuture<ACell> pullPath(LatticePropagator source,Convex peer,ACell... path) {
		return pullPath(source,peer,false,path);
	}

	/**
	 * Pulls a path, optionally as background bootstrap rather than application activity.
	 * Fails as {@link LatticePropagator#pullPath(Convex, boolean, ACell...)} describes.
	 */
	public CompletableFuture<ACell> pullPath(LatticePropagator source,Convex peer,
			boolean background,ACell... path) {
		requireAttached(source);
		return deliverPath(source,source.pullPath(peer,background,path),path);
	}

	/**
	 * Pulls a path over a currently upgraded inbound route without opening a connection.
	 * For background replication only from peers whose updates this group accepts.
	 * A lost or refused route fails the pull. Delivery uses the same application
	 * merge and host sync as a pull over a dialled connection.
	 *
	 * @param source attached propagation group that owns the inbound connection
	 * @param key authenticated node key of the peer
	 * @param path path to query, held unchanged until completion
	 * @return future of the local value at the path after delivery
	 */
	public CompletableFuture<ACell> pullInboundPath(LatticePropagator source,AccountKey key,ACell... path) {
		requireAttached(source);
		return deliverPath(source,source.pullInboundPath(key,path),path);
	}

	private CompletableFuture<ACell> deliverPath(LatticePropagator source,CompletableFuture<ACell> pull,ACell[] path) {
		return pull.thenApply(acquired -> {
			requireAttached(source);
			if (acquired!=null) mergeIncoming(acquired,path);
			host.sync();
			return RT.<ACell>getIn(cursor.get(),path);
		});
	}

	/**
	 * Pulls through the first attached group for source compatibility.
	 * Applications with more than one policy group should retain and pass the
	 * intended group explicitly.
	 *
	 * @deprecated Retain the application-constructed group and use
	 * {@link #pull(LatticePropagator, Convex)}.
	 * @param peer manager-owned peer client to query
	 * @return future containing the host value after delivery and sync
	 */
	@Deprecated
	public CompletableFuture<V> pull(Convex peer) {
		LatticePropagator source=getPropagator();
		if (source==null) return CompletableFuture.failedFuture(
			new IllegalStateException("No propagator configured"));
		return pull(source,peer);
	}

	/**
	 * Pulls one path through the first attached group.
	 *
	 * @deprecated Use {@link #pullPath(LatticePropagator, Convex, ACell...)}.
	 * @param peer manager-owned peer client to query
	 * @param path path within remote and local roots; empty selects the root
	 * @return future containing the host value at {@code path}
	 */
	@Deprecated
	public CompletableFuture<ACell> pullPath(Convex peer,ACell... path) {
		LatticePropagator source=getPropagator();
		if (source==null) return CompletableFuture.failedFuture(
			new IllegalStateException("No propagator configured"));
		return pullPath(source,peer,path);
	}

	/**
	 * Pulls roots from every current manager-owned peer client in an explicit
	 * propagator group and publishes the resulting host root.
	 *
	 * @param source application-selected attached group
	 * @return {@code true} if every pull completed successfully
	 */
	public boolean pull(LatticePropagator source) {
		requireAttached(source);
		try {
			List<ACell> values=source.pullAll().get(30,TimeUnit.SECONDS);
			for (ACell acquired:values) {
				requireAttached(source);
				mergePulledValue(acquired);
			}
			host.sync();
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} catch (Exception e) {
			// A peer that has gone, answers late or refuses is normal operation, and
			// a pull abandoned as the node closes needs no report
			Throwable cause=PeerConnectionException.unwrap(e);
			if (cause instanceof CancellationException) return false;
			if (cause instanceof RuntimeException || cause instanceof Error) {
				log.warn("Pull through propagator group failed",cause);
			} else {
				log.debug("Pull through propagator group failed: {}",cause.toString());
			}
			return false;
		}
	}

	/**
	 * Pulls every route of the first attached group for source compatibility.
	 *
	 * @deprecated Use {@link #pull(LatticePropagator)}.
	 * @return {@code true} if every pull completed successfully, or no group exists
	 */
	@Deprecated
	public boolean pull() {
		LatticePropagator source=getPropagator();
		return source==null || pull(source);
	}

	/**
	 * Alias retained for source compatibility.
	 *
	 * @deprecated Use {@link #pull(Convex)}.
	 * @param peer manager-owned peer client to query
	 * @return future containing the host value after delivery and sync
	 */
	@Deprecated
	public CompletableFuture<V> syncWithPeer(Convex peer) {
		return pull(peer);
	}

	@SuppressWarnings("unchecked")
	private void mergePulledValue(ACell acquired) {
		if (acquired==null) return;
		host.merge((V)acquired);
	}

	/**
	 * Merges an application-supplied value into memory. Call {@link LatticeHost#sync()}
	 * when the update should be published and persisted.
	 *
	 * @param receivedValue complete foreign lattice value
	 * @return Current host value, which may exclude private application changes;
	 *         null for null input
	 */
	public V mergeValue(V receivedValue) {
		if (receivedValue==null) return null;
		return host.merge(receivedValue);
	}

	/**
	 * Delivers a value at a path within the host root to the host's configured
	 * applications; each walks the path through its child components, and the deepest
	 * that resolves merges the value, reduced to its path, with its own behaviour. Call
	 * {@link LatticeHost#sync()} on {@link #getHost()} when the update should be
	 * published and persisted.
	 *
	 * @param <T> value type at the path
	 * @param value value to merge
	 * @param path path within the host root
	 * @return Current host value at the path; application changes may remain private
	 */
	public <T extends ACell> T mergeAt(T value, ACell... path) {
		return RT.getIn(host.mergeAt(value,path),path);
	}

	/**
	 * Returns the host's current in-memory root value.
	 *
	 * @return current host root value
	 */
	public V getLocalValue() {
		return cursor.get();
	}

	/**
	 * Returns the host's root cursor.
	 *
	 * @return host root cursor
	 */
	public AForkableCursor<V> getCursor() {
		return cursor;
	}

	/**
	 * Returns the application-facing host hosted by this node.
	 *
	 * @return hosted host
	 */
	public LatticeHost<V> getHost() {
		return host;
	}

	/**
	 * Returns the caller-owned authoritative node store.
	 *
	 * @return authoritative store
	 */
	public AStore getStore() {
		return store;
	}

	/**
	 * Returns the immutable configuration wrapper supplied to this node host.
	 *
	 * @return node configuration
	 */
	public NodeConfig getConfig() {
		return config;
	}


	/**
	 * Returns whether launch completed and shutdown has not begun.
	 *
	 * @return {@code true} while the node is running
	 */
	public boolean isRunning() {
		return lifecycleState==LifecycleState.RUNNING;
	}

	LifecycleState getLifecycleState() {
		return lifecycleState;
	}

	/**
	 * Returns the first attached group as a convenience for single-policy
	 * applications, or {@code null}. The application should normally retain the
	 * propagator reference it constructed.
	 *
	 * @deprecated Retain the group reference or use {@link #getPropagators()}.
	 * @return first attached group, or {@code null} if none exists
	 */
	@Deprecated
	public LatticePropagator getPropagator() {
		List<LatticePropagator> snapshot=propagators;
		return snapshot.isEmpty() ? null : snapshot.get(0);
	}

	/**
	 * Returns an immutable snapshot of attached propagator groups.
	 *
	 * @return attached groups in attachment order
	 */
	public List<LatticePropagator> getPropagators() {
		return propagators;
	}

	/**
	 * Attaches a propagator group, starting it if the server is running.
	 *
	 * <p>This operation deliberately performs no policy configuration. In
	 * particular it does not supply an identity, filters, handlers or peer routes.
	 * The application sets those directly on the propagator. Attachment transfers
	 * lifecycle ownership: the node starts and
	 * closes the group with its own resources.</p>
	 *
	 * @param propagator configured policy group to attach
	 */
	public void addPropagator(LatticePropagator propagator) {
		if (propagator==null) throw new IllegalArgumentException("Propagator must not be null");
		if (lifecycleState!=LifecycleState.NEW && lifecycleState!=LifecycleState.RUNNING) {
			throw new IllegalStateException("Cannot add a propagator while the node is starting or stopped");
		}
		if (attachedPropagators.contains(propagator)) {
			throw new IllegalArgumentException("Propagator is already attached to this node");
		}
		propagator.attach(this);
		List<LatticePropagator> updated=new ArrayList<>(propagators);
		updated.add(propagator);
		propagators=List.copyOf(updated);
		attachedPropagators.add(propagator);
		if (isRunning()) {
			// Seed and start under the host publication lock so no newer notification
			// can be lost between the initial snapshot and starting the worker.
			try {
				host.sync(snapshot -> {
					runIsolated(propagator,"initial view materialisation",() -> propagator.processSnapshot(snapshot));
					runIsolated(propagator,"launch",propagator::start);
					return publishApplicationRoot(snapshot);
				});
			} catch (RuntimeException | Error failure) {
				removePropagator(propagator);
				throw failure;
			}
		}
	}

	/**
	 * Removes and shuts down one propagator group without stopping the node.
	 *
	 * <p>Stops future node notifications and explicit pulls through this group,
	 * drains its accepted work and closes its routes, including assigned inbound
	 * sockets. Work already accepted may still merge while shutdown drains it;
	 * outstanding pulls that complete after removal are rejected before merge.
	 * Other groups and the host root are unaffected. The caller retains
	 * ownership of all stores; this operation neither closes nor erases them.</p>
	 *
	 * <p>Unregister the group from its application-owned listeners first with
	 * {@link LatticeListener#unregisterPropagator(LatticePropagator)}. A removed
	 * group is excluded from subsequent node launches. Shutdown failures are
	 * isolated and available through {@link LatticePropagator#getStatus()}.</p>
	 *
	 * @param propagator group to remove
	 * @return {@code true} if removed, or {@code false} if it was not attached
	 */
	public boolean removePropagator(LatticePropagator propagator) {
		if (propagator==null) throw new IllegalArgumentException("Propagator must not be null");
		if (lifecycleState==LifecycleState.STARTING || lifecycleState==LifecycleState.STOPPING) {
			throw new IllegalStateException("Cannot remove a group during node launch or shutdown");
		}
		if (!attachedPropagators.remove(propagator)) return false;
		List<LatticePropagator> updated=new ArrayList<>(propagators);
		updated.remove(propagator);
		propagators=List.copyOf(updated);
		runIsolated(propagator,"removal",propagator::close);
		return true;
	}

	private void requireAttached(LatticePropagator propagator) {
		if (propagator==null || !attachedPropagators.contains(propagator)) {
			throw new IllegalArgumentException("Propagator group is not attached to this node");
		}
	}

	private V publishApplicationRoot(V value) {
		return publishApplicationRoot(value,true);
	}

	private V publishApplicationRoot(V value,boolean notify) {
		if (notify) notifyPropagators(value);
		return value;
	}

	/** Publishes already-installed host state through the same ordered sync as
	 * explicit host publication. Private application state remains private. */
	private V syncSnapshot(boolean notify) throws IOException {
		try {
			return host.sync(current -> publishApplicationRoot(
				current,notify));
		} catch (StoreException e) {
			if (e.getCause() instanceof IOException cause) throw cause;
			throw e;
		}
	}

	private void notifyPropagators(ACell value) {
		for (LatticePropagator propagator:propagators) {
			runIsolated(propagator,"update notification",
				() -> propagator.triggerBroadcast(value));
		}
	}

	private static void runIsolated(LatticePropagator propagator,String operation,
			ThrowingRunnable action) {
		try {
			action.run();
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			propagator.recordFailure(operation,e);
			log.warn("Propagator group failed during {}; isolated {}: {}: {}",
				operation,propagator,e.getClass().getSimpleName(),e.getMessage());
			log.debug("Isolated propagation-group failure",e);
		}
	}

	@FunctionalInterface
	private interface ThrowingRunnable {
		void run() throws Exception;
	}

	/** Completed delivery; changed describes host state, not private application edits.
	 * An ignored value is still a completed delivery. Exceptions reject the delivery. */
	/** The outcome of merging a received value. */
	static record MergeOutcome(boolean accepted,boolean changed,boolean senderFault) {
		/** The value cannot be merged, which is its sender's fault */
		static final MergeOutcome REJECTED=new MergeOutcome(false,false,true);
		/** This node ran out of memory merging the value, which is not its sender's fault */
		static final MergeOutcome FAILED=new MergeOutcome(false,false,false);
	}

	/**
	 * Merges a complete value supplied by a propagator. No connection, message,
	 * acquisition or filtering concern crosses this boundary.
	 */
	MergeOutcome mergeInbound(ACell[] path,ACell value) {
		ACell before=cursor.get();
		MergeOutcome failure=merge(value,path);
		if (failure!=null) return failure;
		ACell after=cursor.get();
		boolean changed=before!=after && (before==null || !before.equals(after));
		if (changed) host.sync();
		return new MergeOutcome(true,changed,false);
	}

	boolean mergeIncoming(ACell value,ACell... path) {
		return merge(value,path)==null;
	}

	/**
	 * Merges a received value into the host.
	 *
	 * @return null if the value was merged, otherwise the outcome
	 */
	private MergeOutcome merge(ACell value,ACell[] path) {
		try {
			host.mergeAt(value,path);
			return null;
		} catch (ClassCastException e) {
			mergeFailures.log(e,"Rejected inbound lattice value of wrong type: {}",
				(value==null) ? "null" : value.getClass().getSimpleName());
			return MergeOutcome.REJECTED;
		} catch (OutOfMemoryError e) {
			// The memory may be held by other work, so this says nothing about the sender
			mergeFailures.log(e,"Unable to merge inbound lattice value");
			return MergeOutcome.FAILED;
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			mergeFailures.log(e,"Rejected inbound lattice value");
			return MergeOutcome.REJECTED;
		}
	}

	/**
	 * Closes each group: it stops admitting protocol work, drains what it accepted and
	 * its publication, sending what the host has published to connected peers within
	 * its shutdown timeout, and closes its routes. Does not publish pending host edits
	 * or flush its store; saving belongs to the owning host/service lifecycle, which
	 * checkpoints the host before closing the node so peers receive that checkpoint.
	 * See convex-peer/docs/SHUTDOWN.md.
	 */
	@Override
	public void close() throws IOException {
		try {
			closeResources();
		} finally {
			host.detachPublisher(publisher);
		}
	}

	private void closeResources() throws IOException {
		if (lifecycleState==LifecycleState.STOPPED) return;
		if (lifecycleState==LifecycleState.STARTING) {
			throw new IllegalStateException(
				"Cannot close NodeServer while launch is in progress");
		}
		// Attachment transfers lifecycle ownership even before launch. This matters
		// when an application has already supplied manager-owned peer connections.
		String operation=(lifecycleState==LifecycleState.NEW) ? "pre-launch shutdown" : "shutdown";
		lifecycleState=LifecycleState.STOPPING;
		// A JVM failure that one group's isolation rethrows still leaves every other
		// group to close
		Cleanup cleanup=new Cleanup();
		for (LatticePropagator propagator:propagators) {
			cleanup.run(() -> runIsolated(propagator,operation,propagator::close));
		}
		lifecycleState=LifecycleState.STOPPED;
		log.debug("NodeServer closed");
		cleanup.finish(IOException.class);
	}
}
