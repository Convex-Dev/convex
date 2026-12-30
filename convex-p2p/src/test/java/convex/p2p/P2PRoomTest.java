package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Strings;
import convex.core.store.MemoryStore;
import convex.lattice.Regions;
import convex.lattice.cursor.Root;
import convex.lattice.generic.KeyedLattice;
import convex.node.NodeConfig;
import convex.social.Room;
import convex.social.RoomLattice;

/** Two application choices for the same room, neither requiring social follows. */
class P2PRoomTest {
	private static final Keyword APP=Keyword.intern("room-example");
	private final AKeyPair alice=AKeyPair.generate();
	private final AKeyPair agent=AKeyPair.generate();
	private final AKeyPair hostKey=AKeyPair.generate();
	private final AKeyPair leafKey=AKeyPair.generate();
	private final RoomLattice rule=new RoomLattice(RoomLattice.createGenesis(alice,"Research",null,
		DID.forKey(hostKey.getAccountKey())),(actor,key) ->
		(key.equals(alice.getAccountKey()) || key.equals(agent.getAccountKey()))
			&& DIDKeyAuthorizer.CONVEX.safeAuthorises(actor,key));

	private Room publicRoom(P2PNode node) {
		var apps=new Regions(node.getCursor()).<Index<Keyword,ACell>,Regions>view(Keywords.APP,Regions::new);
		return apps.<AHashMap<Keyword,ACell>,Room>view(APP,cursor -> new Room(cursor,rule));
	}

	@Test void lateJoinAndLiveReplyOverPropagationGroup() throws Exception {
		var root=P2PLattice.ROOT.addLattice(Keywords.APP,KeyedLattice.create(APP,rule));
		try (var a=new MemoryStore(); var b=new MemoryStore()) {
			var host=P2PNode.create(a,NodeConfig.localNetwork(),hostKey,root).serveAllInbound();
			var leaf=P2PNode.create(b,NodeConfig.port(-1),leafKey,root);
			try (var ah=host.getNodeServer().getHost(); var bh=leaf.getNodeServer().getHost(); host; leaf) {
				Room left=publicRoom(host);
				Room right=publicRoom(leaf);
				left.updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Host label")));
				var question=left.post(alice,"status?");
				host.launch();
				leaf.launch();
				var peer=leaf.connect(hostKey.getAccountKey(),host.getHostAddress()).get(5,TimeUnit.SECONDS);
				leaf.getNodeServer().pullPath(leaf.propagationGroup(),peer,Keywords.APP,APP)
					.get(5,TimeUnit.SECONDS);
				assertEquals(left.get(question),right.get(question));
				assertEquals(Strings.create("Research"),right.name());
				assertEquals(DID.forKey(alice.getAccountKey()),right.creatorDID());
				assertEquals(DID.forKey(hostKey.getAccountKey()),right.sourceDID());
				assertTrue(right.metadata().isEmpty());
				var received=new CompletableFuture<Room.Post>();
				try (var watch=left.getWatcher().watch((before,after) -> after.visitNewPosts(before,received::complete))) {
					var reply=right.post(DID.forKey(agent.getAccountKey()),agent::signData,"done",question);
					bh.sync();
					assertEquals(right.get(reply),received.get(5,TimeUnit.SECONDS));
					assertEquals(left.entriesBefore(null,2),right.entriesBefore(null,2));
					assertEquals(Strings.create("Host label"),left.name());
				}
			}
		}
	}

	@Test void applicationExchangesPagesOutsideTheServedRoot() throws Exception {
		try (var a=new MemoryStore(); var b=new MemoryStore()) {
			var host=P2PNode.create(a,NodeConfig.localNetwork(),hostKey,P2PLattice.ROOT).serveAllInbound();
			var leaf=P2PNode.create(b,NodeConfig.port(-1),leafKey,P2PLattice.ROOT);
			try (var ah=host.getNodeServer().getHost(); var bh=leaf.getNodeServer().getHost(); host; leaf) {
				Room left=new Room(new Root<>(),rule,() -> 20);
				Room right=new Room(new Root<>(),rule,() -> 10);
				var first=left.post(alice,"a".repeat(9000));
				var second=right.post(agent,"working offline");
				var toHost=new CompletableFuture<ACell>();
				var toLeaf=new CompletableFuture<ACell>();
				host.setMessageHandler(message -> {
					if (message.encrypted() && leafKey.getAccountKey().equals(message.sender())) toHost.complete(message.value());
				});
				leaf.setMessageHandler(message -> {
					if (message.encrypted() && hostKey.getAccountKey().equals(message.sender())) toLeaf.complete(message.value());
				});
				host.launch();
				leaf.launch();
				leaf.connect(hostKey.getAccountKey(),host.getHostAddress()).get(5,TimeUnit.SECONDS);
				host.whenInboundConnectionUpgraded(leafKey.getAccountKey()).get(5,TimeUnit.SECONDS);
				assertTrue(host.sendPrivateMessage(leafKey.getAccountKey(),left.entriesBefore(null,1)));
				assertTrue(leaf.sendPrivateMessage(hostKey.getAccountKey(),right.entriesBefore(null,1)));
				left.mergeAt(toHost.get(5,TimeUnit.SECONDS),RoomLattice.POSTS);
				right.mergeAt(toLeaf.get(5,TimeUnit.SECONDS),RoomLattice.POSTS);
				assertEquals(2,left.count());
				assertEquals(left.value(),right.value());
				assertEquals(second,left.entriesBefore(null,2).entryAt(0).getKey());
				assertEquals(first,right.history(null,1).getFirst().id());
				assertEquals(alice.getAccountKey(),right.get(first).signer());
				assertEquals(agent.getAccountKey(),left.get(second).signer());
				assertNull(ah.value().get(Keywords.APP));
				assertNull(bh.value().get(Keywords.APP));
			}
		}
	}
}
