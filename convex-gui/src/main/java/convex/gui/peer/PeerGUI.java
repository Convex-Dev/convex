package convex.gui.peer;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import javax.swing.DefaultListModel;
import javax.swing.JPanel;
import javax.swing.JTabbedPane;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.api.Convex;
import convex.api.ConvexLocal;
import convex.core.Result;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.AWalletEntry;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.cvm.Address;
import convex.core.cvm.Keywords;
import convex.core.cvm.Migrations;
import convex.core.cvm.State;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.init.Init;
import convex.core.util.Cleanup;
import convex.gui.components.AbstractGUI;
import convex.gui.components.account.AccountsPanel;
import convex.gui.keys.KeyGenPanel;
import convex.gui.keys.KeyRing;
import convex.gui.keys.KeyRingPanel;
import convex.gui.models.StateModel;
import convex.gui.tools.MessageFormatPanel;
import convex.gui.utils.Async;
import convex.gui.utils.Toolkit;
import convex.peer.API;
import convex.peer.PeerException;
import convex.peer.Server;
import convex.restapi.RESTServer;

@SuppressWarnings("serial")
public class PeerGUI extends AbstractGUI {

	private static final Logger log = LoggerFactory.getLogger(PeerGUI.class.getName());

	public static final int DEFAULT_NUM_PEERS=3;
	
	
	public State genesisState;
	private StateModel<State> latestState = StateModel.create(genesisState);
	
	protected DefaultListModel<ConvexLocal> peerList = new DefaultListModel<ConvexLocal>();

	/** Keys this Peer Manager added to the key ring, removed when it closes */
	private final List<AWalletEntry> tempKeys=new CopyOnWriteArrayList<>();

	/**
	 * Launch the application.
	 * @param args Command line arguments
	 * @throws Exception in case of failure
	 */
	public static void main(String[] args) throws Exception {
		// call to set up Look and Feel
		Toolkit.init();
		
		PeerGUI gui=launchPeerGUI(DEFAULT_NUM_PEERS, AKeyPair.generate());
		gui.waitForClose();
		System.exit(0);
	}

	public static PeerGUI launchPeerGUI(int peerNum, AKeyPair genesisKey) throws InterruptedException, PeerException {
		PeerGUI manager = create(peerNum,genesisKey);
		manager.run();
		return manager;
	}
	
	/**
	 * Launch a peer, joining an existing network
	 * @param sa Socket address of source peer to sync with
	 * @param kp Key pair for new peer
	 * @return PeerGUI instance
	 * @throws InterruptedException In case of interrupt
	 * @throws PeerException In case of peer launch error
	 */
	public static PeerGUI launchPeerGUI(InetSocketAddress sa, AKeyPair kp) throws InterruptedException, PeerException {
		return launchPeerGUI(sa, kp, null);
	}

	/**
	 * Launch a peer, joining an existing network with an optional Etch store path
	 * @param sa Socket address of source peer to sync with
	 * @param kp Key pair for new peer
	 * @param storePath Optional Etch store file path (blank/null uses default store)
	 * @return PeerGUI instance
	 * @throws InterruptedException In case of interrupt
	 * @throws PeerException In case of peer launch error
	 */
	public static PeerGUI launchPeerGUI(InetSocketAddress sa, AKeyPair kp, String storePath) throws InterruptedException, PeerException {
		DefaultListModel<ConvexLocal> peerList=new DefaultListModel<>();
		
		HashMap<Keyword, Object> config=new HashMap<>();
		config.put(Keywords.KEYPAIR,kp);
		config.put(Keywords.SOURCE,sa);
		if ((storePath!=null)&&!storePath.isBlank()) {
			config.put(Keywords.STORE, storePath.trim());
		}
		Server server=API.launchPeer(config);
		try {
			ConvexLocal convex=ConvexLocal.connect(server);
			peerList.addElement(convex);
			PeerGUI manager =  new PeerGUI(peerList,null,List.of());
			manager.run();
			return manager;
		} catch (Throwable e) {
			abandon(e,peerList,List.of(server));
			throw e;
		}
	}

