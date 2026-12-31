package convex.gui.node;

import java.awt.event.ActionEvent;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import javax.swing.DefaultListModel;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;

import convex.auth.did.DID;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.gui.components.ActionButton;
import convex.gui.components.ActionPanel;
import convex.gui.components.BaseListComponent;
import convex.gui.components.LatticePanel;
import convex.gui.components.ScrollyList;
import convex.gui.components.Widgets;
import convex.gui.identity.Identity;
import convex.gui.identity.IdentityChip;
import convex.gui.identity.IdentityChip.Form;
import convex.gui.identity.LocalName;
import convex.gui.identity.Names;
import convex.gui.keys.KeyRing;
import convex.gui.utils.Async;
import convex.gui.utils.Toolkit;
import convex.gui.utils.UpdateTrigger;
import convex.net.PeerName;
import convex.net.PeerResolver;
import convex.node.LatticeConnectionManager;
import convex.p2p.ConnectionRequests;
import convex.p2p.P2PNode;
import convex.p2p.P2PNode.Inbound;
import net.miginfocom.swing.MigLayout;

/**
 * This node, how other nodes may connect to it, and the nodes it deals with: those asking
 * to connect, connected now, allowed, and blocked. Each node has one row, with its key,
 * the name the user gave it and what the user can do about it. A name that a node claims
 * for itself is not shown.
 */
@SuppressWarnings("serial")
public class NetworkPanel extends LatticePanel<AHashMap<Keyword,ACell>> {

	/** View fields: {@link NodeAccess#state()}, the user's name for this node, the number of nodes connected, and a row for each node */
	static final Keyword ACCESS=Keyword.intern("access");
	static final Keyword SELF=Keyword.intern("self");
	static final Keyword CONNECTED=Keyword.intern("connected");
	static final Keyword ROWS=Keyword.intern("rows");

	/** Row fields: a node key or a blocked address, the user's name for the node, and what it is doing */
	static final Keyword ID=Keyword.intern("id");
	static final Keyword NAME=Keyword.intern("name");
	static final Keyword STANDING=Keyword.intern("standing");
	/** Row flags, absent if not so */
	static final Keyword ALLOWED=Keyword.intern("allowed");
	static final Keyword BLOCKED=Keyword.intern("blocked");

	private final P2PNode node;
	private final UserAddressBook addressBook;
	private final NodeAccess access;

	private final IdentityChip self=new IdentityChip(KeyRing.get(),Form.COMPACT);
	private final JLabel listening=new JLabel();
	private final ActionButton copyAddress=ActionButton.build("Copy address",0xe14d,this::copyAddress,"Copy what someone needs to connect their node to yours");
	private final ActionButton listen=ActionButton.build("Let nodes connect...",0xe335,this::listen,"Listen for connections from other nodes");
	private final ActionButton stop=ActionButton.build("Stop",0xe5c9,this::stop,"Stop listening, and close the connections other nodes opened");
	private final JCheckBox anyone=new JCheckBox("Let any node connect, not only those I allow");
	private final JLabel connected=new JLabel();
	final DefaultListModel<AHashMap<Keyword,ACell>> rows=new DefaultListModel<>();
	private final ScrollyList<AHashMap<Keyword,ACell>> list=new ScrollyList<>(rows,NodeComponent::new);
	/** The address last shown, for copying */
	private AString address;

	/** Shows the application's node while it runs, with the user's own names for nodes. */
	public NetworkPanel(P2PNode node,UserAddressBook addressBook,NodeAccess access) {
		super(() -> view(node,addressBook,access),UpdateTrigger.any(UpdateTrigger.changes(node.getApplication()),
			UpdateTrigger.changes(node.routes()),UpdateTrigger.changes(node.requests()),
			addressBook.changes(),access.changes()));
		this.node=node;
		this.addressBook=addressBook;
		this.access=access;
		setLayout(new MigLayout("fill, insets 0","[grow]","[][grow][]"));
		JPanel top=new JPanel(new MigLayout("insets 4, hidemode 3"));
		top.add(new JLabel("This node:"));
		top.add(self,"wrap");
		top.add(new JLabel("Other nodes can connect:"));
		top.add(listening,"split 4");
		top.add(copyAddress);
		top.add(listen);
		top.add(stop,"wrap");
		anyone.addActionListener(this::serve);
		top.add(anyone,"skip, wrap");
		top.add(new JLabel("Connected:"));
		top.add(connected);
		add(top,"growx, wrap");
		add(list,"grow, wrap");
		JPanel actions=new ActionPanel();
		actions.add(ActionButton.build("Connect...",0xe157,this::connect,"Connect to a node by its address"));
		add(actions,"growx");
	}

