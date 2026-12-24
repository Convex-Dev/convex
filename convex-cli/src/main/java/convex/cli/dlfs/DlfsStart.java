package convex.cli.dlfs;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.api.Convex;
import convex.auth.did.DID;
import convex.cli.ACommand;
import convex.cli.CLIError;
import convex.cli.ExitCodes;
import convex.cli.Main;
import convex.cli.mixins.KeyMixin;
import convex.cli.mixins.KeyStoreMixin;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.store.AStore;
import convex.core.store.MemoryStore;
import convex.core.util.Shutdown;
import convex.etch.EtchStore;
import convex.dlfs.DLFSApplication;
import convex.dlfs.DLFSDriveManager;
import convex.dlfs.DLFSDrives;
import convex.dlfs.DLFSServer;
import convex.lattice.LatticeHost;
import convex.gui.utils.Toolkit;
import convex.gui.utils.TrayManager;
import convex.net.PeerName;
import convex.net.PeerResolver;
import convex.node.NodeConfig;
import convex.node.LatticeNode;
import convex.node.LatticeGroupPolicy;
import convex.node.LatticePropagator;
import convex.node.LatticePropagatorConfig;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Mixin;

/**
 * Starts a DLFS WebDAV server backed by lattice replication on a {@link LatticeNode}.
 *
 * <p>Drives belong to the DLFS application on the node's host at {@code :fs}, so
 * synced changes propagate to peers.
 *
 * <p>Usage:
 * <pre>
 * convex dlfs start --port 8080 --node-port 19888 --drive home --peer tcp://peer.example.com:19888
 * </pre>
 */
@Command(name="start",
	mixinStandardHelpOptions=true,
	description="Starts a DLFS WebDAV server with lattice replication.")
public class DlfsStart extends ACommand {

	private static final Logger log = LoggerFactory.getLogger(DlfsStart.class);

	@ParentCommand
	private Dlfs parent;

	@Mixin
	protected KeyStoreMixin storeMixin;

	@Mixin
	protected KeyMixin keyMixin;

	@Option(names={"--port"},
		defaultValue="8080",
		description="WebDAV server port. Default: ${DEFAULT-VALUE}")
	private int port;

	@Option(names={"--node-port"},
		defaultValue="19888",
		description="Lattice node port for replication. Default: ${DEFAULT-VALUE}")
	private int nodePort;

	@Option(names={"--drive"},
		defaultValue="home",
		description="Drive name(s) to create. Default: ${DEFAULT-VALUE}")
	private String[] driveNames;

	@Option(names={"--peer"},
		description="Peer to replicate with: tcp://host:port, tls://host:port, host:port or a did:web, "
			+"optionally as <key>@<peer> to require that key. A missing port is 18888. A transport peer is admitted under the key it "
			+"proves, a did:web under a key its document lists. Startup fails if one cannot be reached; "
			+"afterwards a lost peer is resolved again and reconnected. Repeatable.")
	private String[] peers;

	@Option(names={"--public-key"},
		defaultValue="",
		description="Public key from keystore for signing. If empty, a new key is generated.")
	private String publicKey;

	@Option(names={"--etch"},
		description="Etch store file for persistence. If omitted, uses in-memory store.")
	private String etchFile;

	@Option(names={"--serve-inbound"},
		description="Serve this node's lattice view to every node that connects, and send its updates to any "
			+"that proves its key, so a peer naming this node with --peer replicates both ways. "
			+"Anyone who can reach the node port can read every replicated drive.")
	private boolean serveInbound;

	@Option(names={"--no-tray"},
		description="Disable the system tray icon.")
	private boolean noTray;

	@Override
	public Main cli() {
		return parent.cli();
	}

