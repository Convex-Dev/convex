package convex.gui.node;

import javax.swing.JLabel;

import convex.core.data.AString;
import convex.gui.components.LatticePanel;
import net.miginfocom.swing.MigLayout;

/** One line saying whether the application's node is running, and how many nodes it is connected to. */
@SuppressWarnings("serial")
public class AppNodeStatus extends LatticePanel<AString> {
	private final JLabel label=new JLabel(" ");

	public AppNodeStatus(AppNode node) {
		super(node::status,node.changes());
		setLayout(new MigLayout("insets 4","[grow,center]"));
		add(label,"wmin 0");
	}

	@Override protected void render(AString status) {
		label.setText("P2P node: "+status);
		label.setToolTipText(label.getText()); // a reason for not running can be cut short
	}
}
