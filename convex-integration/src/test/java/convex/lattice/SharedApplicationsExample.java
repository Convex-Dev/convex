package convex.lattice;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import convex.api.Convex;
import convex.api.ConvexRemote;
import convex.auth.did.DIDKeyAuthorizer;
import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.util.Shutdown;
import convex.dlfs.DLFSApplication;
import convex.etch.EtchStore;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.LazyCursor;
import convex.lattice.fs.DLFSLattice;
import convex.node.LatticeNode;
import convex.node.LatticePropagator;
import convex.node.NodeConfig;
import convex.p2p.P2PApplication;
import convex.p2p.P2PLattice;
import convex.p2p.P2PUser;
import convex.social.PublicFeed;
import convex.social.SignedSocialEvent;
import convex.social.Social;

/**
 * Two domain applications on one host: a social feed and a file store, sharing P2P infrastructure.
 *
 * <p>Each application registers its domain component, stages its own region and publishes
 * when it chooses. Both use shared live P2P infrastructure. Incoming values go to the registered
 * components, which merge the regions they understand. A node wraps the host with
 * replication so that other nodes can pull the root.</p>
 *
 * <p>Run {@link #main} to watch the story unfold; {@link SharedApplicationsTest}
 * asserts each part of it.</p>
 */
public final class SharedApplicationsExample {
	private SharedApplicationsExample() {}

	/** Alice posts and Bob keeps files. Both have a session on every node. */
	public static final AKeyPair ALICE=AKeyPair.createSeeded(7301);
	public static final AKeyPair BOB=AKeyPair.createSeeded(7302);

	/** A node record for the P2P region. */
	static AHashMap<Keyword,ACell> nodeInfo(String name,long time) {
		return P2PLattice.createNodeInfo(Vectors.empty(),
			Strings.create(name),Strings.create("example"),null,time);
	}

	/** Social feeds, staged at {@code :social}. */
	public static final class SocialApp extends AKeyedRegions {
		/** A relay of the region as the host holds it */
		private final Social published;

		SocialApp(LatticeHost<Index<Keyword,ACell>> host,AKeyPair user,Supplier<CVMLong> clock) {
			super(host.cursor());
			published=Social.connect(LazyCursor.create(host.cursor(),Social.KEY_SOCIAL));
			// The region is the host index's entry, created by its first publication. This
			// application makes it over a fork, so its sync publishes it.
			createRegion(Social.KEY_SOCIAL,(AForkableCursor<AHashMap<ACell,Index<Keyword,ACell>>> region) ->
				Social.connect(region,DIDKeyAuthorizer.CONVEX,(owner,value) -> user.signData(value),clock).fork());
		}

		/** A user's feed in the staged region; edits stay private until {@link #sync()}. */
		public PublicFeed feed(AKeyPair user) {
			Social social=registered(Social.KEY_SOCIAL);
			return social.user(user.getAccountKey()).feed();
		}

		/** The same user's feed as the host currently holds it. */
		public PublicFeed publishedFeed(AKeyPair user) {
			return published.user(user.getAccountKey()).feed();
		}
	}

	/**
	 * A node running both applications over one store and replicating with peers.
	 * The caller owns the store, so it can be reopened later; the node owns the rest.
	 */
	public static final class Node implements AutoCloseable {
		public final LatticeHost<Index<Keyword,ACell>> host;
		public final SocialApp social;
		public final DLFSApplication files;
		/** The P2P regions, which both applications use live */
		private final P2PApplication infrastructure;
		private final LatticeNode<Index<Keyword,ACell>> network;
		private final LatticePropagator propagation;

		/**
		 * Opens a node over a store, restoring whatever the store retained. Writes on
		 * this node carry {@code time} as their logical timestamp, which keeps the story
		 * deterministic; a real deployment uses the clock.
		 */
		public static Node open(EtchStore store,AKeyPair nodeKey,long time) throws Exception {
			return open(store,nodeKey,() -> CVMLong.create(time));
		}

		/** Opens a node whose writes take their timestamps from a clock. */
		public static Node open(EtchStore store,AKeyPair nodeKey,Supplier<CVMLong> clock) throws Exception {
			return new Node(store,nodeKey,clock);
		}

