package convex.gui.node;

import java.awt.Dimension;

import convex.gui.components.AbstractGUI;
import convex.p2p.P2PNode;
import net.miginfocom.swing.MigLayout;

/** The application's node and its connections, in a window of their own. */
@SuppressWarnings("serial")
public class NetworkWindow extends AbstractGUI {

	/** Shows a node, which outlives this window. Construct on the EDT. */
	public NetworkWindow(P2PNode node,UserAddressBook addressBook,NodeAccess access) {
		super("Convex Network");
		setLayout(new MigLayout("fill","[grow]","[grow]"));
		var panel=new NetworkPanel(node,addressBook,access);
		panel.setPreferredSize(new Dimension(1000,500));
		add(panel,"grow");
	}
}
