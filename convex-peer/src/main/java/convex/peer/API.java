package convex.peer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.cvm.Migrations;
import convex.core.cvm.State;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Lists;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.core.init.Init;
import convex.core.lang.RT;
import convex.core.store.AStore;
import convex.core.util.Cleanup;


/**
 * Class providing a simple API to operate a peer protocol Server.
 *
 * Suitable for library usage, e.g. if a user application wants to
 * instantiate a local network peer.
 *
 * "If you don't believe it or don't get it , I don't have time to convince you"
 * - Satoshi Nakamoto
 */
public class API {

	protected static final Logger log = LoggerFactory.getLogger(API.class.getName());

	/**
	 * <p>Launches a Peer Server with a supplied configuration.</p>
	 *
	 * <p>Config keys are:</p>
	 *
	 * <ul>
	 * <li>:keypair (required, AKeyPair) - AKeyPair instance.
	 * <li>:port (optional, Integer) - Use {@link Config#NO_LISTENER} to disable inbound
	 * listeners, zero for an ephemeral port, or omit to try the default port first.
	 * Outbound connections and bootstrap sources are independent.
	 * <li>:tls-port (optional, Integer) - Additional TLS listener port; absent disables TLS, zero allocates a port.
	 * <li>:tls-context (optional, SSLContext) - TLS listener identity; defaults to the JVM's configured key and trust stores.
	 * <li>:store (optional, AStore or String filename) - A supplied AStore remains caller-owned;
	 * stores opened from a filename or created by default are owned by the returned Server.
	 * <li>:keystore (optional, Keystore or string filename) - Keystore instance. Read only, used for key lookup if necessary.
	 * <li>:storepass (optional, string) - Integrity password for keystore. If omitted, no integrity check is performed
	 * <li>:source (optional, String, URI or Socket Address) - Endpoint for Peer to replicate initial State/Belief from.
	 * <li>:state (optional, State) - Genesis state. Defaults to a fresh genesis state for the Peer if neither :source nor :state is specified
	 * <li>:restore (optional, Boolean) - Boolean Flag to restore from existing store. Default to true
	 * <li>:backup-file (optional) - CAD3 peer backup or Etch snapshot to restore from into :store.
	 * Usually set by {@link Server#fromBackupFile(AKeyPair, java.nio.file.Path, Map)}.
	 * <li>:peer-data (optional, AMap) - Peer data to restore from, as produced by {@code Peer.toData()}.
	 * <li>:require-restore (optional, Boolean) - Fail launch unless :store already holds this peer's data. Defaults to false.
	 * <li>:persist (optional, Boolean) - Boolean flag to determine if peer state should be persisted in store at server close. Default true.
	 * <li>:url (optional, String) - public URL for server. If provided, peer will set its public on-chain address based on this.
	 * <li>:auto-manage (optional Boolean) - set to true for peer to auto-manage own account. Defaults to true.
	 * <li>:bind-address (optional String) - Local IP literal for both TCP and TLS. Defaults to all interfaces.
	 * </ul>
	 *
	 * @param peerConfig Configuration map for the new Peer
     *
	 * @return New peer Server instance
	 * @throws InterruptedException in case of interrupt
	 * @throws ConfigException if configuration is invalid
	 */
	public static Server launchPeer(Map<Keyword, Object> peerConfig) throws LaunchException, InterruptedException, ConfigException {
		// clone the config, we don't want to change the input. Can use getConfig() on Server to see final result.
		HashMap<Keyword,Object> config=new HashMap<>(peerConfig);
	
		// These are sanity checks before we have a store
		Config.ensureFlags(config);
		Config.checkKeyStore(config);
		Config.ensurePeerKey(config);
		
		Object storeConfig=config.get(Keywords.STORE);
		boolean ownsStore=Server.isStoreOwned(storeConfig);
		boolean deleteStoreOnClose=Server.isTemporaryStore(storeConfig);

		// Configure the store
		Config.ensureStore(config);

		Config.ensureGenesisState(config);

		Server server = Server.create(config,ownsStore,deleteStoreOnClose);
		server.launch();
		return server;
	}
	
	/**
	 * Launches a peer with a default configuration. Mainly for testing.
	 * @return Newly launched Server instance
	 * @throws InterruptedException in case of interrupt
	 * @throws ConfigException in case of configuration error
	 * @throws LaunchException if launch failed for some reason
	 */
	public static Server launchPeer() throws InterruptedException, ConfigException, LaunchException {
		AKeyPair kp=AKeyPair.generate();
		// Fresh test network: latest protocol version (see Config.applyGenesisProtocol)
		State genesis=Migrations.applyAll(Init.createState(Lists.of(kp.getAccountKey())));
		HashMap<Keyword, Object> config=new HashMap<>();
		config.put(Keywords.KEYPAIR, kp);
		config.put(Keywords.STATE, genesis);
		config.put(Keywords.FAUCET, true);
		return launchPeer(config);
	}

