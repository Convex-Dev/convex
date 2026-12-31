package convex.gui.node;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.util.ConfigUtils;
import convex.core.util.FileUtils;
import convex.core.util.JSON;
import convex.gui.utils.Async;
import convex.gui.utils.UpdateSignal;
import convex.gui.utils.UpdateTrigger;
import convex.node.NodeConfig;
import convex.p2p.P2PNode;
import convex.p2p.P2PService;

/**
 * The P2P node Convex Desktop runs, which its windows share. It has a key of its own,
 * separate from the user's identities, and runs until the application closes it.
 */
public final class AppNode implements AutoCloseable {
	private static final Logger log=LoggerFactory.getLogger(AppNode.class);

	/** Default folder of the node's settings and store */
	public static final String DEFAULT_FOLDER="~/.convex/p2p";
	static final String SETTINGS_FILE="node.json5";
	static final String STORE_FILE="node.etch";

	private final Callable<P2PService> opener;
	private final UserAddressBook addressBook=new UserAddressBook();
	private final UpdateSignal changes=new UpdateSignal();
	/** The latest start, or null before the first. Guarded by this, as is closed. */
	private CompletableFuture<P2PService> service;
	private boolean closed;

	/** A node that a function opens with a key of its own, called in the background by {@link #start}. */
	public AppNode(Callable<P2PService> opener) {
		this.opener=opener;
	}

	/** The node kept in a folder, as {@link #open} opens it. */
	public static AppNode inFolder(File folder) {
		return new AppNode(() -> open(folder));
	}

	/**
	 * Opens the node kept in a folder, creating it with a new key on first use. Its
	 * {@code node.json5} holds the settings {@code convex p2p start} reads; the node makes
	 * outbound connections only, unless they set a port.
	 *
	 * @param folder folder holding the node's settings and store
	 * @return the running service
	 * @throws IOException if the folder is in use or cannot be read
	 * @throws InterruptedException if interrupted while launching
	 */
	static P2PService open(File folder) throws IOException, InterruptedException {
		File file=new File(folder,SETTINGS_FILE);
		if (!file.exists()) createSettings(file);
		AMap<AString,ACell> defaults=Maps.of(NodeConfig.PORT,CVMLong.create(-1),
			P2PNode.STORE,new File(folder,STORE_FILE).getPath());
		var settings=defaults.merge(ConfigUtils.readConfigFile(file.getPath()));
		try {
			return P2PService.open(settings);
		} catch (IOException e) {
			throw new IOException(e.getMessage()+". Is another copy of Convex Desktop running?",e);
		}
	}

	private static void createSettings(File file) throws IOException {
		FileUtils.ensureFilePath(file);
		Files.createFile(file.toPath());
		// Before the key is written: only its owner should read it
		file.setReadable(false,false);
		file.setReadable(true,true);
		AMap<AString,ACell> settings=Maps.of(P2PNode.KEYPAIR,AKeyPair.generate().getSeed().toHexString());
		Files.writeString(file.toPath(),JSON.toStringPretty(settings)+"\n");
	}

	/**
	 * Gets the running node, starting it if it is not running or starting. A start that
	 * failed is tried again, since its cause may have gone.
	 *
	 * @return future for the node, failing if it cannot start or this has been closed
	 */
	public synchronized CompletableFuture<P2PNode> start() {
		if (closed) return CompletableFuture.failedFuture(new IllegalStateException("The P2P node has been stopped"));
		if (service==null || service.isCompletedExceptionally()) {
			service=Async.background(this::open);
			service.whenComplete((started,failure) -> {
				if (failure!=null) log.warn("Unable to start the P2P node",failure);
				else started.node().routes().watch((before,after) -> changes.fire());
				changes.fire();
			});
			changes.fire();
		}
		return service.thenApply(P2PService::node);
	}

	/** Opens the node, and the address book before anyone has the node. */
	private P2PService open() throws Exception {
		P2PService opened=opener.call();
		try {
			addressBook.open(opened.node());
			return opened;
		} catch (RuntimeException e) {
			opened.close();
			throw e;
		}
	}

	/** The user's address book, which this node keeps. It opens when the node starts. */
	public UserAddressBook addressBook() { return addressBook; }

	/** What the node is doing now, in words for the user. */
	AString status() {
		CompletableFuture<P2PService> latest;
		synchronized (this) { latest=service; }
		if (latest==null) return Strings.create("not started");
		if (!latest.isDone()) return Strings.create("starting");
		if (latest.isCompletedExceptionally()) return Strings.create("not running. "+latest.exceptionNow().getMessage());
		long connected=latest.join().node().routes().value().count();
		return Strings.create(connected==0?"running, not connected to any other node"
			:"connected to "+connected+(connected==1?" node":" nodes"));
	}

	/** Signals when {@link #status} may have changed. */
	UpdateTrigger changes() { return changes; }

	/** Stops the node, saving its state, and lets it start no more. Waits for a start in progress. */
	@Override public void close() {
		CompletableFuture<P2PService> latest;
		synchronized (this) {
			closed=true;
			latest=service;
		}
		if (latest==null) return;
		P2PService started;
		try {
			started=latest.join();
		} catch (CompletionException e) {
			return; // it never started, and start() reported why
		}
		started.close();
	}
}