	// ===== View =====

	/** Everything the panel shows. Can block, so call it off the EDT. */
	static AHashMap<Keyword,ACell> view(P2PNode node,UserAddressBook addressBook,NodeAccess access) {
		return Maps.of(ACCESS,access.state(),SELF,addressBook.name(DID.forKey(node.getNodeKey())),
			CONNECTED,CVMLong.create(node.routes().value().count()),ROWS,rows(node,addressBook));
	}

	/** Nodes asking to connect, latest first, then those connected, allowed and blocked, and blocked addresses. */
	private static AVector<ACell> rows(P2PNode node,UserAddressBook addressBook) {
		Set<AccountKey> allowed=new HashSet<>(node.allowedNodes());
		Set<AccountKey> blocked=new HashSet<>(node.blockedNodes());
		AVector<ACell> rows=Vectors.empty();

		var requests=node.requests().value();
		List<AccountKey> asking=new ArrayList<>(requests.keySet());
		asking.sort(Comparator.comparingLong(key -> -((CVMLong)requests.get(key).get(ConnectionRequests.LAST_TRIED)).longValue()));
		Set<AccountKey> shown=new HashSet<>(blocked);
		for (AccountKey key:asking) {
			ACell from=requests.get(key).get(ConnectionRequests.ADDRESS);
			if (shown.add(key)) rows=rows.conj(row(addressBook,key,"asks to connect"+(from==null?"":", from "+from),allowed));
		}
		for (var route:node.routes().value().entrySet()) {
			boolean opened=CVMBool.TRUE.equals(route.getValue().get(LatticeConnectionManager.OUTBOUND));
			if (shown.add(route.getKey())) {
				rows=rows.conj(row(addressBook,route.getKey(),opened?"connected: this node dialled it":"connected: it dialled this node",allowed));
			}
		}
		for (AccountKey key:node.allowedNodes()) {
			if (shown.add(key)) rows=rows.conj(row(addressBook,key,"not connected",allowed));
		}
		for (AccountKey key:node.blockedNodes()) rows=rows.conj(row(addressBook,key,"blocked",Set.of()).assoc(BLOCKED,CVMBool.TRUE));
		for (AString host:node.blockedAddresses()) rows=rows.conj(Maps.of(ID,host,STANDING,Strings.create("blocked"),BLOCKED,CVMBool.TRUE));
		return rows;
	}

	private static AHashMap<Keyword,ACell> row(UserAddressBook addressBook,AccountKey key,String doing,Set<AccountKey> allowed) {
		boolean isAllowed=allowed.contains(key);
		AHashMap<Keyword,ACell> row=Maps.of(ID,key,NAME,addressBook.name(DID.forKey(key)),
			STANDING,Strings.create(isAllowed?"allowed, "+doing:doing));
		return isAllowed?row.assoc(ALLOWED,CVMBool.TRUE):row;
	}

	@Override protected void render(AHashMap<Keyword,ACell> view) {
		showNode(self,node.getNodeKey(),view.get(SELF));
		var state=(AHashMap<?,?>)view.get(ACCESS);
		address=(AString)state.get(NodeAccess.ADDRESS);
		ACell problem=state.get(NodeAccess.PROBLEM);
		listening.setText(address!=null?(CVMBool.TRUE.equals(state.get(NodeAccess.EVERYWHERE))?"Yes, from other computers too":"Yes, from this computer only")
			:problem==null?"No":"No. "+problem);
		copyAddress.setVisible(address!=null);
		stop.setVisible(address!=null);
		listen.setVisible(address==null);
		anyone.setSelected(CVMBool.TRUE.equals(state.get(NodeAccess.ANYONE)));
		long count=((CVMLong)view.get(CONNECTED)).longValue();
		connected.setText(count==0?"To no one yet. Connect to a node that carries your rooms.":count+(count==1?" node":" nodes"));
		@SuppressWarnings("unchecked")
		var latest=(AVector<AHashMap<Keyword,ACell>>)view.get(ROWS);
		Widgets.update(rows,latest);
		list.revalidate();
		list.repaint();
	}

