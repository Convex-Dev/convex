package convex.node;

import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.api.Acquiror;
import convex.api.Convex;
import convex.core.ErrorCodes;
import convex.core.Result;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Cells;
import convex.core.data.Format;
import convex.core.data.Hash;
import convex.core.data.Ref;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.BadFormatException;
import convex.core.exceptions.MissingDataException;
import convex.core.exceptions.ResultException;
import convex.core.exceptions.ValidationException;
import convex.core.lang.RT;
import convex.core.message.AConnection;
import convex.core.message.ChallengeSigner;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.message.MessageType;
import convex.core.store.AStore;
import convex.core.util.Cleanup;
import convex.core.util.ThreadUtils;
import convex.core.util.Utils;
import convex.core.util.FutureUtils;
import convex.lattice.cursor.Root;
import convex.net.PeerConnectionException;
import convex.net.RequestFailures;
import convex.peer.Config;

/**
 * Connection-facing CAD036 endpoint owned by one {@link LatticePropagator}.
 *
 * <p>The endpoint is the isolation boundary for a propagator group. It
 * owns that group's bounded inbound queue, connection statistics, missing-cell
 * acquisition, challenge correlation and application extension messages. It
 * decodes and projects complete values in the propagator's serving store, then
 * hands only a path and complete value to {@link NodeServer} for authoritative
 * lattice merge and persistence.</p>
 *
 * <p>Neither a malformed message, a failed acquisition nor a broken application
 * handler can terminate the authoritative node publication path. Conversely,
 * this endpoint never mutates the node cursor or its durable root directly.</p>
 *
 * <p>Its propagator starts and closes it, one call after the other, without a
 * lock; network threads deliver messages and attach connections meanwhile.</p>
 */
final class LatticeProtocolEndpoint implements Closeable {

	private static final Logger log=LoggerFactory.getLogger(LatticeProtocolEndpoint.class);
	private static final long CONNECTION_SWEEP_INTERVAL=30_000L;

	private final RequestFailures messageFailures=new RequestFailures(log);
	private final LatticePropagator propagator;
	private final NodeServer<?> node;
	private final LatticePropagatorConfig config;
	private final AStore store;
	private final FairInboundQueue inboundQueue;
	private final Semaphore acquisitionPermits;
	private final Predicate<Message> inboundRetry=this::offerInboundBlocking;
	private final Predicate<Message> inboundRejected=message -> false;

	/** Physically inbound connections assigned to this propagator group. */
	private final Set<AConnection> inboundConnections=ConcurrentHashMap.newKeySet();
	private final ConcurrentHashMap<AConnection,ConnectionStats> connectionStats=
		new ConcurrentHashMap<>();
	private final ConcurrentHashMap<AConnection,Set<Acquiror>> activeAcquirors=
		new ConcurrentHashMap<>();
	private final ConcurrentHashMap<Message,LatticePropagator> acquiredMessages=
		new ConcurrentHashMap<>();
	private final ConcurrentHashMap<Message,Throwable> acquisitionFailures=
		new ConcurrentHashMap<>();
	private final LatticeInboundVerifier inboundVerifier;

	private volatile boolean acceptingInbound;
	private volatile boolean inboundRunning;
	private volatile boolean acceptingAcquisitions;
	private Thread inboundThread;
	private Thread maintenanceThread;

	private volatile ChallengeSigner transportSigner;
	private volatile Predicate<Message> applicationMessageHandler;
	private volatile InboundLatticeListener inboundLatticeListener;

	LatticeProtocolEndpoint(LatticePropagator propagator,NodeServer<?> node,
			LatticePropagatorConfig config) {
		this.propagator=propagator;
		this.node=node;
		this.config=config;
		this.store=propagator.getStore();
		this.inboundQueue=new FairInboundQueue(
			config.getInboundQueueSize(),config.getMaxInboundQueueBytes());
		this.acquisitionPermits=new Semaphore(config.getInboundQueueSize());
		this.inboundVerifier=new LatticeInboundVerifier(() -> transportSigner);
	}

	/** Configures the identity used only for live transport possession proofs. */
	void setTransportSigner(ChallengeSigner signer) {
		this.transportSigner=signer;
	}

	/** Configures the handler for complete application extension messages. */
	void setApplicationMessageHandler(Predicate<Message> handler) {
		this.applicationMessageHandler=handler;
	}

	/** Configures the post-merge observer for values received through this group. */
	void setInboundLatticeListener(InboundLatticeListener listener) {
		this.inboundLatticeListener=listener;
	}

	/** Starts this group's ordered ingress and maintenance workers. */
	void start() {
		if (inboundRunning) return;
		if (inboundThread!=null) throw new IllegalStateException("Previous ingress worker is still active");
		inboundVerifier.open();
		inboundQueue.open();
		inboundRunning=true;
		acceptingInbound=true;
		acceptingAcquisitions=true;
		inboundThread=Thread.ofPlatform().daemon().name("Lattice propagator ingress").start(this::inboundLoop);
		maintenanceThread=Thread.ofVirtual().name("Lattice propagator connection maintenance")
			.start(this::maintenanceLoop);
	}

	/** Assigns a physical inbound connection permanently to this endpoint. */
	void attachInbound(AConnection connection) {
		if (connection==null) throw new IllegalArgumentException("Connection must not be null");
		if (connection.isClosed()) throw new IllegalStateException("Inbound connection is closed");
		// Added before checking: close stops admission before collecting its sockets,
		// so either close closes this connection or the check turns it away
		inboundConnections.add(connection);
		if (!acceptingInbound) {
			inboundConnections.remove(connection);
			throw new IllegalStateException("Propagator group is not accepting connections");
		}
	}

