package convex.gui.node;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.Component;
import java.awt.Container;
import java.awt.EventQueue;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import javax.swing.AbstractButton;
import javax.swing.JLabel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import convex.auth.did.DID;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.gui.identity.Names;
import convex.gui.utils.Toolkit;
import convex.net.PeerRefusedException;
import convex.node.NodeConfig;
import convex.p2p.P2PNode;
import convex.p2p.P2PNode.Inbound;

/** The Network view of a node that others ask to connect to, built on the EDT without a window. */
class NetworkPanelTest {
	@RegisterExtension final TestNodes nodes=new TestNodes();
	private P2PNode node;
	private UserAddressBook addressBook;
	private NodeAccess access;

	@BeforeEach void open() throws Exception {
		Toolkit.init();
		node=nodes.node(NodeConfig.create(Maps.of(NodeConfig.PORT,CVMLong.create(-1),
			P2PNode.INBOUND,Strings.create(Inbound.ALLOWED.toString()))));
		addressBook=TestNodes.addressBook(node);
		access=TestNodes.access(node);
	}

	private static <T> T edt(Callable<T> work) throws Exception {
		var task=new FutureTask<>(work);
		EventQueue.invokeLater(task);
		return task.get();
	}

	private static <T> T get(CompletableFuture<T> future) throws Exception { return future.get(10,TimeUnit.SECONDS); }

	/** The visible text and button labels of the panel, one row of it after another. */
	private String shown() throws Exception {
		var view=NetworkPanel.view(node,addressBook,access);
		return edt(() -> {
			var panel=new NetworkPanel(node,addressBook,access);
			panel.render(view);
			panel.close();
			List<String> found=new ArrayList<>();
			collect(panel,found);
			return String.join("\n",found);
		});
	}

	private static void collect(Component c,List<String> found) {
		if (!c.isVisible()) return;
		String text=c instanceof JLabel label?label.getText():c instanceof AbstractButton button?button.getText():null;
		if (text!=null && !text.isEmpty()) found.add(text);
		if (c instanceof Container container) for (Component child:container.getComponents()) collect(child,found);
	}

	/** What the only row says and offers, after the node's identifier. */
	private void assertRow(AccountKey key,String expected) throws Exception {
		String shown=shown();
		String id=Names.shortIdentifier(DID.forKey(key));
		assertTrue(shown.contains(id+"\n"+expected),shown);
		assertEquals(shown.indexOf(id),shown.lastIndexOf(id),"A node has one row");
	}

	@Test void aNodeAsksAndIsAllowedThenBlocked() throws Exception {
		String quiet=shown();
		assertTrue(quiet.contains("No\nLet nodes connect..."),quiet);
		assertTrue(quiet.contains("To no one yet"),quiet);
		assertFalse(quiet.contains("Copy address"));

		access.listen(0,false);
		assertTrue(shown().contains("Yes, from this computer only\nCopy address\nStop"));
		String address=access.state().get(NodeAccess.ADDRESS).toString();
		P2PNode tau=nodes.node();
		AccountKey key=tau.getNodeKey();
		var refused=assertThrows(ExecutionException.class,() -> get(NetworkPanel.connect(tau,address)));
		assertInstanceOf(PeerRefusedException.class,refused.getCause());
		assertRow(key,"asks to connect, from 127.0.0.1\nAllow\nBlock");

		node.allow(key);
		assertRow(key,"allowed, not connected\nStop allowing\nBlock"); // until it comes back
		// Here it drops the refused connection itself, which it might not have noticed is closed
		tau.block(node.getNodeKey());
		tau.unblock(node.getNodeKey());
		get(NetworkPanel.connect(tau,address));
		assertEquals(1,tau.getSeeds().size(),"A node someone connects to is there for the next start");
		get(node.whenInboundConnectionUpgraded(key));
		assertRow(key,"allowed, connected: it dialled this node\nStop allowing\nBlock");
		assertTrue(shown().contains("Connected:\n1 node"));

		node.block(key);
		assertRow(key,"blocked\nUnblock");
	}

	@Test void aNodeThisOneDialledIsShownAsSuch() throws Exception {
		P2PNode hub=nodes.node();
		get(NetworkPanel.connect(node,"0x"+hub.getNodeKey().toHexString()+"@tcp://localhost:"+hub.getPort()));
		assertRow(hub.getNodeKey(),"connected: this node dialled it\nAllow\nBlock");
	}

	@Test void rowsUseTheUsersOwnNamesAndListBlockedAddresses() throws Exception {
		AccountKey key=nodes.node().getNodeKey();
		node.allow(key);
		node.block(Strings.create("10.0.0.9"));
		addressBook.setName(DID.forKey(key),"Tau");
		addressBook.setName(DID.forKey(node.getNodeKey()),"This desktop");
		String shown=shown();
		assertTrue(shown.contains("This node:\nThis desktop\n"),shown);
		assertTrue(shown.contains("Tau\nallowed, not connected"),shown);
		assertTrue(shown.contains("10.0.0.9\nblocked\nUnblock"),shown);
	}

	@Test void windowsShareTheNode() throws Exception {
		var window=edt(() -> new NetworkWindow(node,addressBook,access));
		window.close();
		assertTrue(node.isRunning());
		AHashMap<Keyword,ACell> view=NetworkPanel.view(node,addressBook,access);
		assertTrue(((AVector<?>)view.get(NetworkPanel.ROWS)).isEmpty());
	}
}