	@Override
	public void execute() throws InterruptedException {
		if (etchFile!=null && !etchFile.isBlank() && getKeySpec()==null) {
			throw new CLIError(ExitCodes.CONFIG,
				"Persistent --etch storage requires a stable key supplied with --public-key or --key");
		}
		if (driveNames.length>DLFSDriveManager.MAX_DRIVES_PER_IDENTITY) {
			throw new CLIError(ExitCodes.CONFIG, "Too many initial drives");
		}
		for (String driveName: driveNames) {
			if (!DLFSDriveManager.isValidDriveName(driveName)) {
				throw new CLIError(ExitCodes.CONFIG, "Invalid drive name: " + driveName);
			}
		}
		List<PeerName> peerNames=peerNames(peers);
		// Resolve or generate key pair
		AKeyPair keyPair = resolveKeyPair();
		inform("Key: " + keyPair.getAccountKey().toChecksumHex());

		NodeConfig config = buildNodeConfig();
		AStore store = createStore();

		// Register DLFS before starting any incoming delivery.
		LatticeHost<Index<Keyword,ACell>> host;
		try {
			host=LatticeHost.open(store);
		} catch (IOException e) {
			store.close();
			throw new CLIError(ExitCodes.CONFIG, "Failed to open node store: " + e.getMessage(), e);
		} catch (RuntimeException e) {
			store.close();
			throw e;
		}
		DLFSApplication application;
		LatticeNode<Index<Keyword,ACell>> node;
		LatticePropagator propagator;
		try {
			application=host.addApplication(new DLFSApplication(host,keyPair::signData));
			node=new LatticeNode<>(host,config)
				.setIdentity(DID.forKey(keyPair.getAccountKey()),keyPair);
			// The command's node config also carries the group limits
			propagator=node.createPropagator(LatticePropagatorConfig.from(config));
			if (serveInbound) {
				node.serveAllInbound(propagator);
				// Gossip with any node that connects and proves its key: it can read this view anyway
				propagator.setPolicy(LatticeGroupPolicy.PUBLIC);
			}
		} catch (RuntimeException e) {
			// Nothing is launched yet, so closing the host and the store is enough
			closeFailedStart(e,store,null,host);
			throw e;
		}

		try {
			node.launch();
		} catch (InterruptedException e) {
			closeFailedStart(e,store,node,host);
			throw e;
		} catch (Exception e) {
			closeFailedStart(e,store,node,host);
			throw new CLIError(ExitCodes.CONFIG, "Failed to launch lattice node: " + e.getMessage(), e);
		}
		inform("Lattice transport started on port " + node.getListener().getPort()
			+ (serveInbound ? ", serving inbound peers" : ", refusing inbound peers"));

		// Serve the local owner's drives through the application's registered region.
		// Starting the HTTP server is the last step, so a failure leaves nothing of it open.
		AccountKey accountKey = keyPair.getAccountKey();
		DLFSDriveManager driveManager;
		DLFSServer dlfsServer;
		try {
			connectPeers(node,propagator,peerNames);
			driveManager=createDriveManager(host,application,accountKey);
			for (String driveName : driveNames) {
				boolean created=driveManager.createDrive(null, driveName);
				if (!created && driveManager.getDrive(null, driveName)==null) {
					throw new CLIError(ExitCodes.CONFIG, "Cannot create excess drive: " + driveName);
				}
				inform("Drive '" + driveName + "' connected to lattice at :fs/" + accountKey.toHexString(6) + ".../" + driveName);
			}
			driveManager.sync();
			dlfsServer = DLFSServer.createWithAudience(driveManager,keyPair);
			// The CLI currently exposes shared anonymous drives on the loopback-only server.
			// Authentication-aware per-user drive provisioning is a separate product concern.
			dlfsServer.setRequireAuthForWrites(false);
			dlfsServer.start(port);
		} catch (InterruptedException | RuntimeException e) {
			closeFailedStart(e,store,node,host);
			throw e;
		}
		informSuccess("DLFS WebDAV server running on http://localhost:" + dlfsServer.getPort() + "/dlfs/");
		if (driveNames.length > 0) {
			inform("Connect with: curl http://localhost:" + dlfsServer.getPort() + "/dlfs/" + driveNames[0] + "/");
		}

		cli().notifyStartup();

		// Runs once; a second caller, such as the JVM hook after the tray, waits until
		// it has finished, so neither process exit nor Etch closing overtakes the save
		Shutdown.Once shutdown=Shutdown.once(()->{
			// Saves, then closes the node (sending that save to peers), the host and the store
			try (store; host; node) {
				try {
					dlfsServer.close();
				} catch (RuntimeException e) {
					log.warn("Error stopping DLFS HTTP server",e);
				}
				try {
					// Syncs the drives and the application, then checkpoints the host
					driveManager.sync();
				} catch (RuntimeException e) {
					log.warn("Error saving DLFS state",e);
				}
			} catch (Exception e) {
				// The first failure, with any later close failures suppressed
				log.warn("Error shutting down DLFS",e);
			}
		});

		// JVM and tray shutdown use the same close path. Registered in Convex's
		// shutdown order so it completes before transports and Etch files close.
		Shutdown.addHook(Shutdown.SERVICE,shutdown);
		String webUrl="http://localhost:"+dlfsServer.getPort()+"/dlfs/";
		boolean trayInstalled=!noTray&&TrayManager.install(
			"Convex DLFS on port "+dlfsServer.getPort(),"Open Web",()->Toolkit.launchBrowser(webUrl),shutdown);

		try {
			shutdown.await();
		} finally {
			if (trayInstalled) TrayManager.remove();
			Shutdown.removeHook(Shutdown.SERVICE,shutdown);
			shutdown.run();
		}
	}