	/** Returns whether this policy group owns the physical inbound connection. */
	boolean ownsInbound(AConnection connection) {
		return connection!=null && inboundConnections.contains(connection);
	}

	/**
	 * Non-blocking network delivery entry point. A full queue asks the transport
	 * to pause reads and retry through the returned predicate.
	 */
	Predicate<Message> deliver(Message message) {
		if (completeReply(message)) return null;
		if (!acceptingInbound) return inboundRejected;
		if (inboundQueue.offer(message)) {
			// Shutdown may have drained the queue between the admission check and
			// this offer. Do not retain a late message in an endpoint with no worker.
			if (!acceptingInbound && inboundQueue.remove(message)) return inboundRejected;
			return null;
		}
		return inboundRetry;
	}

	/**
	 * Completes a reply to a request this node sent on the message's connection, as a
	 * client connection does, so it neither waits in the queue nor takes its space.
	 * Matching reads only the reply's ID; the requester decodes it on its own thread.
	 * The reply still counts as traffic for the route's liveness.
	 */
	private boolean completeReply(Message message) {
		AConnection connection=message.getConnection();
		if (connection==null) return false;
		try {
			if (!connection.completeRequest(message)) return false;
		} catch (BadFormatException e) {
			return false;
		}
		if (connection.isTrusted()) {
			propagator.getConnectionManager().received(connection.getTrustedKey(),connection);
		}
		return true;
	}

	/**
	 * Accepts reverse traffic from a manager-owned authenticated outbound route.
	 * This bypasses physical inbound assignment but not the endpoint's queue or
	 * protocol validation. A full queue asks the route to pause reading and retry,
	 * as {@link #deliver(Message)} does for an inbound connection.
	 */
	Predicate<Message> receiveFromManagedOutbound(Convex peer,Message message) {
		AccountKeyBinding binding=AccountKeyBinding.from(peer,message);
		if (binding==null || propagator.getConnectionManager().getConnection(binding.key())!=peer) {
			log.debug("Dropped reverse message without current outbound admission");
			return null;
		}
		return deliver(message);
	}

	/** Starts possession verification for an inbound route owned by this group. */
	void authenticateInbound(AConnection connection,ACell expectedKeyCell) {
		var expectedKey=convex.core.lang.RT.ensureAccountKey(expectedKeyCell);
		if (connection==null || expectedKey==null) {
			throw new IllegalArgumentException("Connection and expected key must not be null");
		}
		if (!ownsInbound(connection)) {
			// A connection leaves this group once it has closed, and then has nothing to authenticate
			if (connection.isClosed()) return;
			throw new IllegalStateException("Inbound connection belongs to another propagator group");
		}
		inboundVerifier.maybeStart(connection,propagator,expectedKey);
	}

	/** The keys inbound connections are being challenged for. */
	Set<AccountKey> authenticatingInboundKeys() {
		return inboundVerifier.claimedKeys();
	}

	/** A normal disconnect can follow the last byte of a complete checkpoint. */
	void removeConnection(AConnection connection) {
		if (connection==null) return;
		inboundConnections.remove(connection);
		if (connection.isClosed()) {
			inboundQueue.disconnect(connection);
		} else {
			evict(connection);
		}
		inboundVerifier.forget(connection);
		connectionStats.remove(connection);
		propagator.getConnectionManager().removeUpgradedInboundConnection(connection);
		Set<Acquiror> acquisitions=activeAcquirors.get(connection);
		if (acquisitions!=null) acquisitions.forEach(Acquiror::close);
	}

	private void evict(AConnection connection) {
		inboundQueue.removeConnection(connection);
		acquiredMessages.keySet().removeIf(message -> message.getConnection()==connection);
		acquisitionFailures.keySet().removeIf(message -> message.getConnection()==connection);
	}

	/** Retires an unresponsive owned socket, allowing an outbound-only peer to reconnect. */
	void retireConnection(AConnection connection) {
		evict(connection);
		try {
			connection.close();
		} finally {
			removeConnection(connection);
		}
	}

	/** Handles a message synchronously; primarily useful for deterministic tests. */
	void handle(Message message) {
		ConnectionContext context=prepare(message);
		if (context==null) return;
		try {
			dispatch(message,context);
		} catch (Exception e) {
			returnHandlerFailure(message,e);
		}
	}

	private record ConnectionContext(AConnection connection,ConnectionStats stats,boolean acquired) {}

	private ConnectionContext prepare(Message message) {
		AConnection connection=message.getConnection();
		boolean disconnected=connection!=null && connection.isClosed();
		ConnectionStats stats=disconnected ? null : statsFor(connection);
		Throwable acquisitionFailure=acquisitionFailures.remove(message);
		boolean acquired=acquiredMessages.remove(message)!=null;
		if (disconnected && acquisitionFailure!=null) return null;
		if (!acquired && acquisitionFailure==null) recordReceived(stats);
		if (acquisitionFailure!=null) {
			if (isSenderFault(acquisitionFailure)) recordMergeReject(connection,stats);
			returnLatticeResult(message,Result.fromException(acquisitionFailure));
			return null;
		}
		if (!decodeOrAcquire(message,connection,acquired,stats)) return null;
		if (connection!=null && connection.isClosed()) {
			MessageType type=message.getType();
			if (type!=MessageType.LATTICE_VALUE && type!=MessageType.DATA) return null;
		} else if (connection!=null && connection.isTrusted()) {
			propagator.getConnectionManager().received(connection.getTrustedKey(),connection);
		}
		return new ConnectionContext(connection,stats,acquired);
	}

