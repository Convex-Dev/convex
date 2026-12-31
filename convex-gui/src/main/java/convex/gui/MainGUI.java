package convex.gui;

import java.awt.Color;
import java.awt.EventQueue;
import java.util.ArrayList;
import java.util.List;

import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;

import convex.api.Convex;
import convex.gui.components.AbstractGUI;
import convex.gui.components.ActionPanel;
import convex.gui.components.ConnectPanel;
import convex.gui.components.Toast;
import convex.gui.dlfs.DLFSBrowser;
import convex.gui.panels.HomePanel;
import convex.gui.peer.PeerGUI;
import convex.gui.peer.PeerLaunchDialog;
import convex.gui.repl.REPLClient;
import convex.gui.social.SocialBrowser;
import convex.gui.tools.HackerTools;
import convex.gui.utils.Async;
import convex.gui.utils.SymbolIcon;
import convex.gui.utils.Toolkit;
import convex.gui.wallet.WalletApp;
import net.miginfocom.swing.MigLayout;

@SuppressWarnings("serial")
public class MainGUI extends AbstractGUI {
	/** Peer Managers launched from here, in launch order. Used on the EDT. */
	private final List<PeerGUI> peerManagers=new ArrayList<>();

	public MainGUI() {
		super ("Convex Desktop");
		MigLayout layout=new MigLayout("wrap 1","[fill]");
		setLayout(layout);
		
		add(new HomePanel(),"dock center");
		
		ActionPanel actionPanel=new ActionPanel();
		actionPanel.setLayout(new MigLayout("center,align center,wrap 5,gap 12 8"));
		
		JComponent wallet=createLaunchButton("Wallet",Toolkit.WALLET_ICON,this::launchWallet,"Open a Convex Wallet, connecting to any existing network");
		actionPanel.add(wallet);

		JComponent testNet=createLaunchButton("Peer Manager",Toolkit.TESTNET_ICON,this::launchTestNet,"Launch a DevNet with the Peer Manager. This gives you a test network you can use freely for testing and development purposes.");
		actionPanel.add(testNet);
		
		JComponent latticeFS=createLaunchButton("Lattice Filesystem",Toolkit.DLFS_ICON,this::launchDLFS,"Launch a DLFS file browser. EXPERIMENTAL.");
		actionPanel.add(latticeFS);

		JComponent social=createLaunchButton("Social",SymbolIcon.get(0xe0bf,Toolkit.MAIN_ICON_SIZE),this::launchSocial,"Join public rooms and follow people over the P2P network. EXPERIMENTAL.");
		actionPanel.add(social);

		JComponent terminal=createLaunchButton("Terminal",Toolkit.TERMINAL_ICON,this::launchTerminalClient,"Open a Convex REPL terminal, connecting to any existing network");
		actionPanel.add(terminal);
		
		JComponent hacker=createLaunchButton("Hacker Tools",Toolkit.HACKER_ICON,this::launchTools,"Open a set of useful tools for hackers and power users.");
		actionPanel.add(hacker);

		JComponent discord=createLaunchButton("Discord",Toolkit.ECOSYSTEM_ICON,this::launchDiscord,"Go to the Convex community Discord (opens web browser).");
		actionPanel.add(discord);
		
		JComponent explorer=createLaunchButton("Explorer",SymbolIcon.get(0xe87a,Toolkit.MAIN_ICON_SIZE),this::launchExplorer,"Open the local peer explorer (opens web browser).");
		actionPanel.add(explorer);

		JComponent www=createLaunchButton("Documentation",Toolkit.WWW_ICON,this::launchWebsite,"Go to the Convex docs website (opens web browser).");
		actionPanel.add(www);
		
		add(actionPanel,"dock south");
	}
	
	public void launchDLFS() {
		adopt(new DLFSBrowser()).run();
	}

	public void launchSocial() {
		SocialBrowser.open().whenCompleteAsync((browser,failure)->{
			if (failure!=null) Async.showFailure(this,failure);
			else adopt(browser).run();
		}, Async.EDT);
	}

	public void launchWallet() {
		ConnectPanel.tryConnect(this).thenAcceptAsync(convex->{
			if (convex==null) return;
			WalletApp wallet=new WalletApp(convex);
			wallet.own(convex);
			adopt(wallet).run();
		}, Async.EDT);
	}


	public void launchTestNet() {
		PeerLaunchDialog.launchAsync(this).thenAcceptAsync(manager->{
			if (manager!=null) {
				adopt(manager);
				peerManagers.add(manager);
			}
		}, Async.EDT);
	}

	public void launchDiscord() {
		Toolkit.launchBrowser("https://discord.com/invite/xfYGq4CT7v");
	}

	/**
	 * Opens the explorer of the most recently launched local network still running
	 */
	public void launchExplorer() {
		peerManagers.removeIf(AbstractGUI::isClosing);
		Integer port=null;
		for (PeerGUI manager: peerManagers) {
			Integer p=manager.getRestPort();
			if (p!=null) port=p;
		}
		if (port==null) {
			Toast.display(this, "No local server started!", Color.ORANGE);
		} else {
			Toolkit.launchBrowser("http://localhost:"+port+"/explorer");
		}
	}
	
	public void launchTerminalClient() {
		ConnectPanel.tryConnect(this).thenAcceptAsync(convex->{
			if (convex==null) return;
			REPLClient client=new REPLClient(convex);
			client.own(convex);
			adopt(client).run();
		}, Async.EDT);
	}

	public HackerTools launchTools() {
		HackerTools tools=adopt(new HackerTools());
		tools.run();
		return tools;
	}
	
	public void launchWebsite() {
		Toolkit.launchBrowser("https://docs.convex.world");
	}
	
	public JPanel createLaunchButton(String label, ImageIcon icon, Runnable cmd, String tooltip) {
		JButton butt=new JButton(icon);
		butt.addActionListener(e->{
			EventQueue.invokeLater(cmd);
		});
		butt.setToolTipText(tooltip);
		
		JLabel lab = new JLabel(label);
		lab.setFont(Toolkit.BUTTON_FONT);
		lab.setHorizontalAlignment(SwingConstants.CENTER);
		
		JPanel panel=new JPanel();
		panel.setLayout(new MigLayout("center, wrap 1","[align center]"));
		panel.add(butt);
		panel.add(lab);
		return panel;
	}

	/**
	 * Launch the Convex Desktop application and waits until main frame is closed.
	 * Apps launched from Desktop are closed with it.
	 * @param args Command line args
	 */
	public static void main(String... args) {
		MainGUI gui=new MainGUI();
		gui.run();
		gui.waitForClose();
		System.exit(0);
	}

}
