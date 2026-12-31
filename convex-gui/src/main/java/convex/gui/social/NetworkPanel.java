package convex.gui.social;

import java.awt.event.ActionEvent;

import javax.swing.DefaultListModel;
import javax.swing.JLabel;
import javax.swing.JPanel;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.gui.components.ActionButton;
import convex.gui.components.ActionPanel;
import convex.gui.components.BaseListComponent;
import convex.gui.components.Identicon;
import convex.gui.components.LatticePanel;
import convex.gui.components.ScrollyList;
import convex.gui.utils.Async;
import convex.gui.utils.Toolkit;
import convex.node.LatticeConnectionManager;
import net.miginfocom.swing.MigLayout;

/** This node, and the nodes it is connected to now. */
@SuppressWarnings("serial")
class NetworkPanel extends LatticePanel<AHashMap<AccountKey,AHashMap<Keyword,CVMBool>>> {
	private final SocialSession session;
	private final JLabel status=new JLabel();
	final DefaultListModel<AVector<ACell>> peers=new DefaultListModel<>();
	private final ScrollyList<AVector<ACell>> list=new ScrollyList<>(peers,PeerComponent::new);

	NetworkPanel(SocialSession session) {
		super(session.node().routes());
		this.session=session;
		setLayout(new MigLayout("fill, insets 0","[grow]","[][grow][]"));
		var node=session.node();
		JPanel self=new JPanel(new MigLayout("insets 4","[][]"));
		self.add(new JLabel("This node:"));
		JLabel key=new JLabel(node.getNodeKey().toChecksumHex());
		key.setFont(Toolkit.MONO_FONT);
		self.add(key,"wrap");
		self.add(new JLabel("Listening:"));
		self.add(new JLabel(node.getHostAddress()==null?"No, it connects to other nodes only":"Port "+node.getPort()),"wrap");
		self.add(new JLabel("Connected:"));
		self.add(status);
		add(self,"growx, wrap");
		add(list,"grow, wrap");
		JPanel actions=new ActionPanel();
		actions.add(ActionButton.build("Connect...",0xe157,this::connect,"Connect to a node by its address"));
		add(actions,"growx");
	}

	private void connect(ActionEvent e) {
		String address=SocialWidgets.ask(this,"Connect","Address, as host:port or <node key>@tcp://host:port");
		if (address!=null) Async.whileBusy(e,Async.background(() -> session.connect(address)).thenCompose(done -> done));
	}

	@Override protected void render(AHashMap<AccountKey,AHashMap<Keyword,CVMBool>> routes) {
		AVector<AVector<ACell>> rows=Vectors.empty();
		for (var entry:routes.entrySet()) rows=rows.conj(Vectors.of(entry.getKey(),entry.getValue()));
		status.setText(rows.isEmpty()?"To no one yet. Connect to a node that carries your rooms.":rows.count()+(rows.count()==1?" node":" nodes"));
		SocialWidgets.update(peers,rows);
		list.revalidate();
		list.repaint();
	}

	private static class PeerComponent extends BaseListComponent {
		PeerComponent(AVector<ACell> row) {
			setLayout(new MigLayout("insets 2","[][][]"));
			AccountKey key=(AccountKey)row.get(0);
			add(new Identicon(key,Toolkit.IDENTICON_SIZE_LARGE));
			JLabel label=new JLabel(key.toChecksumHex());
			label.setFont(Toolkit.MONO_FONT);
			add(label);
			boolean opened=CVMBool.TRUE.equals(((AHashMap<?,?>)row.get(1)).get(LatticeConnectionManager.OUTBOUND));
			add(new JLabel(opened?"connected by this node":"connected to this node"));
		}
	}
}