	private boolean decodeOrAcquire(Message message,AConnection connection,
			boolean acquired,ConnectionStats stats) {
		try {
			AStore decodeStore=(connection==null || connection.isTrusted()) ? store : null;
			message.getPayload(decodeStore);
			return true;
		} catch (MissingDataException e) {
			if (!acquired && connection!=null && connection.isTrusted()) {
				// Only a lattice push can initiate acquisition, even when the
				// incomplete envelope has yet to reveal its message type.
				if (admitPush(message,stats)) beginLatticeAcquisition(message,stats);
				return false;
			}
			recordDecodeError(connection,stats);
			returnLatticeResult(message,Result.error(ErrorCodes.FORMAT,
				"Only complete lattice values are accepted from unverified connections"));
			return false;
		} catch (Exception e) {
			recordDecodeError(connection,stats);
			if (connection!=null && connection.isClosed()) return false;
			try {
				message.returnMessage(Message.createResult(Result.fromException(e).withID(message.getRequestID())));
			} catch (Exception ignored) {
				// Best effort: the connection may already be unusable.
			}
			return false;
		}
	}

	private void dispatch(Message message,ConnectionContext context)
			throws BadFormatException,IOException {
		MessageType type=message.getType();
		if (type==MessageType.RESULT) {
			if (context.connection()!=null && context.connection().completeRequest(message)) return;
		}
		switch (type) {
			case PING -> processPing(message);
			case LATTICE_QUERY -> processLatticeQuery(message);
			case LATTICE_VALUE -> {
				if (context.acquired()) processLatticeValue(message,context.stats());
				else prepareLatticeValue(message,context.stats());
			}
			case DATA -> {
				if (context.connection()!=null && !context.connection().isTrusted()) {
					recordMergeReject(context.connection(),context.stats());
				} else if (admitPush(message,context.stats())) {
					// Cells sent ahead of a push need the same permission as the push itself
					processData(message,context.stats());
				}
			}
			case DATA_REQUEST -> processDataRequest(message);
			case CHALLENGE -> processChallenge(message);
			case UNKNOWN -> processApplicationMessage(message,context);
			default -> log.debug("Unhandled propagation message type: {}",type);
		}
	}

	private void processPing(Message message) {
		ACell id=message.getRequestID();
		if (id!=null) message.returnResult(Result.create(id,CVMLong.create(Utils.getCurrentTimestamp())));
	}

	private void processLatticeQuery(Message message) throws BadFormatException {
		Result refusal=propagator.readRefusal(message.getConnection());
		if (refusal!=null) {
			message.returnResult(refusal);
			return;
		}
		AVector<?> payload=convex.core.lang.RT.ensureVector(message.getPayload());
		if (payload==null || payload.count()!=3 || !MessageTag.LATTICE_QUERY.equals(payload.get(0))) {
			message.returnResult(Result.create(message.getRequestID(),
				Strings.create("Invalid LATTICE_QUERY format"),ErrorCodes.ARGUMENT));
			return;
		}
		ACell id=payload.get(1);
		AVector<?> path=convex.core.lang.RT.ensureVector(payload.get(2));
		if (path==null) {
			message.returnResult(Result.create(id,Strings.create("LATTICE_QUERY path must be a vector"),
				ErrorCodes.ARGUMENT));
			return;
		}
		try {
			checkPath(path);
		} catch (BadFormatException e) {
			message.returnResult(Result.create(id,Strings.create(e.getMessage()),ErrorCodes.ARGUMENT));
			return;
		}
		Root<ACell> announced=propagator.getAnnouncedCursor();
		ACell value=(path.count()==0) ? announced.get()
			: convex.core.lang.RT.getIn(announced.get(),path.toCellArray());
		returnLatticeValue(message,Result.create(id,value));
	}

	/**
	 * Returns a lattice query result within the work this node is prepared to do for
	 * the requesting connection, deciding from cached memory sizes rather than by
	 * attempting an encoding, so a query can never make this node encode more than
	 * it will send.
	 *
	 * <p>An untrusted connection receives the whole value only when it fits one
	 * message of the size this node would accept from it; otherwise it receives the
	 * root alone and must acquire the rest itself, one bounded DATA_REQUEST at a
	 * time. A trusted connection additionally receives a bounded delta of DATA
	 * chunks ahead of the root, as a broadcast would. The root-only reply carries the
	 * result and the value's top cell, which the receiver completes through its
	 * acquire fallback.</p>
	 */
	private void returnLatticeValue(Message message, Result result) {
		AConnection connection=message.getConnection();
		boolean trusted=(connection!=null)&&connection.isTrusted();
		int singleLimit=trusted ? propagator.getMaxDeltaMessageSize() : config.getMaxMessageSize();

		// Upper bound on a complete reply: every non-embedded cell with its storage
		// overhead, plus the top-level encoding. Cached, so O(1) for announced values.
		long bound=result.getMemorySize()+result.getEncodingLength();
		if (bound<=singleLimit) {
			message.returnMessage(Message.create(MessageType.RESULT,result,
				Format.encodeMultiCell(result,true,singleLimit)));
			return;
		}

		if (trusted) {
			long budget=propagator.getMaxDeltaBroadcastSize();
			ArrayList<ACell> cells=(bound<=budget) ? LatticeTransfer.collectBranches(result.getValue(),budget) : null;
			if (cells!=null && !cells.isEmpty()) {
				try {
					List<Message> chunks=Message.createDataMessages(cells,singleLimit,budget);
					for (Message chunk : chunks) {
						// A chunk that cannot be queued is simply acquired by the receiver later
						if (!message.returnMessage(chunk)) break;
					}
				} catch (IllegalArgumentException e) {
					// A single cell exceeds the chunk limit: the receiver acquires instead
				}
			}
		}

		// Root only: the result and the value's top cell, always small
		message.returnMessage(Message.create(MessageType.RESULT,result,
			Format.encodeMultiCell(result,false,0)));
	}