	/** Shows a node as the identity its key is. */
	private void showNode(IdentityChip chip,AccountKey key,ACell name) {
		chip.setIdentity(Identity.forKey(key),Names.of(name,null),node.getDIDAuthorizer());
	}

	private class NodeComponent extends BaseListComponent {
		NodeComponent(AHashMap<Keyword,ACell> row) {
			setLayout(new MigLayout("insets 2","[300:n][][250:n][][]"));
			if (row.get(ID) instanceof AccountKey key) {
				var chip=new IdentityChip(KeyRing.get(),Form.COMPACT);
				showNode(chip,key,row.get(NAME));
				add(chip);
				add(LocalName.button(addressBook,() -> DID.forKey(key)));
			} else {
				JLabel host=new JLabel(row.get(ID).toString());
				host.setFont(Toolkit.MONO_FONT);
				add(host,"span 2");
			}
			add(new JLabel(row.get(STANDING).toString()));
			if (row.containsKey(BLOCKED)) {
				add(new ActionButton("Unblock",e -> run(e,() -> unblock(row.get(ID)))));
			} else {
				var key=(AccountKey)row.get(ID);
				if (row.containsKey(ALLOWED)) add(new ActionButton("Stop allowing",e -> run(e,() -> node.disallow(key))));
				else add(new ActionButton("Allow",e -> run(e,() -> node.allow(key))));
				add(new ActionButton("Block",e -> run(e,() -> node.block(key))));
			}
		}
	}

	private void unblock(ACell id) {
		if (id instanceof AccountKey key) node.unblock(key);
		else node.unblock((AString)id);
	}

	// ===== Actions =====

	private static void run(ActionEvent e,Runnable work) {
		Async.whileBusy(e,Async.background(() -> {
			work.run();
			return null;
		}));
	}

	private void copyAddress(ActionEvent e) {
		if (address!=null) Widgets.copy(this,"Address",address.toString());
	}

	private void listen(ActionEvent e) {
		var port=new JSpinner(new SpinnerNumberModel(NodeAccess.DEFAULT_PORT,1,65535,1));
		port.setEditor(new JSpinner.NumberEditor(port,"#"));
		var from=new JComboBox<>(new String[] {"Programs on this computer","Any computer that can reach this one"});
		JPanel prompt=new JPanel(new MigLayout("insets 0, wrap 2"));
		prompt.add(new JLabel("Nodes run by:"));
		prompt.add(from);
		prompt.add(new JLabel("Port:"));
		prompt.add(port);
		if (JOptionPane.showConfirmDialog(this,prompt,"Let Nodes Connect",JOptionPane.OK_CANCEL_OPTION,
			JOptionPane.PLAIN_MESSAGE)!=JOptionPane.OK_OPTION) return;
		int chosen=(Integer)port.getValue();
		boolean everywhere=from.getSelectedIndex()==1;
		Async.whileBusy(e,Async.background(() -> {
			access.listen(chosen,everywhere);
			return null;
		}));
	}

	private void stop(ActionEvent e) {
		Async.whileBusy(e,Async.background(() -> {
			access.stop();
			return null;
		}));
	}

	private void serve(ActionEvent e) {
		boolean wanted=anyone.isSelected();
		var work=Async.background(() -> {
			access.serve(wanted?Inbound.ANYONE:Inbound.ALLOWED);
			return null;
		});
		// The view has not changed if this fails, so nothing else puts the box back
		work.whenCompleteAsync((done,failure) -> { if (failure!=null) anyone.setSelected(!wanted); },Async.EDT);
		Async.whileBusy(e,work);
	}

	private void connect(ActionEvent e) {
		String text=Widgets.ask(this,"Connect","Address, as host:port or <node key>@tcp://host:port");
		if (text!=null) Async.whileBusy(e,Async.background(() -> connect(node,text)).thenCompose(done -> done));
	}

	/**
	 * Connects to a node and remembers it as a seed, so that the next start can use it.
	 *
	 * @param address peer name, as {@link PeerResolver#parse} reads it
	 */
	static CompletableFuture<Void> connect(P2PNode node,String address) {
		PeerName name=PeerResolver.parse(address);
		return node.connect(name).thenAccept(peer -> node.addSeed(name));
	}
}
