package convex.gui.node;

import java.io.File;
import java.io.IOException;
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
import convex.gui.utils.Async;
import convex.gui.utils.UpdateSignal;
import convex.gui.utils.UpdateTrigger;
import convex.node.NodeConfig;
import convex.p2p.P2PNode;
import convex.p2p.P2PNode.Inbound;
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
	private final NodeAccess access;
	private final UserAddressBook addressBook=new UserAddressBook();
	private volatile UserDrives drives;
	private final UpdateSignal changes=new UpdateSignal();
	/** The latest start, or null before the first. Guarded by this, as is closed. */
	private CompletableFuture<P2PService> service;
	private boolean closed;

	/** A node that a function opens with a key of its own, called in the background by {@link #start}. */
	public AppNode(Callable<P2PService> opener) {
		this(new NodeSettings(null),opener);
	}

	private AppNode(NodeSettings settings,Callable<P2PService> opener) {
		this.access=new NodeAccess(settings);
		this.opener=opener;
	}

	/** The node kept in a folder, as {@link #open} opens it. */
	public static AppNode inFolder(File folder) {
		var settings=new NodeSettings(new File(folder,SETTINGS_FILE));
		return new AppNode(settings,() -> open(folder,settings));
	}

	/**
	 * Opens the node kept in a folder, creating it with a new key on first use. Its
	 * {@code node.json5} holds the settings {@code convex p2p start} reads, except that
	 * this node serves only the nodes the user allows unless they say otherwise. It is
	 * not yet listening: {@link NodeAccess} opens any port they set, so that the user can
	 * close it again while the node runs.
	 *
	 * @param folder folder holding the node's store
	 * @param settings the node's settings
	 * @return the running service
	 * @throws IOException if the folder is in use or cannot be read
	 * @throws InterruptedException if interrupted while launching
	 */
	private static P2PService open(File folder,NodeSettings settings) throws IOException, InterruptedException {
		if (!settings.exist()) {
			settings.change(none -> none.assoc(P2PNode.KEYPAIR,Strings.create(AKeyPair.generate().getSeed().toHexString())));
		}
		AMap<AString,ACell> defaults=Maps.of(P2PNode.INBOUND,Inbound.ALLOWED.toString(),
			P2PNode.STORE,new File(folder,STORE_FILE).getPath());
		var configured=defaults.merge(settings.read()).assoc(NodeConfig.PORT,CVMLong.create(-1));
		try {
			return P2PService.open(configured);
		} catch (IOException e) {
			throw new IOException(e.getMessage()+". Is another copy of Convex Desktop running?",e);
		}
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
				else {
					started.node().routes().watch((before,after) -> changes.fire());
					started.node().requests().watch((before,after) -> changes.fire());
				}
				changes.fire();
			});
			changes.fire();
		}
		return service.thenApply(P2PService::node);
	}

	/** Opens the node, and the address book, drives and access before anyone has the node. */
	private P2PService open() throws Exception {
		P2PService opened=opener.call();
		try {
			addressBook.open(opened.node());
			drives=new UserDrives(opened.node());
			access.open(opened.node());
			return opened;
		} catch (Exception e) {
			opened.close();
			throw e;
		}
	}

	/** The user's address book, which this node keeps. It opens when the node starts. */
	public UserAddressBook addressBook() { return addressBook; }

	/** The user's drives, which this node keeps, or null until it has started. */
	public UserDrives drives() { return drives; }

	/** How the user lets other nodes connect to this node. It opens when the node starts. */
	public NodeAccess access() { return access; }

	/** What the node is doing now, in words for the user. */
	AString status() {
		CompletableFuture<P2PService> latest;
		synchronized (this) { latest=service; }
		if (latest==null) return Strings.create("not started");
		if (!latest.isDone()) return Strings.create("starting");
		if (latest.isCompletedExceptionally()) return Strings.create("not running. "+latest.exceptionNow().getMessage());
		P2PNode node=latest.join().node();
		long connected=node.routes().value().count(), asking=node.requests().value().count();
		return Strings.create((connected==0?"running, not connected to any other node":"connected to "+nodes(connected))
			+(asking==0?"":". "+nodes(asking)+(asking==1?" asks":" ask")+" to connect"));
	}

	private static String nodes(long count) { return count+(count==1?" node":" nodes"); }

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