	private void processData(Message message,ConnectionStats stats)
			throws BadFormatException,IOException {
		AConnection connection=message.getConnection();
		AVector<?> payload=convex.core.lang.RT.ensureVector(message.getPayload());
		// Bounded by the inbound message length only: novelty has no cell-count limit
		if (payload==null || payload.count()<2 || !MessageTag.DATA.equals(payload.get(0))) {
			recordMergeReject(connection,stats);
			throw new BadFormatException("Invalid DATA message format");
		}
		for (long i=1;i<payload.count();i++) {
			ACell cell=payload.get(i);
			if (cell==null || cell.isEmbedded()) {
				recordMergeReject(connection,stats);
				throw new BadFormatException("DATA message contains invalid cell");
			}
			Cells.store(cell,store);
		}
		recordNonMergeAccept(stats);
	}

	private void processDataRequest(Message message) throws BadFormatException {
		Message response=propagator.getConnectionManager().dataResponse(message);
		if (!message.returnMessage(response)) log.debug("Unable to return lattice data: send buffer full");
	}

	/**
	 * Answers a challenge, first challenging back a node the group wants to authenticate.
	 * A dialling node sends its first requests once it is answered. A group that refuses
	 * some request from a node with no proved key therefore answers only when the
	 * challenge back has ended, so those requests are judged by the key proved.
	 */
	private void processChallenge(Message message) {
		ChallengeSigner signer=transportSigner;
		SignedData<ACell> challenge=challengeNaming(signer,message);
		// Before answering, so a challenger that has the answer has also been challenged
		// back, if it ever will be
		CompletableFuture<Void> proof=(challenge==null) ? null
			: inboundVerifier.maybeStart(message.getConnection(),propagator,challenge.getAccountKey(),false);
		if (proof==null || !propagator.refusesUnverified()) {
			message.respondToChallenge(signer);
			return;
		}
		// Keeps the answer, of a fixed size, and not the message, whose size its sender chose
		Result answer=signer.answer(challenge);
		CVMLong id=RT.ensureLong(message.getRequestID());
		AConnection connection=message.getConnection();
		// Checked last: without an ID the challenge back still runs, but no answer could be matched
		if (id!=null) proof.thenRun(() -> connection.returnMessage(Message.createResult(answer.withID(id))));
	}

	/**
	 * The challenge in a message, if it names this group over an inbound connection with
	 * no proved key and the group wants to authenticate the challenger; otherwise null.
	 * A challenge naming no key, or another node's, could be replayed and admits nothing.
	 */
	@SuppressWarnings("unchecked")
	private SignedData<ACell> challengeNaming(ChallengeSigner signer,Message message) {
		AConnection connection=message.getConnection();
		if (signer==null || connection==null || connection.isTrusted()
				|| !ownsInbound(connection)) return null;
		try {
			AVector<ACell> payload=message.getPayload();
			if (payload==null || payload.count()!=3 || !(payload.get(2) instanceof SignedData<?> signed)) return null;
			if (!(signed.getValue() instanceof AVector<?> challenge) || challenge.count()!=3) return null;
			if (!signer.getAccountKey().equals(RT.ensureAccountKey(challenge.get(1)))) return null;
			if (!Message.LATTICE_PEER_CHALLENGE_CONTEXT.equals(challenge.get(2))) return null;
			if (!signed.checkSignature()) return null;
			AccountKey challenger=signed.getAccountKey();
			if (challenger==null || challenger.equals(signer.getAccountKey())
					|| !propagator.shouldAuthenticate(challenger)) return null;
			return (SignedData<ACell>)signed;
		} catch (RuntimeException e) {
			log.debug("Unable to admit challenger on {}: {}",connection.getRemoteAddress(),e.getMessage());
			return null;
		}
	}

	private void processApplicationMessage(Message message,ConnectionContext context) {
		Predicate<Message> handler=applicationMessageHandler;
		try {
			if (handler!=null && handler.test(message)) recordNonMergeAccept(context.stats());
			else recordMergeReject(context.connection(),context.stats());
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			recordMergeReject(context.connection(),context.stats());
			propagator.recordFailure("application message handler",e);
			log.warn("Propagation-group application handler failed: {}: {}",e.getClass().getSimpleName(),e.getMessage());
			log.debug("Application handler failure",e);
		}
	}

	private boolean admitPush(Message message,ConnectionStats stats) {
		LatticeGroupPolicy policy=propagator.getPolicy();
		if (policy==LatticeGroupPolicy.DEFAULT) return true;
		AConnection connection=message.getConnection();
		try {
			if (policy.allowsPush(connection==null ? null : connection.getTrustedKey())) return true;
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			propagator.recordFailure("push policy",e);
			returnLatticeResult(message,Result.error(ErrorCodes.EXCEPTION,"Push policy failed"));
			return false;
		}
		recordMergeReject(connection,stats);
		returnLatticeResult(message,Result.error(ErrorCodes.TRUST,"Lattice push refused"));
		return false;
	}

