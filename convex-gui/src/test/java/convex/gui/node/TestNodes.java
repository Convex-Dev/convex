package convex.gui.node;

import java.io.IOException;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.store.AStore;
import convex.core.store.MemoryStore;
import convex.dlfs.DLFSRegion;
import convex.node.NodeConfig;
import convex.lattice.cursor.Root;
import convex.p2p.AddressBook;
import convex.p2p.P2PLattice;
import convex.p2p.P2PNode;
import convex.p2p.P2PService;

/** Local P2P nodes for one test, stopped after it. Register as an instance extension. */
public final class TestNodes implements AfterEachCallback {
	private static final AKeyPair DRIVES_KEY=AKeyPair.generate();

	private final Queue<P2PService> open=new ConcurrentLinkedQueue<>();

	/** A node in memory, which the caller closes. */
	public static P2PService service() throws Exception {
		return service(NodeConfig.localNetwork());
	}

	static P2PService service(NodeConfig config) throws Exception {
		return P2PService.open(new MemoryStore(),config,AKeyPair.generate());
	}

	/** A way to let nodes connect to a node, kept in memory. */
	public static NodeAccess access(P2PNode node) throws IOException {
		var access=new NodeAccess(new NodeSettings(null));
		access.open(node);
		return access;
	}

	/** Starts a node that runs until the test ends. */
	public P2PNode node() throws Exception {
		return node(NodeConfig.localNetwork());
	}

	P2PNode node(NodeConfig config) throws Exception {
		var service=service(config);
		open.add(service);
		return service.node();
	}

	/** The user's address book, kept on a node. */
	public static UserAddressBook addressBook(P2PNode node) {
		var book=new UserAddressBook();
		book.open(node);
		return book;
	}

	/** A running node that also holds the drives region, with the same key each time. The caller closes it. */
	public static P2PNode nodeWithDrivesRegion(AStore store) throws Exception {
		var node=P2PNode.create(store,NodeConfig.port(-1),DRIVES_KEY,
			P2PLattice.NODE_ROOT.addLattice(Keywords.FS,DLFSRegion.LATTICE));
		node.launch();
		return node;
	}

	/** The user's drives, kept on a node. */
	public static UserDrives drives(P2PNode node) {
		return new UserDrives(node);
	}

	/** An address book in memory. */
	public static UserAddressBook addressBook() {
		var book=new UserAddressBook();
		book.open(AddressBook.bind(new Root<>()),() -> {});
		return book;
	}

	@Override public void afterEach(ExtensionContext context) {
		for (P2PService service;(service=open.poll())!=null;) service.close();
	}
}
