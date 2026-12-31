package convex.gui.node;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.Constants;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.gui.utils.UpdateSignal;
import convex.gui.utils.UpdateTrigger;
import convex.net.Transports;
import convex.node.NodeConfig;
import convex.p2p.P2PNode;
import convex.p2p.P2PNode.Inbound;

/**
 * How the user lets other nodes connect to the application's node: whether it listens for
 * them, where, and whether it serves anyone or only the nodes the user allows. A change
 * applies at once and is kept in the node's settings, for the next start too.
 *
 * <p>There is always one for a view to hold, but it is closed while the node is not
 * running: it then refuses changes. Safe to use from any thread. Changes block, so call
 * them off the EDT.</p>
 */
public final class NodeAccess {
	private static final Logger log=LoggerFactory.getLogger(NodeAccess.class);

	/** What another person's node needs to connect to this one, or nil while this one is not listening */
	static final Keyword ADDRESS=Keyword.intern("address");
	/** Whether other computers can connect, and not only programs on this one */
	static final Keyword EVERYWHERE=Keyword.intern("everywhere");
	/** Whether any node is served, and not only those the user allows */
	static final Keyword ANYONE=Keyword.intern("anyone");
	/** Why the node could not listen when it started, or nil */
	static final Keyword PROBLEM=Keyword.intern("problem");

	/** The port to offer when the user turns listening on */
	static final int DEFAULT_PORT=Constants.DEFAULT_PEER_PORT;

	private final NodeSettings settings;
	private final UpdateSignal changes=new UpdateSignal();
	private volatile P2PNode node;
	private volatile AString problem;

	NodeAccess(NodeSettings settings) {
		this.settings=settings;
	}

	/**
	 * Applies the settings to a node that has just started. One that cannot listen, as
	 * when another program has its port, runs on without, and the state says why.
	 */
	synchronized void open(P2PNode started) throws IOException {
		NodeConfig config=NodeConfig.create(settings.read());
		Integer port=config.getPort();
		if (port!=null && port>=0) try {
			listen(started,config);
		} catch (IOException | IllegalArgumentException e) {
			log.warn("The P2P node could not listen for connections",e);
			problem=Strings.create(e.getMessage());
		}
		node=started;
		changes.fire();
	}

	/** Opens a node's listener, saying which port it is about if it cannot. */
	private static void listen(P2PNode node,NodeConfig config) throws IOException {
		try {
			node.listen(config);
		} catch (IOException e) {
			throw new IOException("Unable to listen on port "+config.getPort()+". Is another program using it?",e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while starting to listen",e);
		}
	}

	private P2PNode running() {
		P2PNode running=node;
		if (running==null) throw new IllegalStateException("The desktop's P2P node is not running");
		return running;
	}

	/**
	 * Lets other nodes connect, now and at each start.
	 *
	 * @param port port to listen on
	 * @param everywhere whether other computers can connect, or only programs on this one
	 * @throws IOException if the port cannot be used, which changes nothing, or the settings cannot be written
	 */
	synchronized void listen(int port,boolean everywhere) throws IOException {
		AMap<AString,ACell> wanted=listening(settings.read(),port,everywhere);
		listen(running(),NodeConfig.create(wanted));
		problem=null;
		changes.fire();
		settings.change(kept -> listening(kept,port,everywhere));
	}

	private static AMap<AString,ACell> listening(AMap<AString,ACell> settings,int port,boolean everywhere) {
		settings=settings.assoc(NodeConfig.PORT,CVMLong.create(port));
		return everywhere?settings.dissoc(NodeConfig.BIND):settings.assoc(NodeConfig.BIND,Strings.create("localhost"));
	}

	/** Stops letting other nodes connect, now and at the next start, and closes the connections they opened. */
	synchronized void stop() throws IOException {
		running().stopListening();
		problem=null;
		changes.fire();
		settings.change(kept -> kept.dissoc(NodeConfig.PORT));
	}

	/** Chooses whom the node serves over connections they open, now and at the next start. */
	synchronized void serve(Inbound who) throws IOException {
		P2PNode running=running();
		settings.change(kept -> kept.assoc(P2PNode.INBOUND,Strings.create(who.toString())));
		running.setInbound(who);
		changes.fire();
	}

	/** The state now, for a view. Looks up this computer's address, so call it off the EDT. */
	AHashMap<Keyword,ACell> state() {
		P2PNode running=node;
		if (running==null) return Maps.of(PROBLEM,problem);
		InetSocketAddress bound=running.getHostAddress();
		return Maps.of(ADDRESS,bound==null?null:address(running,bound),
			EVERYWHERE,CVMBool.create(bound!=null && !bound.getAddress().isLoopbackAddress()),
			ANYONE,CVMBool.create(running.getInbound()==Inbound.ANYONE),PROBLEM,problem);
	}

	/** A peer name that reaches a node and checks it is this one, as {@link convex.net.PeerResolver#parse} reads it. */
	private static AString address(P2PNode node,InetSocketAddress bound) {
		InetAddress ip=bound.getAddress();
		InetAddress reachable=ip.isAnyLocalAddress()?networkAddress():ip;
		Object host=reachable.isLoopbackAddress()?InetSocketAddress.createUnresolved("localhost",bound.getPort())
			:new InetSocketAddress(reachable,bound.getPort());
		return Strings.create("0x"+node.getNodeKey().toHexString()+"@"+Transports.endpoint(host));
	}

	/**
	 * This computer's address on the network it would use to reach others, or its loopback
	 * address if it is on none. Connecting a datagram socket picks the route and sends nothing.
	 */
	private static InetAddress networkAddress() {
		try (var socket=new DatagramSocket()) {
			socket.connect(InetAddress.getByAddress(new byte[] {(byte)192,0,2,1}),9); // an address reserved for documentation
			InetAddress local=socket.getLocalAddress();
			return local.isAnyLocalAddress()?InetAddress.getLoopbackAddress():local;
		} catch (IOException | UncheckedIOException e) {
			return InetAddress.getLoopbackAddress();
		}
	}

	/** Signals when {@link #state} may have changed. */
	UpdateTrigger changes() { return changes; }
}