	/**
	 * Launches a peer restored from a {@code .cad3} peer backup or an Etch store / GC snapshot.
	 *
	 * @param backupFile Path to the {@code .cad3} backup or Etch snapshot file
	 * @param kp Peer key pair matching the backup's {@code :key}
	 * @param storePath Optional target Etch store path (blank/null mounts Etch directly or uses a temporary store for CAD3)
	 * @param bootstrapPeer Optional bootstrap peer address to reconnect to a multi-peer network after restore
	 * @return PeerGUI instance
	 * @throws InterruptedException In case of interrupt
	 * @throws PeerException In case of peer launch or restore error
	 */
	public static PeerGUI launchPeerGUI(Path backupFile, AKeyPair kp, String storePath,
			InetSocketAddress bootstrapPeer) throws InterruptedException, PeerException {
		DefaultListModel<ConvexLocal> peerList=new DefaultListModel<>();

		HashMap<Keyword, Object> extraConfig=new HashMap<>();
		if ((storePath!=null)&&!storePath.isBlank()) {
			extraConfig.put(Keywords.STORE, storePath.trim());
		}
		if (bootstrapPeer!=null) {
			extraConfig.put(Keywords.SOURCE, bootstrapPeer);
		}
		Server server=Server.fromBackupFile(kp, backupFile, extraConfig);
		try {
			ConvexLocal convex=ConvexLocal.connect(server);
			peerList.addElement(convex);
			PeerGUI manager = new PeerGUI(peerList,null,List.of());
			manager.run();
			return manager;
		} catch (Throwable e) {
			abandon(e,peerList,List.of(server));
			throw e;
		}
	}

	/**
	 * Launches a Peer Manager for a server, which it takes over: the server closes with
	 * the Peer Manager, or at once if the launch fails.
	 * @param server Server to launch and manage
	 * @return The running Peer Manager
	 * @throws InterruptedException In case of interrupt
	 * @throws PeerException In case of peer launch error
	 */
	public static PeerGUI launchPeerGUI(Server server) throws InterruptedException, PeerException {
		DefaultListModel<ConvexLocal> peerList=new DefaultListModel<>();

		try {
			server.launch();
			ConvexLocal convex=ConvexLocal.connect(server);
			peerList.addElement(convex);
			PeerGUI manager =  new PeerGUI(peerList,null,List.of());
			manager.run();
			return manager;
		} catch (Throwable e) {
			abandon(e,peerList,List.of(server));
			throw e;
		}
	}

	public static PeerGUI create(int peerCount, AKeyPair genesisKey) throws PeerException {
		return create(peerCount,genesisKey,null);
	}

	/**
	 * Create the Peer GUI with a specific REST API port
	 * @param peerCount Number of peers to launch
	 * @param genesisKey Genesis key pair
	 * @param restPort Port for REST API, 0 for a random port, null for the default port
	 * @return PeerGUI instance
	 * @throws PeerException If peer startup fails
	 */
	public static PeerGUI create(int peerCount, AKeyPair genesisKey, Integer restPort) throws PeerException {
		List<AWalletEntry> tempKeys=new ArrayList<>();
		try {
			DefaultListModel<ConvexLocal> peerList=launchAllPeers(peerCount,genesisKey,tempKeys);
			try {
				return new PeerGUI(peerList,restPort,tempKeys);
			} catch (Throwable e) {
				abandon(e,peerList,List.of());
				throw e;
			}
		} catch (Throwable e) {
			// Added for a network that never came up
			removeKeys(tempKeys);
			throw e;
		}
	}

