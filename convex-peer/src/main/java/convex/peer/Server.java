package convex.peer;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

import javax.net.ssl.SSLContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.api.Convex;
import convex.core.Constants;
import convex.core.ErrorCodes;
import convex.core.Result;
import convex.core.SourceCodes;
import convex.core.cpos.Belief;
import convex.core.cpos.CPoSConstants;
import convex.core.cpos.Order;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.AccountStatus;
import convex.core.cvm.Migrations;
import convex.core.cvm.Address;
import convex.core.cvm.Keywords;
import convex.core.cvm.Peer;
import convex.core.cvm.State;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Cells;
import convex.core.data.Hash;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.SignedData;
import convex.core.data.AString;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.BadFormatException;
import convex.core.exceptions.InvalidDataException;
import convex.core.exceptions.MissingDataException;
import convex.core.exceptions.UpgradeError;
import convex.core.exceptions.ValidationException;
import convex.core.init.Init;
import convex.core.lang.RT;
import convex.core.message.AConnection;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.message.MessageType;
import convex.core.store.AStore;
import convex.core.util.Cleanup;
import convex.core.util.FileUtils;
import convex.core.util.FutureUtils;
import convex.core.util.Shutdown;
import convex.core.util.ThreadUtils;
import convex.core.util.Utils;
import convex.etch.EtchConfig;
import convex.etch.EtchStore;
import convex.etch.EtchUtils;
import convex.etch.EtchVerifier;
import convex.net.AServer;
import convex.net.IPUtils;
import convex.net.RequestFailures;
import convex.net.Transports;
import convex.net.ingress.Destination;
import convex.net.ingress.Ingress;
import convex.net.ingress.IngressLimits;
import convex.net.impl.netty.NettyServer;
import convex.net.impl.nio.NIOServer;


/**
 * A self-contained Peer Server that can be launched with a config.
 *
 * <p>The Server is the top-level coordinator for a Convex peer. It accepts inbound
 * messages, dispatches them to specialised components, and orchestrates the peer
 * lifecycle (launch, sync, persistence, shutdown).
 *
 * <p>Each major responsibility is handled by a dedicated threaded component:
 * <ul>
 *   <li>{@link TransactionHandler} — validates and batches client transactions into blocks</li>
 *   <li>{@link QueryHandler} — executes read-only queries against the latest consensus state</li>
 *   <li>{@link BeliefPropagator} — merges incoming beliefs and broadcasts updates to peers</li>
 *   <li>{@link CVMExecutor} — applies confirmed blocks to advance the CVM state machine</li>
 *   <li>{@link ConnectionManager} — maintains authenticated outbound connections to peers</li>
 * </ul>
 *
 * <p>"Programming is a science dressed up as art, because most of us don't
 * understand the physics of software and it's rarely, if ever, taught. The
 * physics of software is not algorithms, data structures, languages, and
 * abstractions. These are just tools we make, use, and throw away. The real
 * physics of software is the physics of people. Specifically, it's about our
 * limitations when it comes to complexity and our desire to work together to
 * solve large problems in pieces. This is the science of programming: make
 * building blocks that people can understand and use easily, and people will
 * work together to solve the very largest problems." ― Pieter Hintjens
 */
public class Server implements Closeable {
	public static final int DEFAULT_PORT = Constants.DEFAULT_PEER_PORT;
	
	static final Logger log = LoggerFactory.getLogger(Server.class.getName());

	/** Temporary Etch files awaiting deletion after their mappings are released. */
	private static final Set<File> TEMPORARY_STORE_FILES=ConcurrentHashMap.newKeySet();

	static {
		// Runs after every Etch close hook, when a final GC can release Java 21 mappings.
		Shutdown.addHook(Shutdown.TEMP_FILES,Server::cleanupTemporaryStoreFiles);
	}

	/**
	 * Logger for protocol upgrade lifecycle events (scheduled upgrade warnings,
	 * stake withdrawal, consensus halt). Kept separate from per-class loggers so
	 * operators and test configurations can route or filter upgrade alerts
	 * independently.
	 */
	static final Logger upgradeLog = LoggerFactory.getLogger("convex.peer.upgrade");

	private Consumer<Message> messageReceiveObserver=null;

	/** One per boundary, so each warns once of each kind of failure that warrants it. */
	private final RequestFailures dispatchFailures=new RequestFailures(log);
	private final RequestFailures decodeFailures=new RequestFailures(log);
	private final RequestFailures observerFailures=new RequestFailures(log);

	/**
	 * Manages authenticated outbound connections to other peers in the network.
	 */
	protected final ConnectionManager manager = new ConnectionManager(this);

	/**
	 * Merges incoming beliefs from peers and broadcasts consensus updates across the network.
	 */
	protected final BeliefPropagator propagator=new BeliefPropagator(this);

	/**
	 * Validates client transactions, batches them into blocks, and feeds them into consensus.
	 */
	protected final TransactionHandler transactionHandler=new TransactionHandler(this);

	/**
	 * Applies confirmed blocks to advance the CVM state machine and deliver results to clients.
	 */
	protected final CVMExecutor executor=new CVMExecutor(this);

	/**
	 * Executes read-only queries against the latest consensus state, independently of transaction processing.
	 */
	protected final QueryHandler queryHandler=new QueryHandler(this);

	/**
	 * Verifies connections opened to this peer, so that the cells staked peers push are stored
	 */
	private final InboundVerifier verifier=new InboundVerifier(this);

	/**
	 * Answers the control messages received on network connections.
	 */
	private final ControlHandler controlHandler=new ControlHandler(this);

	/**
	 * Decodes and routes the messages received on network connections, off the
	 * network threads. Created at launch.
	 */
	private Ingress ingress;

	/**
	 * Store to use for all threads associated with this server instance
	 */
	private final AStore store;

	/** True when this Server opened or created its store rather than receiving one. */
	private final boolean ownsStore;

	/** True when an owned Etch store is temporary and should be deleted on close. */
	private final boolean deleteStoreOnClose;

	/** Ensures an owned store is closed and retired exactly once. */
	private final AtomicBoolean storeClosed=new AtomicBoolean();

	/** Stable identity allows a closed Server to leave the process shutdown registry. */
	private final Runnable shutdownHook=this::close;
	private boolean shutdownHookRegistered;

	/**
	 * Configuration
	 */
	private final HashMap<Keyword, Object> config;

	/**
	 * Network server (Netty or NIO) that accepts inbound client and peer connections.
	 */
	private AServer nio;
	private NettyServer tls;

	private Server(HashMap<Keyword, Object> config, boolean ownsStore,
			boolean deleteStoreOnClose) throws ConfigException {
		this.config = config;
		this.ownsStore=ownsStore;
		this.deleteStoreOnClose=deleteStoreOnClose;
		
		// Critical to ensure we have the store set up before anything else. Stuff might break badly otherwise!
		this.store = Config.ensureStore(config);
		if (deleteStoreOnClose&&(store instanceof EtchStore etchStore)) {
			TEMPORARY_STORE_FILES.add(etchStore.getFile());
		}
	}

