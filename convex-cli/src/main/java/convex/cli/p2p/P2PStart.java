package convex.cli.p2p;

import java.io.File;
import java.io.IOException;
import java.util.function.Function;

import convex.cli.ACommand;
import convex.cli.CLIError;
import convex.cli.ExitCodes;
import convex.cli.Main;
import convex.cli.mixins.KeyMixin;
import convex.cli.mixins.KeyStoreMixin;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.store.AStore;
import convex.core.util.ConfigUtils;
import convex.core.util.FileUtils;
import convex.etch.EtchStore;
import convex.net.PeerName;
import convex.net.PeerResolver;
import convex.node.NodeConfig;
import convex.p2p.P2PNode;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

/**
 * Starts a public P2P lattice node, joining the network through any seed nodes.
 * Options override the JSON5 configuration that {@code P2PNode} also reads.
 *
 * <p>Usage:
 * <pre>
 * convex p2p start --key 0xabc --etch node.etch --seed 0x1234...@tcp://peer.example.com:18888
 * </pre>
 */
@Command(name="start",
	mixinStandardHelpOptions=true,
	description="Starts a P2P lattice node, joining the network through any seed nodes.")
public class P2PStart extends ACommand {

	@ParentCommand
	private P2P parent;

	@Mixin
	protected KeyStoreMixin storeMixin;

	@Mixin
	protected KeyMixin keyMixin;

	@Option(names={"--config"},
		description="JSON5 node configuration file: port, url, seeds, rooms, maxNodeRecords, store and keypair.")
	private String configFile;

	@Option(names={"--port"},
		description="Listener port. 0 picks a free port; negative accepts no connections.")
	private Integer port;

	@Option(names={"--url"},
		description="Public URL to advertise. Must be reachable from the internet.")
	private String publicUrl;

	@Option(names={"--seed"},
		description="Seed node to join through: tcp://host:port, tls://host:port, host:port, a did:web or a did:key, "
			+"optionally as <key>@<peer> to require that key, e.g. 0x1234...@tcp://peer.example.com:18888. "
			+"A missing port is 18888. Repeatable, and added to the configured seeds.")
	private String[] seeds;

	@Option(names={"--room"},
		description="Public room to join and carry for its members, by room ID in hex. "
			+"Repeatable, and added to the configured rooms.")
	private String[] rooms;

	@Option(names={"--etch"},
		description="Etch store file for persistence; needs a stable key. If omitted, uses a temporary store.")
	private String etchFile;

	@Override
	public Main cli() {
		return parent.cli();
	}

	@Override
	public void execute() throws InterruptedException {
		AMap<AString,ACell> settings=settings();
		AString storeFile=(etchFile!=null && !etchFile.isBlank())
			? Strings.create(etchFile) : RT.ensureString(settings.get(P2PNode.STORE));
		AKeyPair keyPair=resolveKeyPair(settings.get(P2PNode.KEYPAIR));
		if (storeFile!=null && keyPair==null) {
			throw new CLIError(ExitCodes.CONFIG,
				"A persistent store requires a stable key supplied with --key or the configured keypair");
		}
		NodeConfig config=NodeConfig.create(settings.dissoc(P2PNode.STORE).dissoc(P2PNode.KEYPAIR));
		try {
			P2PNode.seeds(config);
			P2PNode.rooms(config);
		} catch (IllegalArgumentException e) {
			throw new CLIError(ExitCodes.CONFIG,e.getMessage(),e);
		}
		if (keyPair==null) {
			keyPair=AKeyPair.generate();
			informWarning("No key specified, generated ephemeral key pair");
		}
		inform("Node key: "+keyPair.getAccountKey().toChecksumHex());

		AStore store=createStore(storeFile);
		try {
			P2PNode.serve(store,config,keyPair,node -> {
				Integer bound=node.getPort();
				informSuccess((bound!=null && bound>=0)
					? "P2P node listening on port "+bound : "P2P node started without a listener");
				cli().notifyStartup();
			});
		} catch (IOException | IllegalArgumentException e) {
			throw new CLIError(ExitCodes.CONFIG,"Failed to launch P2P node: "+e.getMessage(),e);
		}
	}

	/** The configuration file's settings, with options applied over them. */
	AMap<AString,ACell> settings() {
		AMap<AString,ACell> settings=Maps.empty();
		if (configFile!=null) {
			try {
				settings=ConfigUtils.readConfigFile(configFile);
			} catch (IOException e) {
				throw new CLIError(ExitCodes.CONFIG,"Cannot read configuration "+configFile+": "+e.getMessage(),e);
			}
		}
		if (port!=null) settings=settings.assoc(NodeConfig.PORT,CVMLong.create(port));
		if (publicUrl!=null && !publicUrl.isBlank()) settings=settings.assoc(NodeConfig.URL,Strings.create(publicUrl));
		settings=addAll(settings,P2PNode.SEEDS,seeds,P2PStart::seedEntry);
		return addAll(settings,P2PNode.ROOMS,rooms,P2PStart::roomEntry);
	}

	/** Adds a repeatable option's values to the list the configuration holds under a key. */
	private static AMap<AString,ACell> addAll(AMap<AString,ACell> settings,AString key,String[] values,
			Function<String,ACell> entry) {
		if (values==null) return settings;
		ACell configured=settings.get(key);
		AVector<ACell> list=(configured==null)?Vectors.empty():RT.ensureVector(configured);
		if (list==null) throw new CLIError(ExitCodes.CONFIG,key+" in the configuration must be a list");
		for (String value:values) list=list.conj(entry.apply(value));
		return settings.assoc(key,list);
	}

	/** A {@code --room} option as a configured room ID. */
	static AString roomEntry(String room) {
		try {
			return Strings.create(P2PNode.roomID(room).toHexString());
		} catch (IllegalArgumentException e) {
			throw new CLIError(ExitCodes.USAGE,"Invalid --room: "+e.getMessage(),e);
		}
	}

	/** A {@code --seed} option, a peer name as {@code [<key>@]<peer>}, as a configured seed entry. */
	static AMap<AString,ACell> seedEntry(String seed) {
		PeerName name;
		try {
			name=PeerResolver.parse(seed);
		} catch (IllegalArgumentException e) {
			throw new CLIError(ExitCodes.USAGE,"Invalid --seed: "+e.getMessage(),e);
		}
		AMap<AString,ACell> entry=Maps.of(Strings.create("url"),Strings.create(name.uri().toString()));
		return (name.key()==null)?entry:entry.assoc(Strings.create("key"),Strings.create(name.key().toHexString()));
	}

	/** The key from --key, else the configured keypair, else null. */
	private AKeyPair resolveKeyPair(ACell configured) {
		String keySpec=keyMixin.getPublicKey();
		if (keySpec!=null && !keySpec.isBlank()) {
			AKeyPair keyPair=storeMixin.loadKeyFromStore(keySpec,() -> keyMixin.getKeyPassword());
			if (keyPair==null) throw new CLIError(ExitCodes.CONFIG,"Key not found in keystore: "+keySpec);
			return keyPair;
		}
		try {
			return P2PNode.keyPair(configured);
		} catch (IllegalArgumentException e) {
			throw new CLIError(ExitCodes.CONFIG,e.getMessage(),e);
		}
	}

	private static AStore createStore(AString storeFile) {
		try {
			if (storeFile==null) return EtchStore.createTemp("convex-p2p");
			File file=FileUtils.getFile(storeFile.toString());
			return EtchStore.create(file);
		} catch (IOException e) {
			throw new CLIError(ExitCodes.CONFIG,"Failed to open Etch store: "+storeFile,e);
		}
	}
}