	/**
	 * Closes what a launch that failed had opened: each listed peer's client and server,
	 * then the other servers given. A failure closing one is added to the launch failure
	 * and leaves the rest to close.
	 */
	private static void abandon(Throwable failure, DefaultListModel<ConvexLocal> peerList, List<Server> servers) {
		List<AutoCloseable> opened=new ArrayList<>();
		for (int i=0; i<peerList.getSize(); i++) {
			ConvexLocal peer=peerList.getElementAt(i);
			opened.add(peer);
			opened.add(peer.getLocalServer());
		}
		opened.addAll(servers);
		for (AutoCloseable resource: opened) {
			try {
				resource.close();
			} catch (Throwable t) {
				if (t instanceof InterruptedException) Thread.currentThread().interrupt();
				failure.addSuppressed(t);
			}
		}
	}

	/** Removes keys from the key ring. */
	private static void removeKeys(List<AWalletEntry> keys) {
		KeyRing keyRing=KeyRing.get();
		for (AWalletEntry we: keys) {
			keyRing.remove(we);
		}
	}

	/**
	 * Adds a temporary key to the key ring, recording it if it was not already present
	 */
	private static void addTempKey(List<AWalletEntry> tempKeys, AWalletEntry we) {
		if (KeyRing.get().add(we)) tempKeys.add(we);
	}