	private Peer establishPeer() throws ConfigException, LaunchException, InterruptedException {
		log.debug("Establishing Peer with store: {}",store);
		AKeyPair keyPair = Config.ensurePeerKey(config);
		if (keyPair==null) {
			log.warn("No keypair provided for Server, defaulting to generated keypair for testing purposes");
			keyPair=AKeyPair.generate();
			config.put(Keywords.KEYPAIR,keyPair);
			log.warn("Generated keypair with public key: "+keyPair.getAccountKey());
		}
		
		try {
			ACell rootKey = resolveRootKey(keyPair);

			// 1. Explicit backup file (.cad3 peer backup or .etch store snapshot)
			Object backupConfig = getConfig().get(Config.BACKUP_FILE);
			if (backupConfig != null) {
				Path backupPath = resolveBackupPath(backupConfig);
				return establishPeerFromBackupFile(keyPair, rootKey, backupPath);
			}

			// 2. Explicit in-memory peer data map
			Object suppliedPeerData = getConfig().get(Config.PEER_DATA);
			if (suppliedPeerData != null) {
				ensureTargetStoreEmptyForKey(rootKey);
				return readPeerData(keyPair, suppliedPeerData);
			}

			// 3. Strict store restore (e.g. direct-mounted Etch snapshot): never fall back to fresh genesis
			if (Boolean.TRUE.equals(getConfig().get(Config.REQUIRE_RESTORE))) {
				return restoreFromStoreStrict(keyPair, rootKey);
			}

			Object source=getConfig().get(Keywords.SOURCE);
			if (Utils.bool(source)) {
				Convex c=null;
				boolean synced=false;
				try {
					c=connectToSource(source,keyPair);
					c.setStore(getStore());
					Peer peer=syncPeer(keyPair,c);
					synced=true;
					return peer;
				} catch (TimeoutException e) {
					throw new LaunchException("Timeout trying to connect to remote peer");
				} catch (IllegalArgumentException e) {
					throw new LaunchException("Bad :SOURCE for peer launch",e);
				} catch (Exception e ) {
					// something else failed, probably an IOException
					throw new LaunchException("Failed to sync with remote peer host at: "+source,e);
				} finally {
					if (!synced && c!=null) c.close();
				}
			} 
			
			if (Utils.bool(getConfig().get(Keywords.RESTORE))) {
				Peer peer = Peer.restorePeer(store, keyPair, rootKey);
				if (peer != null) {
					log.info("Restored Peer with root data hash: {}",store.getRootHash());
					return peer;
				}
			} 
			
			// No sync or restored state, so use passed state
			Object suppliedState=config.get(Keywords.STATE);
			State genesisState = RT.ensureCVM(RT.cvm(suppliedState),State.class);
			if ((suppliedState!=null)&&(genesisState==null)) throw new LaunchException("Invalid :STATE for peer launch");
			if (genesisState!=null) {
				log.info("Defaulting to standard Peer startup with genesis state: "+genesisState.getHash());
			} else {
				AccountKey peerKey=keyPair.getAccountKey();
				// Fresh network: default to the latest protocol version unless pinned
				// lower with :protocol-version (a new network has no history to preserve)
				genesisState=Config.applyGenesisProtocol(Init.createState(List.of(peerKey)),getConfig());
				log.info("Created new genesis state: "+genesisState.getHash()+ " with initial peer: "+peerKey
						+" at protocol version "+genesisState.getProtocolVersion());
			}
			return Peer.createGenesisPeer(keyPair,genesisState);

		} catch (IOException e) {
			throw new LaunchException("IO Exception while establishing peer: "+e,e);
		} catch (IllegalArgumentException e) {
			throw new LaunchException("Invalid peer restore data: "+e.getMessage(),e);
		}
	}

	private ACell resolveRootKey(AKeyPair keyPair) {
		ACell rk = RT.cvm(config.get(Keywords.ROOT_KEY));
		return (rk == null) ? keyPair.getAccountKey() : rk;
	}

	private boolean isExplicitBackupRestore() {
		return config.containsKey(Config.BACKUP_FILE)
				|| config.containsKey(Config.PEER_DATA)
				|| Boolean.TRUE.equals(config.get(Config.REQUIRE_RESTORE));
	}

	private static Path resolveBackupPath(Object backupConfig) throws LaunchException {
		Path path;
		if (backupConfig instanceof Path p) path = p;
		else if (backupConfig instanceof File f) path = f.toPath();
		else if ((backupConfig instanceof String) || (backupConfig instanceof AString)) {
			path = FileUtils.getFile(backupConfig.toString()).toPath();
		} else {
			throw new LaunchException("Invalid :backup-file value: " + Utils.getClassName(backupConfig));
		}
		if (!Files.isRegularFile(path)) {
			throw new LaunchException("Backup file does not exist: " + path);
		}
		return path;
	}

	private Peer establishPeerFromBackupFile(AKeyPair keyPair, ACell rootKey, Path backupPath)
			throws IOException, LaunchException {
		if (EtchUtils.isEtchFile(backupPath)) {
			// Direct mount if target store is already this Etch file
			if ((store instanceof EtchStore es) && sameFile(es.getFile().toPath(), backupPath)) {
				return restoreFromStoreStrict(keyPair, rootKey);
			}
			// Copying from an Etch snapshot into a separate target store: refuse to clobber existing peer data
			ensureTargetStoreEmptyForKey(rootKey);
			EtchConfig etchConfig = Config.getEtchConfig(config);
			try (EtchStore snapshot = (etchConfig == null)
					? EtchStore.create(backupPath.toFile())
					: EtchStore.create(backupPath.toFile(), etchConfig)) {
				verifyEtchRootComplete(snapshot);
				AMap<Keyword, ACell> peerData = Peer.getPeerData(snapshot, rootKey);
				if (peerData == null) {
					throw new LaunchException("No peer data found in Etch snapshot for key: " + rootKey);
				}
				Peer restored = Peer.fromData(keyPair, peerData);
				// Materialise the full reachable tree into the target store before closing the snapshot
				Peer persisted = persistPeerData(restored);
				store.flush();
				log.info("Restored Peer from Etch snapshot {} into store {}", backupPath, store);
				return persisted;
			}
		}

		// CAD3 backup file (as produced by `convex peer backup`)
		ensureTargetStoreEmptyForKey(rootKey);
		ACell loaded;
		try {
			loaded = FileUtils.loadCAD3(backupPath, store);
		} catch (BadFormatException e) {
			throw new LaunchException("Invalid CAD3 backup file: " + backupPath, e);
		}
		return readPeerData(keyPair, loaded);
	}

	private static Peer readPeerData(AKeyPair keyPair, Object suppliedPeerData) throws LaunchException {
		AMap<Keyword, ACell> peerData = RT.castMap(RT.cvm(suppliedPeerData));
		if (peerData == null) {
			throw new LaunchException("Invalid peer backup data: expected map");
		}
		Peer restored = Peer.fromData(keyPair, peerData);
		log.info("Restored Peer from backup data with genesis {}", restored.getGenesisState().getHash());
		return restored;
	}

	private Peer restoreFromStoreStrict(AKeyPair keyPair, ACell rootKey) throws IOException, LaunchException {
		if (store instanceof EtchStore es) {
			verifyEtchRootComplete(es);
		}
		Peer peer = Peer.restorePeer(store, keyPair, rootKey);
		if (peer == null) {
			throw new LaunchException("No peer data found in store " + store + " for key: " + rootKey);
		}
		log.info("Restored Peer from store with root data hash: {}", store.getRootHash());
		return peer;
	}

	private void ensureTargetStoreEmptyForKey(ACell rootKey) throws IOException, LaunchException {
		ACell root=store.getRootData();
		if (root==null) return;
		if (!(root instanceof AMap<?,?> entries)) {
			throw new LaunchException("Target store has a non-map root: "+store);
		}
		if (entries.containsKey(rootKey)) {
			throw new LaunchException("Target store " + store + " already contains data for key "
					+ rootKey + "; use a fresh Etch store file");
		}
	}

	private static void verifyEtchRootComplete(EtchStore etchStore) throws IOException, LaunchException {
		Hash rootHash = etchStore.getRootHash();
		if (rootHash == null) {
			throw new LaunchException("Etch store has no root data: " + etchStore);
		}
		List<Hash> missing = EtchVerifier.findMissing(etchStore.getEtch(), rootHash);
		if (!missing.isEmpty()) {
			throw new LaunchException("Etch store " + etchStore + " is incomplete: missing "
					+ missing.size() + " cell(s) starting with " + missing.get(0));
		}
	}