	private void prepareLatticeValue(Message message,ConnectionStats stats) {
		// Even reading the value slot can require acquisition of an indirect cell.
		if (!admitPush(message,stats)) return;
		try {
			Message complete=completeLatticeMessage(message);
			processLatticeValue(complete,stats);
		} catch (MissingDataException e) {
			AConnection connection=message.getConnection();
			if (connection!=null && connection.isTrusted()) beginLatticeAcquisition(message,stats);
			else {
				recordDecodeError(connection,stats);
				returnLatticeResult(message,Result.error(ErrorCodes.FORMAT,
					"Only complete lattice values are accepted from unverified connections"));
			}
		} catch (BadFormatException e) {
			recordMergeReject(message.getConnection(),stats);
			returnLatticeResult(message,Result.error(ErrorCodes.FORMAT,e.getMessage()));
		} catch (IOException e) {
			// Our own store failed, which says nothing about the sender
			returnLatticeResult(message,Result.fromException(e));
		}
	}

	/**
	 * Checks a received lattice path before it is read: its length within this
	 * group's limit, then its structure.
	 *
	 * @param path Path from a received message
	 * @throws BadFormatException if the path is too long or its structure is invalid
	 */
	private void checkPath(AVector<?> path) throws BadFormatException {
		int limit=config.getMaxPathLength();
		if (path.count()>limit) throw new BadFormatException("Lattice path longer than "+limit+" keys");
		Cells.checkReceived(path);
	}

	private Message completeLatticeMessage(Message message) throws BadFormatException,IOException {
		LatticeValuePayload payload=parseLatticeValuePayload(message);
		checkPath(payload.path());
		ACell value=payload.value();
		HashSet<Hash> missing=new HashSet<>();
		Ref.get(value).findMissing(missing,1);
		if (!missing.isEmpty()) throw new MissingDataException(store,missing.iterator().next());
		// What the host's applications take from the value is theirs to decide
		ACell complete=Cells.persistReceived(value,store);
		AVector<?> completePayload=Vectors.create(
			MessageTag.LATTICE_VALUE,payload.id(),payload.path(),complete);
		return Message.create(MessageType.LATTICE_VALUE,completePayload)
			.withConnection(message.getConnection());
	}

	private void processLatticeValue(Message message,ConnectionStats stats) throws BadFormatException {
		LatticeValuePayload payload=parseLatticeValuePayload(message);
		ACell value=payload.value();

		ACell[] path=payload.path().toCellArray();
		if (!admitPush(message,stats)) return;
		NodeServer.MergeOutcome outcome=node.mergeInbound(path,value);
		if (!outcome.accepted()) {
			if (outcome.senderFault()) {
				recordMergeReject(message.getConnection(),stats);
				returnLatticeResult(message,Result.error(ErrorCodes.ARGUMENT,"Lattice merge rejected"));
			} else {
				// This node could not take the work: the sender may try again
				returnLatticeResult(message,Result.SERVER_LOADED);
			}
			return;
		}
		recordAccept(stats);
		notifyAccepted(message.getConnection(),path,value,outcome.changed());
		ACell id=message.getRequestID();
		if (id!=null && message.getConnection()!=null && !message.getConnection().isClosed()
				&& !message.returnMessage(Message.createResult(id,null,null))) {
			log.debug("Unable to return lattice result: send buffer full");
		}
	}

	private void notifyAccepted(AConnection connection,ACell[] path,ACell value,boolean changed) {
		InboundLatticeListener listener=inboundLatticeListener;
		if (listener==null) return;
		try {
			listener.onAccepted(connection,propagator,path,value,changed);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			log.warn("Propagation-group inbound listener failed after an accepted merge: {}: {}",
				e.getClass().getSimpleName(),e.getMessage());
			log.debug("Inbound listener failure",e);
		}
	}

	private record LatticeValuePayload(ACell id,AVector<?> path,ACell value) {}

	private static LatticeValuePayload parseLatticeValuePayload(Message message)
			throws BadFormatException {
		AVector<?> payload=convex.core.lang.RT.ensureVector(message.getPayload());
		if (payload==null || payload.count()==0 || !MessageTag.LATTICE_VALUE.equals(payload.get(0))) {
			throw new BadFormatException("Invalid LATTICE_VALUE message format");
		}
		ACell id;
		ACell pathCell;
		ACell value;
		if (payload.count()==4) {
			id=payload.get(1);
			if (id!=null && convex.core.lang.RT.ensureLong(id)==null) {
				throw new BadFormatException("LATTICE_VALUE ID must be a long or nil");
			}
			pathCell=payload.get(2);
			value=payload.get(3);
		} else if (payload.count()==3) {
			id=null;
			pathCell=payload.get(1);
			value=payload.get(2);
		} else {
			throw new BadFormatException("Invalid LATTICE_VALUE message format");
		}
		AVector<?> path=convex.core.lang.RT.ensureVector(pathCell);
		if (path==null) throw new BadFormatException("LATTICE_VALUE path must be a vector");
		if (value==null) throw new BadFormatException("LATTICE_VALUE message missing value");
		return new LatticeValuePayload(id,path,value);
	}

