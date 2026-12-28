package convex.gui.peer;

import java.awt.Color;
import java.awt.Component;
import java.io.File;
import java.net.InetSocketAddress;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.JTabbedPane;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;

import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.AWalletEntry;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.util.FileUtils;
import convex.gui.components.FilePicker;
import convex.gui.components.HostCombo;
import convex.gui.components.Toast;
import convex.gui.components.account.KeyPairCombo;
import convex.gui.keys.KeyAccess;
import convex.gui.utils.Async;
import convex.gui.utils.SymbolIcon;
import convex.gui.utils.Toolkit;
import convex.net.IPUtils;
import net.miginfocom.swing.MigLayout;

public class PeerLaunchDialog {

	/**
	 * Prompts for launch details on the EDT and launches a Peer Manager asynchronously
	 * off the EDT so the UI stays responsive.
	 * @param parent Parent component for dialogs
	 * @return Future for the running Peer Manager, or null if cancelled or launch failed
	 */
	public static CompletableFuture<PeerGUI> launchAsync(JComponent parent) {
		Callable<PeerGUI> task=prepareLaunch(parent);
		if (task==null) return CompletableFuture.completedFuture(null);
		Toast.display(parent, "Launching peer network...", Toast.INFO);
		return Async.background(task).handleAsync((manager, e)->{
			if (e!=null) {
				Throwable cause=(e.getCause()!=null)?e.getCause():e;
				JOptionPane.showMessageDialog(parent,
						Toolkit.plainMessage("Peer launch failed\n\nReason: "+cause.getMessage()),
						"Peer Launch Failed", JOptionPane.ERROR_MESSAGE);
				return null;
			}
			return manager;
		}, Async.EDT);
	}

	/**
	 * Prompts for launch details and launches a Peer Manager.
	 * @param parent Parent component for dialogs
	 * @return The running Peer Manager, or null if cancelled or the launch failed
	 */
	public static PeerGUI runLaunchDialog(JComponent parent) {
		Callable<PeerGUI> task=prepareLaunch(parent);
		if (task==null) return null;
		try {
			return task.call();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Exception e) {
			JOptionPane.showMessageDialog(parent,
					Toolkit.plainMessage("Peer launch failed\n\nReason: "+e.getMessage()),
					"Peer Launch Failed", JOptionPane.ERROR_MESSAGE);
		}
		return null;
	}