	private static boolean sameFile(Path a, Path b) {
		try {
			return Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b);
		} catch (IOException e) {
			return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
		}
	}

	/**
	 * Opens the client a peer syncs from and keeps as its link to its launch source. A
	 * Server source gets an in-process client with this peer's key pair, so that the
	 * source can challenge the link; any other source is connected as
	 * {@link Convex#connect(Object)} does.
	 *
	 * @param source Launch source: a Convex client, a Server, or a peer address
	 * @param keyPair This peer's key pair
	 * @return Client connected to the source
	 */
	static Convex connectToSource(Object source, AKeyPair keyPair) throws IOException, TimeoutException, InterruptedException {
		if (source instanceof Server s) return Convex.connect(s,null,keyPair);
		return Convex.connect(source);
	}

	public Peer syncPeer(AKeyPair keyPair, Convex convex) throws LaunchException, InterruptedException {
		// Peer sync case
		try {
			log.info("Attempting Peer Sync with: "+convex);
			long timeout = establishTimeout();
			
			// Sync status and genesis state
			Result result = convex.requestStatusSync(timeout);
			AMap<Keyword,ACell> status = API.ensureStatusMap(result.getValue());
			if ((result.isError()) || status == null) {
				throw new LaunchException("Bad status message from remote Peer: "+result);
			}
			
			Hash beliefHash=RT.ensureHash(status.get(Keywords.BELIEF));
			AccountKey remotePeerKey=RT.ensureAccountKey(status.get(Keywords.PEER));
			Hash genesisHash=RT.ensureHash(status.get(Keywords.GENESIS));
			Hash stateHash=RT.ensureHash(status.get(Keywords.STATE));
			CVMLong remoteStatePosition=RT.ensureLong(status.get(Keywords.STATE_POSITION));
			
			if (beliefHash==null) {
				throw new LaunchException("Remote peer did not provide a Belief hash");
			}
			if (remotePeerKey==null) {
				throw new LaunchException("Remote peer did not provide a Peer key");
			}
			if (genesisHash==null) {
				throw new LaunchException("Remote peer did not provide genesis hash");
			}
			
			log.debug("Attempting to sync remote state: "+stateHash + " on network: "+genesisHash);
			State genF=RT.ensureCVM(FutureUtils.getOrCancel(convex.acquire(genesisHash),timeout,TimeUnit.MILLISECONDS),State.class);
			log.debug("Retrieved Genesis State: "+genesisHash);
			
			// Belief acquisition
			log.debug("Attempting to obtain peer Belief: "+beliefHash);
			Belief belF=null;
			long timeElapsed=0;
			while (belF==null) {
				try {
					// Cancelled on timeout: a retry resumes from the cells already stored
					belF=RT.ensureCVM(FutureUtils.getOrCancel(convex.acquire(beliefHash),timeout,TimeUnit.MILLISECONDS),Belief.class);
				} catch (TimeoutException te) {
					timeElapsed+=timeout;
					log.info("Still waiting for Belief sync after "+timeElapsed/1000+"s");
				}
			}
			log.info("Retrieved Peer Belief: "+beliefHash+ " with memory size: "+belF.getMemorySize());
	
			SignedData<Order> peerOrder=belF.getOrders().get(remotePeerKey);

			
			if (peerOrder!=null) {
				// We got an order from remote peer, so assume correct
				SignedData<Order> newOrder=keyPair.signData(peerOrder.getValue());
				belF=belF.withOrders(belF.getOrders().assoc(keyPair.getAccountKey(),newOrder));
			} else {
				// No order, so start with an empty Ordering
				SignedData<Order> newOrder=keyPair.signData(Order.create());
				belF=belF.withOrders(belF.getOrders().assoc(keyPair.getAccountKey(),newOrder));
			}

			Peer peer=Peer.create(keyPair, genF, belF);
			if (remoteStatePosition!=null) {
				long targetPosition=remoteStatePosition.longValue();
				if (stateHash==null) {
					throw new LaunchException("Remote peer advertised a state position without a state hash");
				}
				try {
					peer=peer.recalcState(0,targetPosition);
				} catch (IllegalArgumentException e) {
					throw new LaunchException("Remote peer advertised invalid state position " + targetPosition,e);
				}

				Hash localStateHash=peer.getConsensusState().getHash();
				if (!localStateHash.equals(stateHash)) {
					log.warn("STATE REPLAY DIVERGENCE at position {}: local state {} differs from remote peer {} state {}. Retaining locally replayed state.",
							targetPosition,localStateHash,remotePeerKey,stateHash);
				} else {
					log.info("Locally replayed and verified state {} at position {}",localStateHash,targetPosition);
				}
			} else {
				// Older status responses cannot qualify their state hash with a position.
				// Still complete local replay before networking, but do not compare unlike snapshots.
				peer=peer.recalcState(0);
				log.info("Remote peer did not advertise a state position; locally replayed finalised Order to position {} without a remote state comparison",
						peer.getStatePosition());
			}
			// The manager verifies its links by challenge, which needs a key pair to sign with
			if (convex.getKeyPair()==null) convex.setKeyPair(keyPair);
			// Ownership transfers to the manager only after the complete sync is valid.
			if (!getConnectionManager().addConnection(remotePeerKey,convex)) {
				throw new LaunchException("Connection manager closed during peer sync");
			}
			return peer;
		} catch (ExecutionException | InvalidDataException e) {
			throw new LaunchException("Erring while trying to sync peer",e);
		}  catch (TimeoutException e) {
			throw new LaunchException("Timeout attempting to sync peer",e);
		}
	}

	private long establishTimeout() {
		Object maybeTimeout=getConfig().get(Keywords.TIMEOUT);
		if (maybeTimeout==null) return Config.PEER_SYNC_TIMEOUT;
		return Utils.toInt(maybeTimeout);
	}

	/**
	 * Creates a new (unlaunched) Server with a given config.
	 *
	 * @param config Server configuration map. Will be defensively copied.
	 *
	 * @return New Server instance
	 * @throws ConfigException If Peer configuration failed, possible multiple causes
	 */
	public static Server create(HashMap<Keyword, Object> config) throws ConfigException {
		Object storeConfig=config.get(Keywords.STORE);
		return create(config,isStoreOwned(storeConfig),isTemporaryStore(storeConfig));
	}

	/** Creates a Server after an earlier configuration step materialised its store. */
	static Server create(HashMap<Keyword,Object> config, boolean ownsStore,
			boolean deleteStoreOnClose) throws ConfigException {
		return new Server(new HashMap<>(config),ownsStore,deleteStoreOnClose);
	}

	/** An actual store instance is borrowed; every other supported form is materialised here. */
	static boolean isStoreOwned(Object storeConfig) {
		return !(storeConfig instanceof AStore);
	}

	/** Default and explicit {@code temp} stores are disposable; file stores are persistent. */
	static boolean isTemporaryStore(Object storeConfig) {
		if (storeConfig==null) return true;
		if ((storeConfig instanceof String)||(storeConfig instanceof AString)) {
			return "temp".equals(storeConfig.toString());
		}
		// Config.ensureStore falls back to a temporary store for unsupported values.
		return !(storeConfig instanceof AStore);
	}

	private void observeMessageReceived(Message m) {
		Consumer<Message> obs=messageReceiveObserver;
		if (obs==null) return;
		try {
			obs.accept(m);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			// An observer's failure is not the message's: it is still processed
			observerFailures.log(e,"Message receive observer failed");
		}
	}
	
	public void setMessageReceiveObserver(Consumer<Message> observer) {
		this.messageReceiveObserver=observer;
	}

	/**
	 * Gets the current Belief held by this Peer
	 *
	 * @return Current Belief
	 */
	public Belief getBelief() {
		return getPeer().getBelief();
	}

	/**
	 * Gets the current Peer data structure for this {@link Server}.
	 *
	 * @return Current Peer data
	 */
	public Peer getPeer() {
		return executor.getPeer();
	}

	/**
	 * Gets a future completing with this Server's Peer once its state has been computed to
	 * at least the given block position. A real signal to wait on rather than polling
	 * {@link #getPeer()} — state position advances asynchronously on the executor thread,
	 * so a caller reading it straight after launch may observe an earlier position.
	 *
	 * @param position Block position the state must reach
	 * @return Future completing with the Peer at or beyond that state position
	 */
	public CompletableFuture<Peer> awaitStatePosition(long position) {
		return executor.awaitStatePosition(position);
	}

	/**
	 * Gets the desired host name for this Peer
	 * @return Hostname String
	 */
	public String getHostname() {
		return (String) config.get(Keywords.URL);
	}

	/**
	 * Launch the Peer Server, including all main server threads. A launch that fails
	 * closes this Server.
	 * @throws LaunchException if the launch fails, or this Server has been closed
	 * @throws InterruptedException if interrupted while launching
	 */
	public synchronized void launch() throws LaunchException, InterruptedException {
		if (closed) throw new LaunchException("Server has been closed");
		if (isRunning) return; // in case of double launch
		isRunning=true;
		try {
			Object configuredPort=config.get(Keywords.PORT);
			Integer port=configuredPort==null?null:Utils.toInt(configuredPort);
			if (port!=null && (port<Config.NO_LISTENER || port>65535)) throw new ConfigException("Invalid peer port");
			if (Config.NO_LISTENER.equals(port) && config.get(Config.TLS_PORT)!=null) {
				throw new ConfigException("Cannot configure a TLS port when peer listeners are disabled");
			}
			Object bind=config.get(Keywords.BIND_ADDRESS);
			InetAddress address=null;
			if (bind!=null) {
				address=io.netty.util.NetUtil.createInetAddressFromIpAddressString(bind.toString());
				if (address==null) throw new ConfigException("Peer bind address must be an IP literal");
			}

			// Establish Peer state
			Peer peer = establishPeer();

			// Ensure Peer is stored in executor before any optional recalculation
			executor.setPeer(peer);

			HashMap<Keyword, Object> config = getConfig();


			if (config.containsKey(Keywords.RECALC)) try {
				Object o=config.get(Keywords.RECALC);
				if (o!=null) {
					Long pos=Utils.toLong(o);
					executor.recalcState(pos);
				}
			} catch (Exception e) {
				throw new LaunchException("Launch failed to recalculate state: "+e,e);
			}

			// Persist the exact state that will be exposed before networking begins
			executor.persistPeerData();
			if (isExplicitBackupRestore()) {
				// Make restored backup data durable and GC-safe immediately on disk
				store.flush();
			}

			if (!Config.NO_LISTENER.equals(port)) launchListeners(port,address);

			// set running status now, so that loops don't immediately terminate
			isRunning = true;

			// Close server on shutdown, should be before Etch stores in priority
			Shutdown.addHook(Shutdown.SERVER,shutdownHook);
			shutdownHookRegistered=true;

			// Start threaded components
			manager.start();
			controlHandler.start();
			queryHandler.start();
			propagator.start();
			transactionHandler.start();
			executor.start();

			// If a restored peer also has a bootstrap source peer, connect outbound to rejoin the network
			if (isExplicitBackupRestore() && Utils.bool(config.get(Keywords.SOURCE))) {
				connectBootstrapSource(config.get(Keywords.SOURCE));
			}

			goLive();
			if (nio==null) log.info("Peer {} started without a listener",getPeerKey());
			else log.info("Peer {} listening on {}",getPeerKey(),nio.getHostAddress());
		} catch (ConfigException e) {
			throw closeAfterFailedLaunch(new LaunchException("Launch failed due to config problem: "+e,e));
		} catch (IOException e) {
			throw closeAfterFailedLaunch(new LaunchException("Launch failed due to IO Error: "+e,e));
		} catch (Throwable e) {
			closeAfterFailedLaunch(e);
			throw e;
		}
	}

	@SuppressWarnings("deprecation")
	private void launchListeners(Integer port,InetAddress address) throws ConfigException,IOException,InterruptedException {
		if (Config.USE_NETTY_SERVER) {
			this.nio=NettyServer.create(this);
		} else {
			this.nio= NIOServer.create(this);
		}
		nio.setDisconnectAction(verifier::forget);

		// Before the listeners, which register each connection they accept with it.
		// Every connection here was opened to this peer: a verified one is a staked peer's own link
		ingress=new Ingress("Peer server",IngressLimits.defaults(),AConnection::isVerified,
			e -> requestShutdown("JVM failure in ingress",e,false));
		if (nio instanceof NettyServer ns) {
			ns.setIngress(ingress,this::receiveMessage);
		} else if (nio instanceof NIOServer ns) {
			ns.setIngress(ingress,this::receiveMessage);
		}
		nio.setBindAddress(address);
		nio.setPort(port);
		nio.launch();

		Object tlsPort=config.get(Config.TLS_PORT);
		if (tlsPort!=null) {
			int securePort=Utils.toInt(tlsPort);
			if (securePort<0 || securePort>65535) throw new ConfigException("Invalid TLS port");
			tls=NettyServer.create(this);
			tls.setDisconnectAction(verifier::forget);
			tls.setIngress(ingress,this::receiveMessage);
			tls.setBindAddress(address);
			tls.setPort(securePort);
			Object context=config.get(Config.TLS_CONTEXT);
			if (context!=null && !(context instanceof SSLContext)) {
				throw new ConfigException("TLS context must be an SSLContext");
			}
			tls.setSSLContext(context==null ? Transports.defaultSSLContext() : (SSLContext)context);
			tls.launch();
		}
	}

	/** Closes this Server after a failed launch, keeping the launch failure primary. */
	private <T extends Throwable> T closeAfterFailedLaunch(T failure) {
		try {
			close(false);
		} catch (Throwable e) {
			failure.addSuppressed(e);
		}
		return failure;
	}

	private void goLive() {
		isLive=true;
	}

	/**
	 * Dispatches a decoded inbound message to the appropriate handler.
	 *
	 * <p>Client requests are offered to bounded queues and may request connection
	 * backpressure when full. BELIEF propagation, and DATA from a verified connection,
	 * is offered once to its dedicated queue and dropped if full. Lightweight control
	 * messages are handled inline.
	 *
	 * <p>Non-blocking: a single {@code queue.offer()} and return. If the target queue
	 * is full, returns that queue as a {@link Destination} instead of an error: an
	 * ingress keeps the message until the destination signals room, and a caller that
	 * may wait tests it to wait for space for a bounded time.
	 *
	 * <p>SECURITY: Must anticipate malicious or malformed messages.
	 *
	 * @param m Message to process (already decoded)
	 * @return the Destination of a saturated request queue, otherwise null
	 */
	public Predicate<Message> processMessage(Message m) {
		try {
			MessageType type = m.getType();
			switch (type) {
			case TRANSACT:
				if (transactionHandler.offerTransaction(m)) return null;
				return transactionHandler.getDestination();

			case QUERY: case DATA_REQUEST:
				if (queryHandler.offerQuery(m)) return null;
				return queryHandler.getDestination();

			// Propagation is best-effort. A full queue drops this update rather than
			// pausing the connection and blocking later protocol messages.
			case BELIEF:
				processBelief(m);
				return null;
			case DATA:
				processData(m);
				return null;
			case CHALLENGE:
				processChallenge(m);
				return null;
			case GOODBYE:
				processClose(m);
				return null;
			case STATUS:
				processStatus(m);
				return null;
			case PING:
				processPing(m);
				return null;
			case COMMAND:
				return null;
			case RESULT:
				// Not a reply to any request this peer sent: ignore it (CAD015)
				return null;
			default:
				returnError(m,ErrorCodes.FORMAT,Strings.UNRECOGNISED_MESSAGE_TYPE);
				manager.handleBadInput(m.getConnection(),new BadFormatException("Unrecognised message type"));
				return null;
			}
		} catch (MissingDataException e) {
			// Before the catch-all: the reply names the missing data
			Hash missingHash = e.getMissingHash();
			log.debug("Missing data: {} in message of type {}", missingHash, m.getType());
			returnBestEffort(m,Result.error(ErrorCodes.MISSING, Strings.create("Missing data: "+missingHash)).withSource(SourceCodes.PEER));
			return null;
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			dispatchFailures.log(e,"Failed to process {} message",m.getType());
			returnBestEffort(m,RequestFailures.reply(e));
			return null;
		}
	}

	/**
	 * Offers DATA from a verified connection to the propagation queue, so it retains wire
	 * order off the I/O thread. DATA from any other connection is ignored, and starts
	 * verification of that connection: an update it preceded completes through the
	 * missing-data fetch.
	 */
	private boolean processData(Message message) {
		AConnection connection=message.getConnection();
		if (connection==null || !connection.isVerified()) {
			verifier.maybeStart(connection);
			return false;
		}
		return propagator.queuePropagation(message);
	}

	/** The verifier of connections opened to this peer. For tests. */
	InboundVerifier getInboundVerifier() {
		return verifier;
	}

	/**
	 * Stores the cells of a DATA message from a verified connection, on the Belief
	 * propagator thread.
	 */
	void stageData(Message message) throws IOException, BadFormatException {
		AVector<?> payload=RT.ensureVector(message.getPayload());
		// Bounded by the inbound message length only: novelty has no cell-count limit
		if (payload==null || payload.count()<2 || !MessageTag.DATA.equals(payload.get(0))) {
			throw new BadFormatException("Invalid DATA message format");
		}
		for (long i=1; i<payload.count(); i++) {
			ACell cell=payload.get(i);
			if (cell==null || cell.isEmbedded()) {
				throw new BadFormatException("DATA message contains invalid cell");
			}
			Cells.store(cell,store);
		}
	}

	/**
	 * Delivers an inbound message on the caller's thread: decodes payload, observes,
	 * and dispatches, handling control messages inline. This is the entry point for
	 * local clients such as ConvexLocal.
	 *
	 * @param m Message to deliver
	 * @return the Destination of a saturated request queue, otherwise null
	 */
	public Predicate<Message> deliverMessage(Message m) {
		if (!prepareMessage(m)) return null;
		return processMessage(m);
	}

	/**
	 * Takes a message received on a network connection, on an ingress worker. As
	 * {@link #deliverMessage(Message)}, except that control messages go to the
	 * control handler.
	 *
	 * @param m Message received
	 * @return null if placed or handled, otherwise the destination that refused it
	 */
	Predicate<Message> receiveMessage(Message m) {
		if (!prepareMessage(m)) return null;
		switch (m.getType()) {
			case PING: case STATUS: case CHALLENGE: case GOODBYE:
				return controlHandler.offer(m);
			default:
				return processMessage(m);
		}
	}

	/**
	 * Completes a reply, or decodes and observes a message for dispatch.
	 *
	 * @return true if the message is to be dispatched
	 */
	private boolean prepareMessage(Message m) {
		if (completeReply(m)) return false;
		try {
			m.getPayload(getStore());
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			decodeFailures.log(e,"Failed to decode message");
			try {
				ACell id = m.getRequestID();
				m.returnMessage(Message.createResult(RequestFailures.reply(e).withID(id)));
			} catch (Throwable e2) {
				// best effort -- connection may be bad
				Utils.checkRequestFailure(e2);
			}
			// After the reply. A validation failure here is in the message's own encoding
			if (e instanceof ValidationException bad) manager.handleBadInput(m.getConnection(),bad);
			return false;
		}
		observeMessageReceived(m);
		return true;
	}

	/**
	 * Completes a reply to a request this peer sent on the message's connection, such
	 * as a fetch of data missing from an update. Matching reads only the reply's ID:
	 * the requester decodes it with its own store.
	 */
	private boolean completeReply(Message m) {
		AConnection connection=m.getConnection();
		if (connection==null) return false;
		try {
			return connection.completeRequest(m);
		} catch (BadFormatException e) {
			return false;
		}
	}

	/**
	 * Takes a DATA_REQUEST that arrives on one of this peer's own connections to other
	 * peers, handling it as one from any inbound connection.
	 *
	 * @param m DATA_REQUEST message
	 * @return the query Destination if the query queue is full, otherwise null
	 */
	Predicate<Message> deliverDataRequest(Message m) {
		if (queryHandler.offerQuery(m)) return null;
		return queryHandler.getDestination();
	}

	/**
	 * Gets the current consensus state for this Peer Server
	 * @return Current consensus state
	 */
	public State getState() {
		return getPeer().getConsensusState();
	}


	/**
	 * Called by a remote peer to close connections to the remote peer.
	 *
	 */
	protected void processClose(Message m) {
		m.closeConnection();
	}

	/**
	 * Best-effort error return to the sender of a message.
	 * Silently ignores failures (message may not have a return handler or ID).
	 */
	private boolean returnError(Message m, Keyword errorCode, AString message) {
		return returnBestEffort(m,Result.error(errorCode, message).withSource(SourceCodes.PEER));
	}

	/**
	 * Replies to a message if it can: a message type may have no return handler, or its
	 * connection may have failed.
	 */
	static boolean returnBestEffort(Message m, Result r) {
		try {
			return m.returnResult(r);
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			return false;
		}
	}

	/**
	 * Gets the number of belief broadcasts made by this Peer
	 * @return Count of broadcasts from this Server instance
	 */
	public long getBroadcastCount() {
		return propagator.getBeliefBroadcastCount();
	}
	
	/**
	 * Gets the number of beliefs received by this Peer
	 * @return Count of the beliefs received by this Server instance
	 */
	public long getBeliefReceivedCount() {
		return propagator.beliefReceivedCount;
	}



	/**
	 * Gets the Peer controller Address
	 * @return Peer controller Address, or null if peer is not registered
	 */
	public Address getPeerController() {
		return getPeer().getController();
	}

	/**
	 * Adds a complete locally acquired Belief to the merge queue.
	 * @param acquiredBelief complete Belief already acquired into this server's store
	 * @return true if queued, false if the bounded queue is full
	 */
	public boolean queueBelief(Belief acquiredBelief) {
		return propagator.queueBelief(acquiredBelief);
	}
	
	/**
	 * Responds to a PING with the peer's current timestamp.
	 */
	protected void processPing(Message m) {
		ACell id = m.getRequestID();
		if (id == null) return;
		m.returnResult(Result.create(id, CVMLong.create(Utils.getCurrentTimestamp())));
	}

	protected void processStatus(Message m) {
		// We can ignore payload
		ACell reply = getStatusData();
		
		// TODO for 0.9.0 ACell reply = getStatusMap();
		
		Result r=Result.create(m.getID(), reply);
		m.returnResult(r);
	}

	/**
	 * Gets the status vector for the Peer
	 * 0 = latest belief hash
	 * 1 = states vector hash
	 * 2 = genesis state hash
	 * 3 = peer key
	 * 4 = consensus state hash
	 * 5 = consensus point
	 * 6 = proposal point
	 * 7 = ordering length
	 * 8 = consensus point vector
	 * 9 = locally computed state position
	 * 10 = maximum protocol version supported by this release
	 * @return Status vector
	 */
	public AVector<ACell> getStatusData() {
		return getStatusData(getPeer());
	}

	/**
	 * Gets the status vector for a Peer, laid out as {@link #getStatusData()} describes.
	 * Shared with in-process clients that answer STATUS requests without a Server.
	 * @param peer Peer to report on
	 * @return Status vector
	 */
	public static AVector<ACell> getStatusData(Peer peer) {
		Belief belief=peer.getBelief();
		
		State state=peer.getConsensusState();
		
		Hash beliefHash=belief.getHash();
		Hash stateHash=state.getHash();
		Hash genesisHash=peer.getNetworkID();
		AccountKey peerKey=peer.getPeerKey();
		Hash consensusHash=state.getHash();
		
		Order order=belief.getOrder(peerKey);
		CVMLong cp = CVMLong.create(order.getConsensusPoint()) ;
		CVMLong pp = CVMLong.create(order.getProposalPoint()) ;
		CVMLong op = CVMLong.create(order.getBlockCount()) ;
		AVector<CVMLong> cps = Vectors.of(Utils.toObjectArray(order.getConsensusPoints())) ;

		CVMLong statePosition=CVMLong.create(peer.getStatePosition());
		CVMLong supportedProtocolVersion=CVMLong.create(Migrations.MAX_VERSION);
		AVector<ACell> reply=Vectors.of(beliefHash,stateHash,genesisHash,peerKey,consensusHash,
				cp,pp,op,cps,statePosition,supportedProtocolVersion);
		assert(reply.count()==Config.STATUS_COUNT);
		return reply;
	}
	
	public AMap<Keyword,ACell> getStatusMap() {
		return Maps.zipMap(API.STATUS_KEYS,getStatusData());
	}

	private void processChallenge(Message m) {
		manager.processChallenge(m, getPeer());
	}

	/**
	 * Process an incoming message that represents a Belief. Whoever sent it, each
	 * Order it carries is judged on its own (signature, stake and age), so it joins the
	 * ordered propagation queue behind any DATA from the same connection. The cells it
	 * carries are kept only if the connection is verified. A Belief from an unverified
	 * connection also starts verification of that connection.
	 * @param m Belief message to process
	 * @return true if queued, false if the queue is full and the Belief was dropped
	 */
	protected boolean processBelief(Message m) {
		boolean queued=propagator.queuePropagation(m);
		verifier.maybeStart(m.getConnection());
		return queued;
	}

	/**
	 * Gets the port that this Server is currently accepting connections on
	 * @return Port number, or null when running without a listener
	 */
	public Integer getPort() {
		return nio==null?null:nio.getPort();
	}

	/** Returns the number of active inbound client connections. */
	public int getInboundConnectionCount() {
		return (nio==null?0:nio.getClientConnectionCount()) + ((tls==null) ? 0 : tls.getClientConnectionCount());
	}

	/** Actual additional TLS listener port, or null when TLS is disabled. */
	public Integer getTLSPort() {
		return (tls==null) ? null : tls.getPort();
	}

	/**
	 * Writes the Peer data to the configured store.
	 * 
	 * Note: Does not flush buffers to disk. 
	 *
	 * This will overwrite any previously persisted peer data.
	 * @return Updated Peer value with persisted data, sharing the current Peer's transaction index
	 * @throws IOException In case of any IO Error
	 */
	public Peer persistPeerData() throws IOException {
		return persistPeerData(getPeer());
	}

	/**
	 * Writes the given Peer's data to the configured store, as {@link #persistPeerData()}
	 * does for the current Peer.
	 *
	 * @param peer Peer to persist
	 * @return Peer value with persisted data, sharing the given Peer's transaction index
	 * @throws IOException In case of any IO Error
	 */
	@SuppressWarnings("unchecked")
	Peer persistPeerData(Peer peer) throws IOException {
		AMap<Keyword,ACell> peerData = peer.toData();

		// Set up root key for Peer persistence. Default is Peer Account Key
		ACell rk=RT.cvm(config.get(Keywords.ROOT_KEY));
		if (rk==null) rk=peer.getPeerKey();
		ACell rootKey=rk;

		AMap<ACell,ACell> currentRootData=store.getRootData();
		if (currentRootData==null) currentRootData=Maps.empty();
		AMap<ACell,ACell> newRootData = currentRootData.assoc(rootKey, peerData);

		newRootData=store.setRootData(newRootData).getValue();

		// ensure specific values are persisted, might be needed for lookup
		store.storeTopRef(peer.getGenesisState().getRef(), Ref.PERSISTED, null);
		store.storeTopRef(peer.getBelief().getRef(), Ref.PERSISTED, null);

		peerData=(AMap<Keyword, ACell>) newRootData.get(rootKey);
		log.debug( "Stored peer data with hash: {}", peerData.getHash().toHexString());
		return Peer.fromData(peer.getKeyPair(), peerData).withIndexFrom(peer);
	}

	/**
	 * Future to complete with timestamp at time of shutdown
	 */
	private CompletableFuture<Long> shutdownFuture=new CompletableFuture<Long>();

	/** Set by the first close, under this Server's lock, which launch also holds */
	private boolean closed;

	@Override
	public void close() {
		close(true);
	}

	/**
	 * Shuts this peer down from one of its own threads. The shutdown runs on a thread of
	 * its own, so the calling thread can return and be joined.
	 *
	 * @param reason Why the peer is shutting down
	 * @param cause Failure that requires it
	 * @param checkpoint Whether to write the final checkpoint
	 */
	void requestShutdown(String reason, Throwable cause, boolean checkpoint) {
		log.error("Shutting down peer: {}",reason,cause);
		// Not on the caller's thread: close joins the components, the caller's among them,
		// and it holds this Server while it does, which a second close would wait on.
		// A platform thread: holding this Server while it joins would pin a virtual
		// thread's carrier
		Thread.ofPlatform().name("Peer shutdown").start(() -> {
			try {
				close(checkpoint);
			} catch (Throwable e) {
				log.error("Peer shutdown failed",e);
			}
		});
	}

	/**
	 * Performs normal shutdown, optionally writing a final peer checkpoint. Every step
	 * runs whatever an earlier one threw; the first failure is thrown at the end.
	 */
	private synchronized void close(boolean persist) {
		if (closed) return;
		closed=true;
		// Only a launched Server has state to checkpoint
		boolean launched=isRunning;
		Peer startingPeer=getPeer();
		AccountKey peerKey=(startingPeer==null)?null:startingPeer.getPeerKey();
		log.debug("Peer shutdown starting for {}",peerKey);
		isLive=false;
		isRunning = false;

		Cleanup cleanup=new Cleanup();
		cleanup.run(this::removeShutdownHook);

		// Close manager, we don't want any management actions during shutdown!
		cleanup.run(manager::close);

		// Stop ingress before worker/store shutdown: listeners first, so nothing more is admitted
		if (nio!=null) cleanup.run(nio::close);
		if (tls!=null) cleanup.run(tls::close);
		if (ingress!=null) cleanup.run(ingress::close);
		// After ingress, so that no new verification starts
		cleanup.run(verifier::close);
		cleanup.run(controlHandler::close);

		// Shut down propagator, no point sending any more Beliefs
		cleanup.run(propagator::close);
		cleanup.run(queryHandler::close);
		cleanup.run(transactionHandler::close);
		cleanup.run(executor::close);

		cleanup.run(() -> stopComponentsAndCheckpoint(persist&&launched));
		cleanup.run(this::closeOwnedStore);
		log.info("Peer shutdown complete for {}",peerKey);
		// Last: a caller waiting for shutdown may then rely on everything above
		shutdownFuture.complete(Utils.getCurrentTimestamp());
		cleanup.finish();
	}

	/** Waits for the closed components to stop, then writes the final checkpoint if asked. */
	private void stopComponentsAndCheckpoint(boolean persist) {
		boolean writersStopped=awaitComponentsStopped(
			controlHandler,queryHandler,propagator,transactionHandler,executor);
		// A fetch of missing Belief data writes to the store too; bounded by its own timeout
		writersStopped&=propagator.awaitFetchStopped(manager.getPollDelay());
		// Result deliveries never wait on a client, so they end soon after their connections close
		if (!transactionHandler.awaitDeliveriesStopped(Config.DEFAULT_INTERNAL_TIMEOUT)) {
			log.warn("Transaction result deliveries still running at peer shutdown");
		}
		if (!persist || (getPeer()==null) || Boolean.FALSE.equals(getConfig().get(Keywords.PERSIST))) return;
		if (!writersStopped) {
			log.error("Peer writers did not stop cleanly; skipping the final checkpoint for "
					+store+" and leaving recovery to the operator");
			return;
		}
		try {
			executor.persistPeerData();
			// Normal state publication remains buffered. An orderly shutdown is
			// the durability boundary for the Peer-owned root.
			store.flush();
		} catch (IOException e) {
			log.error("Unable to complete final Peer checkpoint in "+store
					+"; the store may require operator recovery",e);
		}
	}

	private void removeShutdownHook() {
		if (!shutdownHookRegistered) return;
		Shutdown.removeHook(Shutdown.SERVER,shutdownHook);
		shutdownHookRegistered=false;
	}

	/**
	 * Joins component threads without allowing an interrupt to skip resource safety.
	 * Returns false if called on one of them.
	 */
	private boolean awaitComponentsStopped(AThreadedComponent... components) {
		boolean stopped=true;
		for (AThreadedComponent component : components) {
			stopped&=ThreadUtils.joinUninterruptibly(component.thread);
		}
		return stopped;
	}

	/** Closes a materialised store, deleting its file only when it was temporary. */
	private void closeOwnedStore() {
		if (!ownsStore||!storeClosed.compareAndSet(false,true)) return;
		File temporaryFile=(deleteStoreOnClose&&(store instanceof EtchStore etchStore))
				?etchStore.getFile():null;
		try {
			store.close();
		} finally {
			if (temporaryFile!=null) {
				if (!temporaryFile.exists()||temporaryFile.delete()) {
					TEMPORARY_STORE_FILES.remove(temporaryFile);
				} else {
					// MappedByteBuffer stores on Windows may remain pinned until JVM exit.
					temporaryFile.deleteOnExit();
				}
			}
		}
	}

	/** Deletes closed temporary stores after Etch mappings have become unreachable. */
	private static void cleanupTemporaryStoreFiles() {
		if (deleteTemporaryStoreFiles()) return;

		// Java 21 offers no supported deterministic MappedByteBuffer unmap. At JVM
		// shutdown a single collection releases unreachable mappings before retrying.
		System.gc();
		deleteTemporaryStoreFiles();
	}

	/** @return True if every registered temporary store has been deleted. */
	private static boolean deleteTemporaryStoreFiles() {
		boolean deleted=true;
		for (File file:TEMPORARY_STORE_FILES) {
			if (!file.exists()||file.delete()) {
				TEMPORARY_STORE_FILES.remove(file);
			} else {
				deleted=false;
				file.deleteOnExit();
			}
		}
		return deleted;
	}

	/**
	 * Gets the host address for this Server (including port), or null without a listener
	 *
	 * @return Host Address
	 */
	public InetSocketAddress getHostAddress() {
		return nio==null?null:nio.getHostAddress();
	}

	/**
	 * Returns the Keypair for this peer server
	 *
	 * SECURITY: Be careful with this!
	 * @return Key pair for Peer
	 */
	public AKeyPair getKeyPair() {
		return getPeer().getKeyPair();
	}

	/**
	 * Gets the public key of the peer account
	 *
	 * @return AccountKey of this Peer
	 */
	public AccountKey getPeerKey() {
		AKeyPair kp = getKeyPair();
		if (kp == null) return null;
		return kp.getAccountKey();
	}
	
	/**
	 * Gets the peer controller key for the Server, if available
	 *
	 * @return Keypair for controller
	 */

	public AKeyPair getControllerKey() {
		AKeyPair kp = getKeyPair();
		if (kp == null) return null;
		try {
			AccountStatus as=getPeer().getConsensusState().getAccount(getPeerController());
			if (Cells.equals(as.getAccountKey(), kp.getAccountKey())) return kp;
		} catch (Exception e) {
			log.warn("Unexpected exception trying to get controller key",e);
		}
		return null;
	}

	/**
	 * Gets the Store configured for this Server. A server must consistently use the
	 * same store instance for all Server threads, as values may be shared.
	 *
	 * @return Store instance
	 */
	public AStore getStore() {
		return store;
	}

	public ConnectionManager getConnectionManager() {
		return manager;
	}

	public HashMap<Keyword, Object> getConfig() {
		return config;
	}

	/**
	 * Sets the desired URL for this Server. Bare host:port values will be
	 * normalised to tcp:// URLs, e.g. "my-domain.com:12345" becomes
	 * "tcp://my-domain.com:12345".
	 * @param string Desired URL String
	 */
	public void setHostname(String string) {
		if (string!=null && !string.contains("://")) {
			string = "tcp://" + string;
		}
		config.put(Keywords.URL, string);
	}


	/**
	 * Flag for a running server. Setting to false will terminate server threads.
	 */
	private volatile boolean isRunning = false;
	
	/**
	 * Flag for a live server. Live Server has synced with at least one other peer
	 */
	private volatile boolean isLive = false;
	
	/**
	 * Checks is the server is Live, i.e. currently syncing successfully with network
	 * @return True if live, false otherwise
	 */
	public boolean isLive() {
		return isLive;
	}
	
	/**
	 * Checks if the Server threads are running
	 * @return True if running, false otherwise
	 */
	public boolean isRunning() {
		return isRunning;
	}

	/**
	 * The peer's time source, in milliseconds since epoch. All consensus-relevant
	 * time reads (block timestamps, belief merge, block-rate throttling) go through
	 * this single seam. Defaults to wall clock; overridable so that the passage of
	 * time can be driven deterministically in tests.
	 */
	private volatile java.util.function.LongSupplier timeSource = Utils::getCurrentTimestamp;

	/**
	 * Gets the current peer timestamp in milliseconds since epoch.
	 * @return Current peer timestamp
	 */
	public long getTimestamp() {
		return timeSource.getAsLong();
	}

	/**
	 * Overrides the peer's time source. Consensus-relevant time reads then observe
	 * the supplied clock instead of the wall clock, so tests can drive the passage
	 * of time deterministically. Package-visible: for test use only.
	 * @param timeSource New time source (milliseconds since epoch)
	 */
	void setTimeSource(java.util.function.LongSupplier timeSource) {
		this.timeSource = timeSource;
	}

	/**
	 * Non-null if the peer has frozen consensus participation because a required
	 * network upgrade cannot be applied by this release. See UPGRADE.md.
	 */
	private volatile UpgradeError consensusHalt = null;

	/**
	 * Completed with the halting UpgradeError the first time consensus freezes.
	 * A real signal for operators/monitoring (and tests) to react to a freeze
	 * rather than polling {@link #isConsensusHalted()}.
	 */
	private final java.util.concurrent.CompletableFuture<UpgradeError> consensusHaltFuture = new java.util.concurrent.CompletableFuture<>();

	/**
	 * Freezes this peer's consensus participation due to a required upgrade this
	 * peer cannot apply. Both the CVM executor and the belief propagator check
	 * {@link #isConsensusHalted()} and cease all consensus activity (state
	 * application, belief merge, block proposal, Order publication) — a full
	 * consensus freeze, so the peer never votes on or publishes anything past the
	 * boundary it cannot validate. The server stays alive to serve queries and
	 * report its condition. Idempotent: only the first halt is recorded.
	 *
	 * @param error The UpgradeError that triggered the freeze
	 */
	public void haltConsensus(UpgradeError error) {
		if (consensusHalt == null) {
			consensusHalt = error;
			consensusHaltFuture.complete(error);
			if (error.getCause()==null) {
				upgradeLog.error("Peer consensus HALTED: upgrade to protocol version {} required but not supported by this release ({} supported). Update the peer software to rejoin. See UPGRADE.md",
						error.getVersion(), Migrations.MAX_VERSION);
			} else if (error.getCause() instanceof MissingDataException) {
				upgradeLog.error("Peer consensus HALTED: upgrade to protocol version {} needs data missing from this peer's store. Repair or resync the store and restart to rejoin. See UPGRADE.md",
						error.getVersion(), error);
			} else {
				upgradeLog.error("Peer consensus HALTED: upgrade to protocol version {} failed. A corrected release is required to rejoin. See UPGRADE.md",
						error.getVersion(), error);
			}
		}
	}

	/**
	 * Gets a future that completes with the halting UpgradeError when this peer
	 * freezes consensus pending a software upgrade. Never completes if the peer
	 * does not halt.
	 * @return Future of the halting UpgradeError
	 */
	public java.util.concurrent.CompletableFuture<UpgradeError> awaitConsensusHalt() {
		return consensusHaltFuture;
	}

	/**
	 * Gets the earliest scheduled network upgrade this release cannot apply, or null
	 * if every scheduled upgrade is supported. If non-null, the peer will withdraw
	 * from consensus at the returned activation timestamp unless the software is
	 * upgraded first. A pure function of current consensus state, suitable for
	 * health checks and operator tooling. See UPGRADE.md.
	 * @return Pending unsupported upgrade warning, or null
	 */
	public Migrations.UpgradeWarning getUpgradeWarning() {
		return Migrations.pendingBeyondSupport(getPeer().getConsensusState());
	}

	/**
	 * Checks whether this peer has frozen consensus participation pending a
	 * software upgrade.
	 * @return True if consensus is halted
	 */
	public boolean isConsensusHalted() {
		return consensusHalt != null;
	}

	/**
	 * Gets the UpgradeError that froze consensus, or null if not halted.
	 * @return The halting UpgradeError, or null
	 */
	public UpgradeError getConsensusHalt() {
		return consensusHalt;
	}

	public TransactionHandler getTransactionHandler() {
		return transactionHandler;
	}

	public BeliefPropagator getBeliefPropagator() {
		return propagator;
	}
 
	/**
	 * Triggers CVM Executor Belief update
	 * @param belief New Belief
	 */
	public void updateBelief(Belief belief) {
		executor.queueUpdate(belief);
	}

	public CVMExecutor getCVMExecutor() {
		return executor;
	}

	/**
	 * Adds an observer for finalised peer state updates. A newly registered observer
	 * is first called with the current Peer while registration holds the executor
	 * lock, eliminating a missed-update window. Later calls occur on the CVM executor
	 * thread. Observers should return promptly; asynchronous observers should enqueue
	 * or distribute the supplied Peer value.
	 *
	 * @param observer Observer to register
	 * @return {@code true} if the observer was added
	 */
	public boolean addStateUpdateObserver(Consumer<Peer> observer) {
		return executor.addUpdateObserver(observer);
	}

	/**
	 * Removes a finalised peer state observer. An in-progress invocation may still
	 * complete after this method returns.
	 *
	 * @param observer Observer instance to remove
	 * @return {@code true} if the observer was removed
	 */
	public boolean removeStateUpdateObserver(Consumer<Peer> observer) {
		return executor.removeUpdateObserver(observer);
	}

	public QueryHandler getQueryProcessor() {
		return queryHandler;
	}

	/**
	 * Shut down the Server, as gracefully as possible.
	 */
	public void shutdown()  {
		try (Convex convex=Convex.connect(this, getPeerController(),getKeyPair())) {
			AKeyPair kp= getKeyPair();
			AccountKey key=kp.getAccountKey();
			Result r=convex.transactSync("(set-peer-stake "+key+" 0)");
			if (r.isError()) {
				log.warn("Unable to remove Peer stake: "+r);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} finally {
			isLive=false;
			close();
		}
	}

	/**
	 * Waits for the Server shutdown sequence, including its final persistence
	 * checkpoint, to complete.
	 *
	 * @throws InterruptedException if the calling thread is interrupted, including if the
	 *         interrupt flag is already set on entry. This guarantees callers see an
	 *         interrupt as an exception rather than a silent return, so an interrupt
	 *         cannot be mistaken for a completed shutdown.
	 */
	public void waitForShutdown() throws InterruptedException {
		try {
			shutdownFuture.get();
		} catch (java.util.concurrent.ExecutionException e) {
			throw new IllegalStateException("Unexpected Peer shutdown failure",e.getCause());
		}
	}

	/**
	 * Gets a future that completes once this Server has shut down, as
	 * {@link #waitForShutdown()} waits for. Completing or cancelling the future has no
	 * effect on the Server. A dependent action that is not asynchronous may run on the
	 * thread closing the Server while it holds the Server's lock, so an action that waits
	 * for anything should be asynchronous.
	 *
	 * @return Future completing on shutdown
	 */
	public CompletableFuture<Void> whenShutDown() {
		return shutdownFuture.thenApply(time -> null);
	}

	/**
	 * Connects an explicitly restored peer outbound to a bootstrap source peer so a
	 * member of a multi-peer network can rejoin consensus after local restore.
	 */
	private void connectBootstrapSource(Object source) {
		if (source instanceof InetSocketAddress sa) {
			manager.connectToPeer(sa);
		} else if (source instanceof URI uri) {
			manager.connectToPeer(uri);
		} else if (source instanceof Server targetServer) {
			InetSocketAddress sa = targetServer.getHostAddress();
			if (sa != null) manager.connectToPeer(sa);
		} else if ((source instanceof String) || (source instanceof AString)) {
			String s = source.toString().trim();
			if (s.contains("://")) {
				manager.connectToPeer(URI.create(s));
			} else {
				InetSocketAddress sa = IPUtils.toInetSocketAddress(s);
				if (sa != null) manager.connectToPeer(sa);
			}
		}
	}

	/**
	 * Launches a peer restored from an in-memory peer data map (as produced by
	 * {@link Peer#toData()} or {@code convex peer backup}). Uses a temporary Etch store
	 * owned and cleaned up by the returned Server.
	 */
	public static Server fromPeerData(AKeyPair kp, AMap<Keyword,ACell> peerData) throws LaunchException, ConfigException, InterruptedException {
		return fromPeerData(kp, peerData, null);
	}

	/**
	 * Launches a peer restored from an in-memory peer data map with additional server
	 * configuration (e.g. target {@code :store}, {@code :port}, or optional bootstrap {@code :source}).
	 * A caller-supplied {@link AStore} remains caller-owned; a file-path string creates a
	 * persistent Server-owned Etch store; omitting {@code :store} creates a temporary Etch store.
	 */
	public static Server fromPeerData(AKeyPair kp, AMap<Keyword,ACell> peerData, Map<Keyword, Object> extraConfig)
			throws LaunchException, ConfigException, InterruptedException {
		if (peerData == null) throw new LaunchException("Peer data cannot be null");
		HashMap<Keyword, Object> config = (extraConfig == null) ? new HashMap<>() : new HashMap<>(extraConfig);
		config.put(Keywords.KEYPAIR, kp);
		config.put(Config.PEER_DATA, peerData);
		return API.launchPeer(config);
	}

	/**
	 * Launches a peer restored from a backup file — either a {@code .cad3} file written by
	 * {@code convex peer backup} or an Etch store / GC snapshot file (detected by magic bytes).
	 * An Etch snapshot is mounted directly in place; a {@code .cad3} backup uses a temporary
	 * Etch store unless a target {@code :store} is supplied via {@link #fromBackupFile(AKeyPair, Path, Map)}.
	 */
	public static Server fromBackupFile(AKeyPair kp, Path backupFile)
			throws LaunchException, ConfigException, InterruptedException {
		return fromBackupFile(kp, backupFile, null);
	}

	/**
	 * Launches a peer restored from a {@code .cad3} backup file or an Etch store / GC snapshot,
	 * with optional extra configuration (such as a target {@code :store}, {@code :port}, or
	 * bootstrap {@code :source}).
	 *
	 * <p>When {@code backupFile} is an Etch file and no separate {@code :store} is configured,
	 * the Etch file is mounted directly for fast startup with strict restore verification.
	 * When a different target {@code :store} is configured, the peer data is verified and
	 * copied into the target store without modifying the snapshot.</p>
	 */
	public static Server fromBackupFile(AKeyPair kp, Path backupFile, Map<Keyword, Object> extraConfig)
			throws LaunchException, ConfigException, InterruptedException {
		if (backupFile == null) throw new LaunchException("Backup file cannot be null");
		if (!Files.isRegularFile(backupFile)) {
			throw new LaunchException("Backup file does not exist: " + backupFile);
		}
		HashMap<Keyword, Object> config = (extraConfig == null) ? new HashMap<>() : new HashMap<>(extraConfig);
		config.put(Keywords.KEYPAIR, kp);
		boolean isEtch;
		try {
			isEtch = EtchUtils.isEtchFile(backupFile);
		} catch (IOException e) {
			throw new LaunchException("Unable to inspect backup file: " + backupFile, e);
		}
		if (isEtch && !config.containsKey(Keywords.STORE)) {
			// Direct mount: fast startup with strict verification and no CAD3 decode overhead
			config.put(Keywords.STORE, backupFile.toAbsolutePath().toString());
			config.put(Keywords.RESTORE, true);
			config.put(Config.REQUIRE_RESTORE, true);
		} else {
			config.put(Config.BACKUP_FILE, backupFile);
		}
		return API.launchPeer(config);
	}


}
