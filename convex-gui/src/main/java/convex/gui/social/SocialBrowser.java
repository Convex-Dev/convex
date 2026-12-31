package convex.gui.social;

import java.awt.Dimension;

import javax.swing.JTabbedPane;

import convex.gui.components.AbstractGUI;
import convex.gui.node.NetworkPanel;
import convex.gui.node.NodeAccess;
import convex.gui.node.UserAddressBook;
import convex.gui.utils.SymbolIcon;
import convex.gui.utils.Toolkit;
import convex.p2p.P2PNode;
import net.miginfocom.swing.MigLayout;

/**
 * A public social network over the application's P2P node: rooms anyone can join by ID,
 * people to follow, their posts, and the nodes that carry them. Everything shown is
 * lattice state held by the node, which each view watches.
 */
@SuppressWarnings("serial")
public class SocialBrowser extends AbstractGUI {

	/** Shows a node, with the user's own names for people and how others may connect to it. All outlive this window. Construct on the EDT. */
	public SocialBrowser(P2PNode node,UserAddressBook addressBook,NodeAccess access) {
		super("Convex Social");
		var session=own(new SocialSession(node,addressBook));
		setLayout(new MigLayout("fill","[grow]","[][grow]"));
		add(new IdentityPanel(session),"growx, wrap");
		JTabbedPane tabs=new JTabbedPane();
		tabs.addTab("Rooms",icon(0xe0bf),new RoomsPanel(session));
		tabs.addTab("Timeline",icon(0xe8ef),new ConversationPanel(session,session::timeline,session::postToFeed));
		tabs.addTab("People",icon(0xe7ef),new PeoplePanel(session));
		tabs.addTab("Network",icon(0xe335),new NetworkPanel(node,addressBook,access));
		tabs.setPreferredSize(new Dimension(1100,700));
		add(tabs,"grow");
	}

	private static SymbolIcon icon(int code) { return SymbolIcon.get(code,Toolkit.SMALL_ICON_SIZE); }
}