	private void beginLatticeAcquisition(Message message,ConnectionStats stats) {
		AConnection connection=message.getConnection();
		if (connection!=null && connection.isClosed()) return;
		if (connection==null) {
			recordMergeReject(null,stats);
			return;
		}
		if (!acquisitionPermits.tryAcquire()) {
			// Our own load, which says nothing about the sender
			returnLatticeResult(message,Result.error(ErrorCodes.LOAD,
				"Lattice acquisition capacity exhausted"));
			return;
		}
		CompletableFuture<Message> acquisition;
		try {
			acquisition=acquireLatticeMessage(message,connection);
		} catch (Throwable t) {
			acquisitionPermits.release();
			throw t;
		}
		acquisition.whenComplete((complete,error) -> {
			try {
				if (error==null) {
					acquiredMessages.put(complete,propagator);
					if (!offerInternal(complete)) acquiredMessages.remove(complete);
				} else {
					acquisitionFailures.put(message,unwrapCompletion(error));
					if (!offerInternal(message)) acquisitionFailures.remove(message);
				}
			} finally {
				acquisitionPermits.release();
			}
		});
	}

	/** Enqueues an internal acquisition completion/failure on the reserved lane. */
	private boolean offerInternal(Message message) {
		if (!acceptingInbound) return false;
		if (!inboundQueue.offerInternal(message)) return false;
		if (!acceptingInbound && inboundQueue.remove(message)) return false;
		return true;
	}

