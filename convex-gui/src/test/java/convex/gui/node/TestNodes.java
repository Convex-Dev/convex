package convex.gui.node;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import convex.core.crypto.AKeyPair;
import convex.core.store.MemoryStore;
import convex.node.NodeConfig;
import convex.lattice.cursor.Root;
import convex.p2p.AddressBook;
import convex.p2p.P2PNode;
import convex.p2p.P2PService;

/** Local P2P nodes for one test, stopped after it. Register as an instance extension. */
public final class TestNodes implements AfterEachCallback {
	private final Queue<P2PService> open=new ConcurrentLinkedQueue<>();

	/** A node in memory, which the caller closes. */
	public static P2PService service() throws Exception {
		return P2PService.open(new MemoryStore(),NodeConfig.localNetwork(),AKeyPair.generate());
	}

	/** Starts a node that runs until the test ends. */
	public P2PNode node() throws Exception {
		var service=service();
		open.add(service);
		return service.node();
	}

	/** The user's address book, kept on a node. */
	public static UserAddressBook addressBook(P2PNode node) {
		var book=new UserAddressBook();
		book.open(node);
		return book;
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