	/**
	 * Launch a local set of peers. Intended mainly for testing / development.
	 *
	 * The Peers will have a unique genesis State, i.e. an independent network
	 *
	 * @param keyPairs List of keypairs for peers
	 * @param genesisState genesis state for local network
	 *
	 * @return List of Servers launched
	 * @throws InterruptedException in case of interrupt
	 * @throws ConfigException in case of configuration error
	 * @throws LaunchException if launch failed for some reason
	 *
	 */
	public static List<Server> launchLocalPeers(List<AKeyPair> keyPairs, State genesisState) throws InterruptedException, ConfigException, LaunchException {
		return launchLocalPeers(keyPairs, genesisState, null);
	}
	/**
	 * Launch a local set of peers. Intended mainly for testing / development.
	 *
	 * The Peers will have a unique genesis State, i.e. an independent network
	 *
	 * @param keyPairs List of keypairs for peers
	 * @param genesisState Genesis state for local network
	 * @param peerPorts Array of ports to use for each peer, if == null then randomly assign port numbers
	 *
	 * @return List of Servers launched
	 * @throws InterruptedException in case of interrupt
	 * @throws ConfigException in case of configuration error
	 * @throws LaunchException if launch failed for some reason
	 *
	 */
	public static List<Server> launchLocalPeers(List<AKeyPair> keyPairs, State genesisState, int peerPorts[]) throws InterruptedException, ConfigException, LaunchException {
		int count=keyPairs.size();
		if (count==0) throw new IllegalArgumentException("At least one peer key pair is required");

		List<Server> serverList = new ArrayList<Server>();

		Map<Keyword, Object> config = new HashMap<>();

		// Peer should get a new allocated port
		config.put(Keywords.PORT, null);

		// Peer should have an enabled faucet for local use
		config.put(Keywords.FAUCET, true);

		// Peers should all have the same genesis state
		config.put(Keywords.STATE, genesisState);
		
		// Automatically manage Peer connections
		config.put(Keywords.AUTO_MANAGE, true);

		try {
			for (int i = 0; i < count; i++) {
				AKeyPair keyPair = keyPairs.get(i);
				config.put(Keywords.KEYPAIR, keyPair);
				if (peerPorts != null) {
					if	(peerPorts.length>i) {
						config.put(Keywords.PORT, peerPorts[i]);
					} else {
						// default to zero (random port)
						config.put(Keywords.PORT, 0);
					}
				}
				Server server = API.launchPeer(config);
				serverList.add(server);
			}

			Server genesisServer = serverList.get(0);

		// go through 1..count-1 peers and join them all to the genesis Peer
		// do this twice to allow for all of the peers to get all of the address in the group of peers

			genesisServer.setHostname("localhost:"+genesisServer.getPort());

			try {
				for (int i = 1; i < count; i++) {
					Server server=serverList.get(i);

				// Join each additional Server to the Peer #0
					ConnectionManager cm=server.getConnectionManager();
					cm.connectToPeer(genesisServer.getHostAddress()).join();

				// Join server #0 to this server
					genesisServer.getConnectionManager().connectToPeer(server.getHostAddress()).join();
					server.setHostname("localhost:"+server.getPort());
				}
			} catch (Exception e) {
				throw new LaunchException("Error setting up peer connections",e);
			}

			return serverList;
		} catch (Throwable e) {
			// Every launched peer is closed; the launch failure stays primary
			Cleanup cleanup=new Cleanup();
			for (int i=serverList.size()-1; i>=0; i--) cleanup.run(serverList.get(i)::close);
			try {
				cleanup.finish();
			} catch (Throwable closeFailure) {
				e.addSuppressed(closeFailure);
			}
			throw e;
		}
	}

	/**
	 * Gets the list of peers registered in the given Etch Store
	 * @param store Store from which to read peers
	 * @return A new ArrayList of keys, or null if peer list not present
	 * @throws IOException in case of IO error reading peers from store
	 */
	public static ArrayList<AccountKey> listPeers(AStore store) throws IOException {
		AMap<ACell,ACell> data=store.getRootData();
		ArrayList<AccountKey> results=new ArrayList<>();
		if (data==null) return results;
		
		long n=data.count();
		for (int i=0; i<n; i++) {
			ACell k=data.entryAt(i).getKey();
			AccountKey ak = RT.ensureAccountKey(k);
			if (ak!=null) results.add(ak);
		}
		
		return results;
	}
	
	public static final AVector<Keyword> STATUS_KEYS=Vectors.create(
		Keywords.BELIEF,
		Keywords.STATES,
		Keywords.GENESIS,
		Keywords.PEER,
		Keywords.STATE,
		Keywords.CONSENSUS_POINT,
		Keywords.PROPOSAL_POINT,
		Keywords.BLOCK_POINT,
		Keywords.CONSENSUS,
		Keywords.STATE_POSITION,
		Keywords.SUPPORTED_PROTOCOL_VERSION);

	/**
	 * Converts a status map or value vector to a status map
	 * @param statusValue
	 * @return Map containing status values
	 */
	@SuppressWarnings("unchecked")
	public static AMap<Keyword, ACell> ensureStatusMap(ACell statusValue) {
		AMap<Keyword, ACell> result=RT.ensureHashMap(statusValue);
		if (result!=null) return result;
		
		if (statusValue instanceof AVector) {
			result=Maps.zipMap(API.STATUS_KEYS, (AVector<ACell>)statusValue);
		}
		return result;
	}
	

}