	private CompletableFuture<Message> acquireLatticeMessage(Message message,AConnection connection) {
		try {
			message.getPayload(store);
		} catch (MissingDataException e) {
			return acquireHash(connection,e.getMissingHash())
				.thenCompose(value -> acquireLatticeMessage(message,connection));
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
		try {
			if (message.getType()!=MessageType.LATTICE_VALUE) {
				throw new BadFormatException("Missing data acquisition is only valid for LATTICE_VALUE");
			}
			try {
				return CompletableFuture.completedFuture(completeLatticeMessage(message));
			} catch (MissingDataException e) {
				return acquireHash(connection,e.getMissingHash())
					.thenCompose(value -> acquireLatticeMessage(message,connection));
			}
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	private CompletableFuture<ACell> acquireHash(AConnection connection,Hash hash) {
		Acquiror acquiror=Acquiror.fromMessages(hash,store,hashes ->
			connection.request(Message.createDataRequest(null,hashes),Config.DEFAULT_INTERNAL_TIMEOUT));
		// Recorded before checking: closing stops admission before collecting fetches, so
		// either close closes this one or the check does, before it starts
		activeAcquirors.compute(connection,(c,acquisitions) -> {
			if (acquisitions==null) acquisitions=ConcurrentHashMap.newKeySet();
			acquisitions.add(acquiror);
			return acquisitions;
		});
		acquiror.getTerminationFuture().whenComplete((ignored,error) ->
			activeAcquirors.computeIfPresent(connection,(c,acquisitions) -> {
				acquisitions.remove(acquiror);
				return acquisitions.isEmpty() ? null : acquisitions;
			}));
		if (!acceptingAcquisitions) {
			acquiror.close();
			return CompletableFuture.failedFuture(new IOException("Propagator group is stopping"));
		}
		return acquiror.getFuture();
	}

	/** Use the same authenticated socket for the query and any missing branches. */
	CompletableFuture<ACell> pullInboundPath(AccountKey key,ACell[] path) {
		AConnection route=propagator.getConnectionManager().getUpgradedInboundConnection(key);
		if (!acceptsRoute(key,route)) return refusedRoute();
		return route.request(LatticeTransfer.query(path),Config.DEFAULT_INTERNAL_TIMEOUT)
			.thenComposeAsync(reply -> {
				if (!acceptsRoute(key,route)) return refusedRoute();
				try {
					reply.getPayload(store);
				} catch (BadFormatException e) {
					return CompletableFuture.<ACell>failedFuture(e);
				}
				return LatticeTransfer.acquireReply(store,reply.toResult(),hash -> acquireHash(route,hash));
			},ThreadUtils.getVirtualExecutor())
			.thenCompose(value -> acceptsRoute(key,route)?CompletableFuture.completedFuture(value):refusedRoute());
	}

	/** Automatic pulls must stop if this group loses the route or stops accepting its updates. */
	private boolean acceptsRoute(AccountKey key,AConnection route) {
		if (!ownsInbound(route) || propagator.getConnectionManager().getUpgradedInboundConnection(key)!=route) return false;
		try {
			return propagator.getPolicy().allowsPush(key);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			propagator.recordFailure("push policy",e);
			return false;
		}
	}

	private static CompletableFuture<ACell> refusedRoute() {
		return CompletableFuture.failedFuture(new PeerConnectionException("No permitted authenticated inbound route"));
	}

	/** Correlated liveness probe on an authenticated, listener-owned return route. */
	CompletableFuture<?> probe(AConnection connection) {
		if (connection==null) return CompletableFuture.failedFuture(new IOException("Lattice source connection is closed"));
		return FutureUtils.map(connection.request(Message.createPing(null),Config.DEFAULT_INTERNAL_TIMEOUT),message -> {
			// A reply completes undecoded, so the requester decodes it
			try {
				message.getPayload(null);
			} catch (BadFormatException e) {
				throw new IllegalStateException("Invalid PING response",e);
			}
			Result result=message.toResult();
			if (result.isError() || !(result.getValue() instanceof CVMLong)) {
				throw new IllegalStateException("Invalid PING response");
			}
			return result;
		});
	}

	/**
	 * Whether a failed acquisition shows the sender at fault: its value or its reply
	 * was bad, or it answered a data request with an error other than :LOAD.
	 * Load on either side, an unanswered request and local failures count
	 * neither way, as {@code convex.peer.ConnectionManager} treats a peer's :LOAD.
	 */
	private static boolean isSenderFault(Throwable failure) {
		if (failure instanceof ValidationException) return true;
		if (failure instanceof ResultException e) return !ErrorCodes.LOAD.equals(e.getResult().getErrorCode());
		return false;
	}

	private static Throwable unwrapCompletion(Throwable error) {
		while ((error instanceof java.util.concurrent.CompletionException
				|| error instanceof java.util.concurrent.ExecutionException) && error.getCause()!=null) {
			error=error.getCause();
		}
		return error;
	}

	private void inboundLoop() {
		try {
			while (inboundRunning || !inboundQueue.isEmpty()) {
				try {
					Message message=inboundQueue.poll(1,TimeUnit.SECONDS);
					if (message!=null) dispatchSafely(message);
				} catch (InterruptedException e) {
					if (inboundRunning) continue;
				} catch (Throwable e) {
					Utils.checkRequestFailure(e);
					log.warn("Unexpected propagation ingress failure: {}: {}",e.getClass().getSimpleName(),e.getMessage());
					log.debug("Propagation ingress failure",e);
				}
			}
		} catch (Error e) {
			// A failure of the JVM itself: stop taking messages, and say so. Refuse them
			// before recording, so whoever the failure wakes sees the group refusing.
			acceptingInbound=false;
			log.error("Propagation group stopped processing inbound messages",e);
			propagator.recordFailure("inbound processing",e);
		} finally {
			acceptingInbound=false;
			inboundRunning=false;
		}
	}

	private void dispatchSafely(Message message) {
		try {
			handle(message);
		} catch (Error e) {
			Utils.checkRequestFailure(e);
			messageFailures.log(e,"Rejected propagation message");
			closeFaultingConnection(message.getConnection());
		}
	}

	private void closeFaultingConnection(AConnection connection) {
		if (connection==null) return;
		try {
			retireConnection(connection);
		} catch (Exception ignored) {
			// Best effort.
		}
	}

	private boolean offerInboundBlocking(Message message) {
		if (!acceptingInbound) return false;
		try {
			boolean offered=inboundQueue.offer(message,Config.DEFAULT_INTERNAL_TIMEOUT,TimeUnit.MILLISECONDS);
			if (offered && !acceptingInbound) {
				inboundQueue.remove(message);
				return false;
			}
			return offered;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private void maintenanceLoop() {
		while (inboundRunning) {
			try {
				Thread.sleep(CONNECTION_SWEEP_INTERVAL);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
			sweepClosedConnections();
		}
	}

	void sweepClosedConnections() {
		HashSet<AConnection> candidates=new HashSet<>(connectionStats.keySet());
		candidates.addAll(inboundConnections);
		candidates.addAll(activeAcquirors.keySet());
		candidates.addAll(inboundQueue.trackedConnections());
		for (AConnection connection:candidates) if (connection.isClosed()) removeConnection(connection);
	}

	private ConnectionStats statsFor(AConnection connection) {
		if (connection==null) return null;
		if (connectionStats.size()>config.getMaxConnections()+64) sweepClosedConnections();
		return connectionStats.computeIfAbsent(connection,key -> new ConnectionStats());
	}

	private void recordReceived(ConnectionStats stats) {
		if (stats!=null) stats.messagesReceived++;
	}

	private void recordDecodeError(AConnection connection,ConnectionStats stats) {
		if (stats==null) return;
		stats.decodeErrors++;
		registerReject(connection,stats);
	}

	private void recordMergeReject(AConnection connection,ConnectionStats stats) {
		if (stats==null) return;
		stats.mergesRejected++;
		registerReject(connection,stats);
	}

	private void registerReject(AConnection connection,ConnectionStats stats) {
		stats.consecutiveRejects++;
		long limit=config.getMaxConsecutiveRejects();
		if (limit>0 && stats.consecutiveRejects>=limit && connection!=null && !connection.isClosed()) {
			closeFaultingConnection(connection);
		}
	}

	private void recordAccept(ConnectionStats stats) {
		if (stats==null) return;
		stats.mergesAccepted++;
		stats.consecutiveRejects=0;
	}

	private void recordNonMergeAccept(ConnectionStats stats) {
		if (stats!=null) stats.consecutiveRejects=0;
	}

	InboundStats getInboundStats() {
		long connections=0,received=0,accepted=0,rejected=0,decodeErrors=0;
		for (ConnectionStats stats:connectionStats.values()) {
			connections++;
			received+=stats.messagesReceived;
			accepted+=stats.mergesAccepted;
			rejected+=stats.mergesRejected;
			decodeErrors+=stats.decodeErrors;
		}
		return new InboundStats(connections,received,accepted,rejected,decodeErrors);
	}

	FairInboundQueue.QueueSnapshot getInboundQueueStats() {
		return inboundQueue.getQueueStats();
	}

	ConnectionInboundStats getInboundConnectionStats(AConnection connection) {
		ConnectionStats stats=(connection==null) ? null : connectionStats.get(connection);
		FairInboundQueue.ConnectionQueueSnapshot q=inboundQueue.getConnectionStats(connection);
		if (stats==null) {
			return new ConnectionInboundStats(0,0,0,0,q.backpressured(),
				q.queuedMessages(),q.queuedBytes(),q.maxObservedMessages(),q.maxObservedBytes());
		}
		return new ConnectionInboundStats(stats.messagesReceived,stats.mergesAccepted,
			stats.mergesRejected,stats.decodeErrors,q.backpressured(),
			q.queuedMessages(),q.queuedBytes(),q.maxObservedMessages(),q.maxObservedBytes());
	}

	private void returnLatticeResult(Message message,Result result) {
		ACell id=message.getRequestID();
		if (id==null || message.getConnection()==null) return;
		message.returnMessage(Message.createResult(result.withID(id)));
	}

	private void returnHandlerFailure(Message message,Exception failure) {
		log.warn("Error handling propagation message: {}",failure.getMessage());
		try {
			if (message.getRequestID()!=null) message.returnResult(Result.fromException(failure));
		} catch (Exception ignored) {
			// Best effort.
		}
	}

	private void stopAcquisitions() throws IOException {
		// Stop admission before collecting: a fetch recorded after this is turned away by its own check
		acceptingAcquisitions=false;
		ArrayList<Acquiror> acquisitions=new ArrayList<>();
		for (Set<Acquiror> values:activeAcquirors.values()) acquisitions.addAll(values);
		acquisitions.forEach(Acquiror::close);
		long timeout=config.getInboundShutdownTimeout();
		long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeout);
		// An interrupt does not cut the wait short: it is restored once the wait is over
		boolean interrupted=false;
		try {
			for (Acquiror acquiror:acquisitions) {
				while (true) {
					try {
						long remaining=deadline-System.nanoTime();
						if (remaining<=0 || !acquiror.awaitTermination(remaining,TimeUnit.NANOSECONDS)) {
							throw new IOException("Propagation acquisition shutdown incomplete after "+timeout+" ms");
						}
						break;
					} catch (InterruptedException e) {
						interrupted=true;
					}
				}
			}
		} finally {
			if (interrupted) Thread.currentThread().interrupt();
		}
	}

	/**
	 * Stops admitting new inbound connections and protocol messages, cancels pending
	 * verifications and acquisitions, and drains the inbound worker, while leaving
	 * established inbound sockets open so final broadcasts can be written to them.
	 */
	void stopIngress() throws IOException {
		// Stop admission before collecting acquisitions and workers: a connection
		// attached after this is turned away by its own check.
		acceptingInbound=false;
		inboundRunning=false;

		// Every cleanup step runs even when one acquisition or worker refuses to
		// stop. NodeServer isolates the eventual group failure, but the group should
		// still release everything else that it can.
		Cleanup cleanup=new Cleanup();
		cleanup.run(inboundVerifier::close);
		cleanup.run(this::stopAcquisitions);
		cleanup.run(this::stopInboundWorker);
		cleanup.run(this::stopMaintenance);
		cleanup.finish(IOException.class);
	}

	/** Closes all physical inbound connections owned by this endpoint and clears stats. */
	void closeInboundConnections() throws IOException {
		acceptingInbound=false;
		inboundRunning=false;
		Cleanup cleanup=new Cleanup();
		for (AConnection connection:Set.copyOf(inboundConnections)) {
			cleanup.run(() -> closeInboundConnection(connection));
		}
		connectionStats.clear();
		cleanup.finish(IOException.class);
	}

	@Override
	public void close() throws IOException {
		Cleanup cleanup=new Cleanup();
		cleanup.run(this::stopIngress);
		cleanup.run(this::closeInboundConnections);
		cleanup.finish(IOException.class);
	}

	/** Closes the queue, which wakes the worker once it has drained, and waits for it. */
	private void stopInboundWorker() throws IOException {
		// Never interrupt the worker: it may be inside store I/O, and NIO closes an
		// interrupted thread's file channel for every user of the store (#776).
		inboundQueue.close();
		Thread worker=inboundThread;
		if (worker==null) return;
		if (!ThreadUtils.joinUninterruptibly(worker,Duration.ofMillis(config.getInboundShutdownTimeout()))) {
			throw new IOException("Propagation ingress did not drain before timeout");
		}
		inboundThread=null;
	}

	private void stopMaintenance() throws IOException {
		Thread maintenance=maintenanceThread;
		if (maintenance==null) return;
		maintenance.interrupt();
		if (!ThreadUtils.joinUninterruptibly(maintenance,Duration.ofMillis(config.getInboundShutdownTimeout()))) {
			throw new IOException("Propagation maintenance did not stop before timeout");
		}
		maintenanceThread=null;
	}

	private void closeInboundConnection(AConnection connection) throws IOException {
		try {
			connection.close();
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			throw new IOException("Unable to close propagation inbound connection",e);
		} finally {
			removeConnection(connection);
		}
	}

	/** Immutable aggregate of connection-scoped ingress counters for one group. */
	record InboundStats(long connections,long messagesReceived,long mergesAccepted,
		long mergesRejected,long decodeErrors) {}

	/** Immutable per-connection ingress and fair-queue counters. */
	record ConnectionInboundStats(long messagesReceived,long mergesAccepted,long mergesRejected,
		long decodeErrors,long backpressured,int queuedMessages,long queuedBytes,
		int maxObservedMessages,long maxObservedBytes) {}

	private static final class ConnectionStats {
		long messagesReceived;
		long mergesAccepted;
		long mergesRejected;
		long decodeErrors;
		long consecutiveRejects;
	}

	/** Validates that a reverse message is bound to its admitted client identity. */
	private record AccountKeyBinding(convex.core.data.AccountKey key) {
		static AccountKeyBinding from(Convex peer,Message message) {
			var key=peer.getVerifiedPeer();
			AConnection connection=message.getConnection();
			if (key==null || connection==null || !key.equals(connection.getTrustedKey())) return null;
			return new AccountKeyBinding(key);
		}
	}
}