	private static DefaultListModel<ConvexLocal> launchAllPeers(int peerCount, AKeyPair genesisKey, List<AWalletEntry> tempKeys) throws PeerException {
		List<AKeyPair> KEYPAIRS=new ArrayList<>();
		List<AccountKey> PEERKEYS;
		for (int i=0; i<peerCount; i++) {
			KEYPAIRS.add(AKeyPair.generate());
		}

        HotWalletEntry gwe = HotWalletEntry.create(genesisKey,"Genesis key pair (temp)");
		addTempKey(tempKeys,gwe);

		AccountKey genPK=genesisKey.getAccountKey();
		
		PEERKEYS=KEYPAIRS.stream().map(kp->kp.getAccountKey()).collect(Collectors.toList());
		// Fresh local network: launch at the latest supported protocol version
		State genesisState=Migrations.applyAll(Init.createState(genPK,genPK,PEERKEYS));

		try {
			DefaultListModel<ConvexLocal> peerList=new DefaultListModel<>();
			List<Server> serverList = API.launchLocalPeers(KEYPAIRS,genesisState);
			try {
				for (Server server: serverList) {
					Address controller=server.getPeerController();
					AKeyPair kp=server.getControllerKey();
					ConvexLocal convex=Convex.connect(server, controller, kp);
					peerList.addElement(convex);

					if (kp==null) {
						// Use the controller key from the key ring if present and unlocked.
						// No prompt here: launching may not be on the EDT.
						AWalletEntry we=KeyRing.get().findFor(convex);
						if ((we!=null)&&!we.isLocked()) kp=we.getKeyPair();
						convex.setKeyPair(kp);
					}

					// initial wallet list
			        HotWalletEntry we = HotWalletEntry.create(server.getKeyPair(),"Peer key pair (temp)");
					addTempKey(tempKeys,we);
				}
				return peerList;
			} catch (Throwable e) {
				// Running but in no Peer Manager yet, so nothing else would close them
				abandon(e,peerList,serverList);
				throw e;
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new PeerException("Peer launch interrupted",e);
		}
	}
	/*
	 * Main component panel
	 */
	ServerListPanel serverPanel;
	KeyRingPanel keyRingPanel;
	
	KeyGenPanel keyGenPanel;
	MessageFormatPanel messagePanel;
	JPanel accountsPanel;
	JTabbedPane tabs;

	/** REST server for this network, null if not running */
	private volatile RESTServer restServer;


	/**
	 * Create the application.
	 * @param genesis Genesis key pair
	 * @param peerCount number of peers to initialise in genesis
	 * @throws PeerException If peer startup fails
	 */
	private PeerGUI(DefaultListModel<ConvexLocal> peerList, Integer restPort, List<AWalletEntry> tempKeys) throws PeerException {
		super ("Peer Manager");
		this.peerList=peerList;
		this.tempKeys.addAll(tempKeys);
		own(this::closeNetwork);
		own(this::removeTempKeys);

		try {
			Server first=peerList.firstElement().getLocalServer();
			ConvexLocal convex=peerList.firstElement();
			genesisState=first.getPeer().getGenesisState();
			latestState = StateModel.create(genesisState);

			setLayout(new BorderLayout());
			tabs = new JTabbedPane();
			tabs.setPreferredSize(new Dimension(1000,800));
			this.add(tabs, BorderLayout.CENTER);

			// Each panel joins the tabs as it is made, where closing this GUI finds it
			serverPanel= new ServerListPanel(this);
			tabs.add("Peer Servers", serverPanel);
			accountsPanel = new AccountsPanel(convex,latestState);
			tabs.add("Accounts", accountsPanel);
			keyRingPanel = new KeyRingPanel();
			tabs.add("Keyring", keyRingPanel);
			keyGenPanel = new KeyGenPanel(this);
			tabs.add("KeyGen", keyGenPanel);
			messagePanel = new MessageFormatPanel();
			tabs.add("Message", messagePanel);
			// tabs.add("Actors", new ActorsPanel(this));
			tabs.add("Torus", new TorusPanel(this));
			tabs.add("About", new AboutPanel(convex));
			tabs.setSelectedComponent(serverPanel);

			// Set up observability
			RESTServer rs=null;
			try {
				rs=RESTServer.create(first);
				rs.start(restPort);
				restServer=rs;
			} catch (Exception t) {
				// The network runs without one, but a server that failed to start still holds its clients
				if (rs!=null) {
					try {
						rs.close();
					} catch (Exception closeFailure) {
						t.addSuppressed(closeFailure);
					}
				}
				log.warn("Unable to start REST Server: ",t);
			}

			own(new PeerStateUpdates(first, this::showConsensus));
		} catch (Throwable e) {
			// The caller never gets this GUI to close, so release what it has set up, the network included
			if (EventQueue.isDispatchThread()) {
				closeGUI();
			} else {
				close();
			}
			throw e;
		}
	}

	/** Shows the latest consensus state of the primary peer. Runs on the EDT. */
	private void showConsensus() {
		Server server=getPrimaryServer();
		if (server!=null) latestState.setValue(server.getPeer().getConsensusState());
	}


	public DefaultListModel<ConvexLocal> getPeerList() {
		return peerList;
	}

	public void switchPanel(String title) {
		int n = tabs.getTabCount();
		for (int i = 0; i < n; i++) {
			if (tabs.getTitleAt(i).contentEquals(title)) {
				tabs.setSelectedIndex(i);
				return;
			}
		}
		log.info("Missing tab: " + title);
	}

	public KeyRingPanel getWalletPanel() {
		return keyRingPanel;
	}

	/**
	 * Builds a connection to the peer network
	 * @param address Address for connection
	 * @param kp Key Pair for connection
	 * @return Convex connection instance
	 * @throws IOException If IO error occurs during connection attempt
	 * @throws TimeoutException If attempt to connect times out
	 * @throws InterruptedException In case of interrupt
	 */
	public Convex makeConnection(Address address,AKeyPair kp) throws IOException, TimeoutException, InterruptedException {
		InetSocketAddress host = getDefaultConvex().getHostAddress();
		return Convex.connect(host,address, kp);
	}

	public State getLatestState() {
		return latestState.getValue();
	}

	public StateModel<State> getStateModel() {
		return latestState;
	}

	public ConvexLocal getDefaultConvex() {
		int n=peerList.size();
		for (int i=0; i<n; i++) {
			ConvexLocal c= peerList.get(i);
			if (c.getLocalServer().isLive()) return c;
		}
		throw new IllegalStateException("No live peers we control!");
	}
	
	public Convex getClientConvex(Address contract) {
		return Convex.connect(getPrimaryServer(),contract,null);
	}

	public Convex connectClient(Address address, AKeyPair keyPair) throws IOException, TimeoutException, InterruptedException {
			return makeConnection(address,keyPair);
	}
	
	/**
	 * @return Port of this network's REST server, or null if it is not running
	 */
	public Integer getRestPort() {
		RESTServer rs=restServer;
		return (rs==null)?null:rs.getPort();
	}

	public Server getRandomServer() {
		Server result=null;
		int n=peerList.getSize();
		int found=0;
		for (int i=0; i<n; i++) {
			ConvexLocal c=peerList.elementAt(i);
			Server s=c.getLocalServer();
			if ((s!=null)&&(s.isLive())) {
				found+=1;
				if (Math.random()*found<=1.0) {
					result=s;
				}
			}
		}
		return result;
	}
	
	public Server getPrimaryServer() {
		int n=peerList.getSize();
		for (int i=0; i<n; i++) {
			ConvexLocal c=peerList.elementAt(i);
			Server s=c.getLocalServer();
			if ((s!=null)&&s.isLive()) {
				return s;
			}
		}
		return null;
	}


	/**
	 * Launches an extra peer, staked from the source peer's controller account.
	 * The launch runs off the EDT; the peer joins the list when it is running.
	 * The peer closes with this Peer Manager, and at once if it fails to join.
	 * @param source Connection to an existing peer
	 * @return Future for the new peer's connection
	 */
	public CompletableFuture<ConvexLocal> launchExtraPeer(ConvexLocal source) {
		return Async.background(()->{
			AKeyPair kp=AKeyPair.generate();
			Server base=source.getLocalServer();

			Address a= source.createAccountSync(kp.getAccountKey());
			long amt=source.getBalance()/10;
			source.transferSync(a, amt);

			addTempKey(tempKeys,HotWalletEntry.create(kp,"Generated peer key"));

			// Set up Peer in base server
			try (ConvexLocal convex=Convex.connect(base, a, kp)) {
				AccountKey key=kp.getAccountKey();
				Result rcr=convex.transactSync("(create-peer "+key+" "+amt/2+")");
				if (rcr.isError()) {
					throw new IllegalStateException("Unable to create peer: "+rcr);
				}

				HashMap<Keyword, Object> config=new HashMap<>();
				config.put(Keywords.KEYPAIR, kp);
				config.put(Keywords.CONTROLLER, a);
				config.put(Keywords.SOURCE, convex);
				Server server=API.launchPeer(config);
				// Owned from launch: listed only later, so the list cannot be what closes it
				own(server);
				try {
					server.getCVMExecutor().setPeer(server.syncPeer(kp,convex));
					server.getConnectionManager().connectToPeer(base.getHostAddress());
					server.setHostname("localhost:"+server.getPort());
					base.getConnectionManager().connectToPeer(server.getHostAddress());
					return Convex.connect(server, a, kp);
				} catch (Throwable e) {
					disown(server);
					try {
						server.close();
					} catch (Throwable closeFailure) {
						e.addSuppressed(closeFailure);
					}
					throw e;
				}
			}
		}).thenApplyAsync(convex->{
			peerList.addElement(convex);
			return convex;
		}, Async.EDT);
	}

	/**
	 * Shuts down the local network this Peer Manager runs: the REST server and
	 * every peer. Released when the GUI closes.
	 */
	private void closeNetwork() {
		// A failure closing the REST server or one peer still leaves every peer to close
		Cleanup cleanup=new Cleanup();
		RESTServer rs=restServer;
		if (rs!=null) {
			restServer=null;
			cleanup.run(rs::close);
		}
		DefaultListModel<ConvexLocal> peerList = getPeerList();
		int n = peerList.getSize();
		for (int i = 0; i < n; i++) {
			Convex p = peerList.getElementAt(i);
			cleanup.run(() -> {
				try {
					p.getLocalServer().close();
				} catch (Exception e) {
					log.warn("Error closing peer",e);
				} finally {
					p.close();
				}
			});
		}
		cleanup.finish();
	}

	/**
	 * Removes the temporary keys this Peer Manager added to the key ring. Keys
	 * that were already present are left alone. Released when the GUI closes.
	 */
	private void removeTempKeys() {
		removeKeys(tempKeys);
	}

	public void addPeer(ConvexLocal cvl) {
		peerList.addElement(cvl);

	}

}
