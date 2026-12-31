package convex.p2p;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.lang.RT;
import convex.core.store.AStore;
import convex.core.util.FileUtils;
import convex.core.util.Shutdown;
import convex.etch.EtchStore;
import convex.net.PeerName;
import convex.node.LatticePropagatorConfig;
import convex.node.NodeConfig;

/**
 * A running {@link P2PNode} with the store it owns. Opening it launches the node, joins
 * the configured public rooms and joins the network through its seeds; it then saves
 * every 30 seconds. {@link #close} and JVM shutdown both stop it once, saving everything,
 * in the order convex-peer/docs/SHUTDOWN.md prescribes.
 *
 * <p>If it is configured to listen, the node serves its view as
 * {@link P2PNode#serveAllInbound} does, to the nodes {@link P2PNode#INBOUND} names.</p>
 */
public final class P2PService implements AutoCloseable {
	private static final Logger log=LoggerFactory.getLogger(P2PService.class);

	private final P2PNode node;
	private final Shutdown.Once shutdown;

	private P2PService(AStore store,AStore servingStore,P2PNode node) {
		this.node=node;
		var host=node.getNodeServer().getHost();
		this.shutdown=Shutdown.once(() -> {
			// Sync the application's local state and checkpoint, then close the node
			// (sends the checkpoint to peers), the host (stops flushing, saves anything
			// merged since, which it may still hold in the serving store) and the stores.
			try (store; servingStore; host; node) {
				node.getApplication().sync();
				host.checkpoint();
			} catch (IOException | RuntimeException e) {
				log.warn("Unable to finish P2P service shutdown",e);
			}
		});
	}

	/**
	 * Opens a service from the settings a node's JSON5 file holds: its node configuration
	 * plus {@link P2PNode#STORE} and {@link P2PNode#KEYPAIR}. Without a store the node uses
	 * a temporary one, and without a key it generates one.
	 *
	 * @param settings launcher settings
	 * @return the running service
	 * @throws IOException if the store or node cannot be opened
	 * @throws InterruptedException if interrupted while launching
	 * @throws IllegalArgumentException if the settings are invalid
	 */
	public static P2PService open(AMap<AString,ACell> settings) throws IOException, InterruptedException {
		AString storeFile=RT.ensureString(settings.get(P2PNode.STORE));
		AKeyPair configuredKey=P2PNode.keyPair(settings.get(P2PNode.KEYPAIR));
		if (storeFile!=null && configuredKey==null) {
			throw new IllegalArgumentException("A store needs a stable node key: set "+P2PNode.KEYPAIR);
		}
		// The key stays out of the configuration given to the node
		NodeConfig config=NodeConfig.create(settings.dissoc(P2PNode.STORE).dissoc(P2PNode.KEYPAIR));
		// Invalid settings fail before the store opens
		P2PNode.seeds(config);
		P2PNode.rooms(config);
		P2PNode.inbound(config);
		config.getBindAddress();
		AKeyPair keyPair=(configuredKey!=null)?configuredKey:AKeyPair.generate();
		log.info("Node key: {}",keyPair.getAccountKey().toChecksumHex());
		AStore store=(storeFile!=null)
			? EtchStore.create(FileUtils.getFile(storeFile.toString()))
			: EtchStore.createTemp("convex-p2p");
		return open(store,config,keyPair);
	}

	/**
	 * Opens a service on a store, which it closes when it ends or cannot start. Other
	 * nodes are served from a temporary store holding only public data.
	 *
	 * @param store store the node opens its host from
	 * @param config node configuration, including any {@link P2PNode#SEEDS} and {@link P2PNode#ROOMS}
	 * @param keyPair node key
	 * @return the running service
	 * @throws IOException if the node cannot be launched
	 * @throws InterruptedException if interrupted while launching
	 * @throws IllegalArgumentException if the configuration is invalid
	 */
	public static P2PService open(AStore store,NodeConfig config,AKeyPair keyPair)
			throws IOException, InterruptedException {
		List<PeerName> seeds;
		List<Blob> rooms;
		P2PNode node;
		AStore servingStore=null;
		try {
			seeds=P2PNode.seeds(config);
			rooms=P2PNode.rooms(config);
			servingStore=EtchStore.createTemp("convex-p2p-serving");
			node=P2PNode.create(store,servingStore,config,LatticePropagatorConfig.from(config),keyPair,
				P2PLattice.NODE_ROOT,DIDKeyAuthorizer.CONVEX).serveAllInbound();
		} catch (IOException | RuntimeException e) {
			if (servingStore!=null) servingStore.close();
			store.close();
			throw e;
		}
		var service=new P2PService(store,servingStore,node);
		boolean started=false;
		try {
			var host=node.getNodeServer().getHost();
			host.autoFlush(Duration.ofSeconds(30)).failure()
				.thenAcceptAsync(error -> log.warn("P2P store flush failed",error));
			node.launch();
			for (Blob room:rooms) node.joinRoom(room);
			host.checkpoint();
			node.seed(seeds);
			// Runs in Convex's shutdown order, before transports and Etch files close
			Shutdown.addHook(Shutdown.SERVICE,service.shutdown);
			started=true;
			return service;
		} finally {
			if (!started) service.close();
		}
	}

	/** The running node. The service owns it, so close the service instead. */
	public P2PNode node() { return node; }

	/** Waits until the service has stopped. */
	public void await() throws InterruptedException { shutdown.await(); }

	/** Stops the node, saving its state, and closes the store. Later calls wait until that is done. */
	@Override
	public void close() {
		Shutdown.removeHook(Shutdown.SERVICE,shutdown);
		shutdown.run();
	}
}