		private Node(EtchStore store,AKeyPair nodeKey,Supplier<CVMLong> clock) throws Exception {
			host=LatticeHost.open(store);
			// Infrastructure is registered once; both domain applications use its live state.
			infrastructure=host.addApplication(P2PApplication.connect(P2PLattice.ROOT,host));
			social=host.addApplication(new SocialApp(host,ALICE,clock));
			// A fork of the files application is its own publication boundary: incoming files
			// reach its working copy, and only its sync publishes Bob's edits.
			files=host.addApplication(new DLFSApplication(host,BOB::signData,clock,
				DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW).fork());

			var config=NodeConfig.localNetwork();
			// Replication knows no lattice: it serves whatever the host publishes, from the host's store.
			network=new LatticeNode<>(host,config);
			// Groups inherit this primary identity; domain users keep their own signers.
			network.setIdentity(DID.forKey(nodeKey.getAccountKey()),nodeKey);
			propagation=network.createPropagator();
			network.serveAllInbound(propagation).launch();
		}

		/** A user's P2P area, signed with that user's key. */
		public P2PUser p2p(AKeyPair user) {
			return infrastructure.p2p(user.getAccountKey(),(owner,value) -> user.signData(value));
		}

		/** The root value this node's host currently holds. */
		public Index<Keyword,ACell> root() {
			return host.cursor().get();
		}

		/** Publishes both applications into the host, persists the root and serves it to peers. */
		public void publish() throws Exception {
			social.sync();
			files.sync();
			host.sync();
			awaitServed();
		}

		/** Pulls the peer's served root; the host hands it to both applications. */
		public void pullFrom(Node peer) throws Exception {
			try (Convex connection=ConvexRemote.connect(peer.network.getHostAddress())) {
				propagation.addPeer(peer.propagation.getTransportKey(),connection).get(10,TimeUnit.SECONDS);
				network.getServer().pull(propagation,connection).get(10,TimeUnit.SECONDS);
			}
		}

		/** Makes the published root durable. */
		public void flush() throws IOException {
			host.flush();
		}

		private void awaitServed() throws Exception {
			propagation.whenAnnounced(host.cursor().get()::equals).get(10,TimeUnit.SECONDS);
		}

		/**
		 * Saves what the host holds, then closes the network, which sends that save to
		 * peers, and the host. Pending edits stay private: each application publishes
		 * only when its owner chooses.
		 */
		@Override public void close() throws Exception {
			try (host; network) {
				host.checkpoint();
			}
		}
	}

	/** Alice posts and Bob files on one node; a second node pulls and reconciles its own pending edits. */
	public static void main(String... args) throws Exception {
		try {
			run(System.out);
		} finally {
			// Only the executable owns process-wide services such as Netty's shared acceptor.
			Shutdown.shutdownNow();
		}
	}

	/** The story behind {@link #main}, writing each step to {@code out}. */
	static void run(PrintStream out) throws Exception {
		try (var sourceStore=EtchStore.createTemp("shared-apps-source");
				var targetStore=EtchStore.createTemp("shared-apps-target");
				var source=Node.open(sourceStore,AKeyPair.generate(),100);
				var target=Node.open(targetStore,AKeyPair.generate(),200)) {
			Blob post=source.social.feed(ALICE).post("Hello from Alice");
			Files.writeString(source.files.drives(BOB.getAccountKey()).createDrive("home")
				.fileSystem().getPath("/hello.txt"),"Hello from Bob");
			source.p2p(ALICE).node().setNodeInfo(nodeInfo("alice's node",100));
			out.println("Before publish the source host holds only the live P2P region: "+source.root().keySet());
			source.publish();
			out.println("After publish it holds: "+source.root().keySet());

			// Keep selection edits in a local draft while receiving complete declarations.
			var selection=target.social.feed(ALICE).events().fork();
			Blob pending=selection.include(SignedSocialEvent.post(ALICE,200,"Pending on the target").value());
			target.pullFrom(source);
			selection.sync();
			out.println("Target has Alice's post: "+(target.social.feed(ALICE).getPost(post)!=null));
			out.println("Target's pending post is still private: "+(target.social.publishedFeed(ALICE).getPost(pending)==null));
			out.println("Target has Bob's file: "+Files.readString(target.files.drives(BOB.getAccountKey())
				.drive("home").fileSystem().getPath("/hello.txt")));

			target.publish();
			out.println("After the target publishes, Alice's feed has "
				+target.social.publishedFeed(ALICE).count()+" posts");
		}
	}
}