	/**
	 * Prompts for launch details and unlocks any chosen key on the EDT, returning
	 * the launch work to execute.
	 */
	private static Callable<PeerGUI> prepareLaunch(JComponent parent) {
		// Local testnet options
		
		JPanel testNetPanel=new JPanel();
		testNetPanel.setLayout(new MigLayout("fill,wrap 3","","[fill]10[fill][40]"));
		
		testNetPanel.add(new JLabel("Number of Peers:"));
		JSpinner peerCountSpinner = new JSpinner();
		// Note: about 300 max number of clients before hitting juice limits for account creation
		peerCountSpinner.setModel(new SpinnerNumberModel(PeerGUI.DEFAULT_NUM_PEERS, 1, 100, 1));
		testNetPanel.add(peerCountSpinner);
		testNetPanel.add(Toolkit.makeHelp("Select a number of peers to include in the genesis state and launch initially. More can be added later. 3-5 recommended for local devnet testing"));
	
		testNetPanel.add(new JLabel("Genesis Key:   "));
		KeyPairCombo keyField=KeyPairCombo.create();
	
		testNetPanel.add(keyField);
		testNetPanel.add(Toolkit.makeHelp("Select genesis key for the network. The genesis key will be the key used for the first peer and initial governance accounts."));
	
		testNetPanel.add(new JPanel());
		
		JButton randomise=new JButton("Randomise",SymbolIcon.get(0xe863,Toolkit.SMALL_ICON_SIZE)); 
		randomise.addActionListener(e->{
			AKeyPair newKP=AKeyPair.generate();
			// System.err.println("Generated key "+newKP.getAccountKey());
			// Note we go to the model directly, JComboBox doeesn't like
			// setting a selected item to something not in the list when not editable
			keyField.getModel().setSelectedItem(HotWalletEntry.create(newKP,"Random genesis key pair for testing"));
		});
		testNetPanel.add(randomise);
		testNetPanel.add(Toolkit.makeHelp("Randomise the genesis key. Fine for testing purposes."));

		
		// Temporary peer options
		JPanel joinPanel=new JPanel();
		joinPanel.setLayout(new MigLayout("fill,wrap 3","","[fill]10[fill][40]"));
		joinPanel.add(new JLabel("Source Peer:"));
		HostCombo hostField=new HostCombo();
		hostField.setToolTipText("Enter a peer address to join e.g. peer.convex.live:18888");
		joinPanel.add(hostField);
		joinPanel.add(Toolkit.makeHelp("Select an existing peer to join with the new peer. Should be a trusted source for the global state and current consensus ordering."));

		joinPanel.add(new JLabel("Peer Key:   "));
		KeyPairCombo peerKeyField=KeyPairCombo.create();
		joinPanel.add(peerKeyField);
		joinPanel.add(Toolkit.makeHelp("Select peer key for the new peer."));
		
		joinPanel.add(new JLabel("Etch Store:   "));
		FilePicker filePicker=new FilePicker(FileUtils.getFile("~/.convex/etch.db").getAbsolutePath());
		joinPanel.add(filePicker);
		joinPanel.add(Toolkit.makeHelp("Select Etch database file for peer operation."));

		// Restore Backup options (.cad3 backup or .etch store / GC snapshot)
		JPanel restorePanel=new JPanel();
		restorePanel.setLayout(new MigLayout("fill,wrap 3","","[fill]10[fill]10[fill]10[fill]"));
		restorePanel.add(new JLabel("Backup File:  "));
		FilePicker backupPicker=new FilePicker("");
		restorePanel.add(backupPicker);
		restorePanel.add(Toolkit.makeHelp("Select a .cad3 backup from 'convex peer backup' or an Etch store / GC snapshot file."));

		restorePanel.add(new JLabel("Peer Key:     "));
		KeyPairCombo restoreKeyField=KeyPairCombo.create();
		restorePanel.add(restoreKeyField);
		restorePanel.add(Toolkit.makeHelp("Select the peer key pair matching the backup's :key."));

		restorePanel.add(new JLabel("Etch Store:   "));
		FilePicker restoreStorePicker=new FilePicker("");
		restorePanel.add(restoreStorePicker);
		restorePanel.add(Toolkit.makeHelp("Optional target Etch store file. Leave blank to mount an Etch snapshot directly or use a temporary store for a .cad3 backup."));

		restorePanel.add(new JLabel("Bootstrap Peer:"));
		JTextField restoreBootstrapField=new JTextField(24);
		restoreBootstrapField.setToolTipText("Optional peer address to reconnect to a multi-peer network (e.g. peer.convex.live:18888)");
		restorePanel.add(restoreBootstrapField);
		restorePanel.add(Toolkit.makeHelp("Optional: enter another peer's address if restoring a peer from a multi-peer network."));

		JTabbedPane tabs=new JTabbedPane();
		tabs.add(testNetPanel,"Local Testnet");
		tabs.add(joinPanel,"Join Network");
		tabs.add(restorePanel,"Restore Backup");

		int result = JOptionPane.showConfirmDialog(parent, tabs, 
	               "Peer Launch Details", 
	               JOptionPane.OK_CANCEL_OPTION, 
	               JOptionPane.QUESTION_MESSAGE,
	               SymbolIcon.get(0xeb9b,Toolkit.ICON_SIZE));
		// The dialog has gone, so stop the key pickers following the key ring
		keyField.close();
		peerKeyField.close();
		restoreKeyField.close();
	    if (result == JOptionPane.OK_OPTION) {
	    	try {
	    		Component selected=tabs.getSelectedComponent();
		    	if (selected==testNetPanel) {
		    		int numPeers=(Integer)peerCountSpinner.getValue();
		    		AWalletEntry we=keyField.getWalletEntry();
		    		if (we==null) throw new IllegalStateException("No key pair selected");
		    		
		       		AKeyPair kp=KeyAccess.unlockForUse(parent,we);
		    		if (kp==null) {
		    			Toast.display(parent, "Launch cancelled: Locked genesis key", Color.RED);
		    			return null;
		    		}
		    		return ()->PeerGUI.launchPeerGUI(numPeers, kp);
		    	} else if (selected==joinPanel) {
		    		String host=hostField.getText();
		    		InetSocketAddress sa=IPUtils.toInetSocketAddress(host);
		    		if (sa==null) throw new IllegalArgumentException("Invalid host address for joining");
		    		
		    		AWalletEntry we=peerKeyField.getWalletEntry();
		    		if (we==null) throw new IllegalArgumentException("No peer key selected");
		    		AKeyPair kp=KeyAccess.unlockForUse(parent,we);
		    		if (kp==null) {
		    			Toast.display(parent, "Launch cancelled: Locked peer key", Toast.FAIL);
		    			return null;
		    		}
		    		String storePath=filePicker.getText();
		    		return ()->PeerGUI.launchPeerGUI(sa, kp, storePath);
		    	} else if (selected==restorePanel) {
		    		File backupFile=backupPicker.getFile();
		    		if (backupFile==null || !backupFile.isFile()) {
		    			throw new IllegalArgumentException("Please select an existing backup file (.cad3 or .etch)");
		    		}
		    		AWalletEntry we=restoreKeyField.getWalletEntry();
		    		if (we==null) throw new IllegalArgumentException("No peer key selected");
		    		AKeyPair kp=KeyAccess.unlockForUse(parent,we);
		    		if (kp==null) {
		    			Toast.display(parent, "Launch cancelled: Locked peer key", Toast.FAIL);
		    			return null;
		    		}
		    		String storePath=restoreStorePicker.getText();
		    		String bootstrapText=restoreBootstrapField.getText();
		    		InetSocketAddress bootstrap=null;
		    		if (bootstrapText!=null && !bootstrapText.isBlank()) {
		    			bootstrap=IPUtils.toInetSocketAddress(bootstrapText.trim());
		    			if (bootstrap==null) throw new IllegalArgumentException("Invalid bootstrap peer address: "+bootstrapText);
		    		}
		    		InetSocketAddress finalBootstrap=bootstrap;
		    		return ()->PeerGUI.launchPeerGUI(backupFile.toPath(), kp, storePath, finalBootstrap);
		    	}
	    	} catch (Exception e) {
	    		JOptionPane.showMessageDialog(parent,
	    				Toolkit.plainMessage("Peer launch failed\n\nReason: "+e.getMessage()),
	    				"Peer Launch Failed", JOptionPane.ERROR_MESSAGE);
	    	}
	    }
	    return null;
	}

}