	/**
	 * Closes what a failed start opened, in reverse: the node, if any, the host and the
	 * store, behind the start failure.
	 */
	private static void closeFailedStart(Exception failure,AStore store,
			LatticeNode<?> node,LatticeHost<?> host) {
		try (store; host; node) {
			// Closing the host saves what it retains
		} catch (Exception closeFailure) {
			failure.addSuppressed(closeFailure);
		}
	}

	/** Composes local routing with the CLI's explicit publication policy. */
	static DLFSDriveManager createDriveManager(LatticeHost<Index<Keyword,ACell>> host,
			DLFSApplication application,AccountKey accountKey) {
		DLFSDrives ownerDrives=application.drives(accountKey);
		return DLFSDriveManager.createRouter(()->{
			application.sync();
			try { host.checkpoint(); }
			catch (IOException e) { throw new java.io.UncheckedIOException(e); }
		}).mountAnonymous(ownerDrives)
			.mount(DID.forKey(accountKey).toString(),ownerDrives);
	}

	private AKeyPair resolveKeyPair() {
		String keySpec=getKeySpec();
		if (keySpec!=null) {
			AKeyPair kp = storeMixin.loadKeyFromStore(keySpec, () -> keyMixin.getKeyPassword());
			if (kp == null) {
				throw new CLIError(ExitCodes.CONFIG, "Key not found in keystore: " + keySpec);
			}
			return kp;
		}
		AKeyPair kp = AKeyPair.generate();
		informWarning("No key specified, generated ephemeral key pair");
		inform("  Public key: " + kp.getAccountKey().toChecksumHex());
		inform("  Ed25519 seed: " + kp.getSeed().toHexString());
		return kp;
	}

	private String getKeySpec() {
		if (publicKey!=null && !publicKey.isBlank()) return publicKey;
		String inherited=keyMixin.getPublicKey();
		return (inherited==null || inherited.isBlank())?null:inherited;
	}

	private AStore createStore() {
		if (etchFile != null && !etchFile.isBlank()) {
			try {
				return EtchStore.create(new File(etchFile));
			} catch (Exception e) {
				throw new CLIError(ExitCodes.CONFIG, "Failed to open Etch store: " + etchFile, e);
			}
		}
		return new MemoryStore();
	}

	private NodeConfig buildNodeConfig() {
		convex.core.data.AMap<convex.core.data.AString, convex.core.data.ACell> configMap =
			convex.core.data.Maps.of(
				NodeConfig.PORT, convex.core.data.prim.CVMLong.create(nodePort)
			);
		return NodeConfig.create(configMap);
	}

	/** The {@code --peer} options as peer names, refused before anything opens. */
	static List<PeerName> peerNames(String[] peers) {
		if (peers==null) return List.of();
		List<PeerName> names=new ArrayList<>(peers.length);
		for (String peer:peers) {
			try {
				names.add(PeerResolver.parse(peer));
			} catch (IllegalArgumentException e) {
				throw new CLIError(ExitCodes.USAGE,"--peer: "+e.getMessage(),e);
			}
		}
		return names;
	}

	/**
	 * Connects to every peer before serving, then keeps each: a lost peer is resolved
	 * again and reconnected.
	 */
	private void connectPeers(LatticeNode<?> node,LatticePropagator propagator,List<PeerName> names)
			throws InterruptedException {
		Map<PeerName,CompletableFuture<Convex>> connecting=new LinkedHashMap<>();
		for (PeerName name:names) connecting.put(name,node.connectPeer(propagator,name));
		for (Map.Entry<PeerName,CompletableFuture<Convex>> entry:connecting.entrySet()) {
			Convex admitted;
			try {
				admitted=entry.getValue().get();
			} catch (ExecutionException e) {
				Throwable cause=(e.getCause()==null)?e:e.getCause();
				throw new CLIError(ExitCodes.NOHOST,"Cannot connect to peer "+entry.getKey()+": "+cause.getMessage(),cause);
			}
			inform("Connected to peer "+admitted.getVerifiedPeer().toChecksumHex()+" at "+entry.getKey());
			node.keepPeer(propagator,entry.getKey(),admitted);
		}
	}
}
