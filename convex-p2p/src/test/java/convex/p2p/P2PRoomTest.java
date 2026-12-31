package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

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
import convex.social.Rooms;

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
				var subscriptions=new Rooms(new Root<>());
				var subscription=subscriptions.join(rule.genesis());
				subscription.setWriter(alice.getAccountKey(),true);
				var delivery=new P2PRooms(leaf,subscriptions);
				assertFalse(delivery.pull(subscription.roomID(),peer,Keywords.APP,APP).get(5,TimeUnit.SECONDS));
				subscription.setSource(hostKey.getAccountKey(),true);
				assertTrue(delivery.pull(subscription.roomID(),peer,Keywords.APP,APP).get(5,TimeUnit.SECONDS));
				assertEquals(left.get(question),subscription.room().get(question));
				assertTrue(subscription.room().metadata().isEmpty());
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

	@Test void managedPointMessagesRouteOnlyToJoinedRooms() throws Exception {
		var origin=new Rooms(new Root<>());
		var venue=Strings.create("did:convex:42");
		var binding=new AtomicReference<DIDKeyAuthorizer>((did,key) -> venue.equals(did) && hostKey.getAccountKey().equals(key));
		var receiver=new Rooms(new Root<>()).withAuthorities(binding::get);
		var source=origin.join(rule.genesis());
		source.setWriter(alice.getAccountKey(),true);
		var destination=receiver.join(rule.genesis());
		var unrelated=receiver.create(agent,"Research");
		var id=source.roomID();
		var peer=hostKey.getAccountKey();
		var recipient=leafKey.getAccountKey();
		var group=P2PRooms.groupPolicy(destination);
		assertFalse(group.allowsPush(null));
		assertFalse(group.allowsRead(peer));
		assertFalse(group.allowsUpdates(peer));
		destination.setWriter(alice.getAccountKey(),true);
		source.room().updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Host label")));
		var first=source.room().post(alice,"hello");
		try (var a=new MemoryStore(); var b=new MemoryStore()) {
			var host=P2PNode.create(a,NodeConfig.localNetwork(),hostKey,P2PLattice.ROOT).serveAllInbound();
			var leaf=P2PNode.create(b,NodeConfig.port(-1),leafKey,P2PLattice.ROOT);
			try (var ah=host.getNodeServer().getHost(); var bh=leaf.getNodeServer().getHost(); host; leaf) {
				var sender=new P2PRooms(host,origin);
				var inbox=new P2PRooms(leaf,receiver);
				var queue=new LinkedBlockingQueue<P2PNode.ReceivedMessage>();
				leaf.setMessageHandler(queue::offer);
				host.launch();
				leaf.launch();
				leaf.connect(peer,host.getHostAddress()).get(5,TimeUnit.SECONDS);
				host.whenInboundConnectionUpgraded(recipient).get(5,TimeUnit.SECONDS);
				assertFalse(sender.sendPage(id,recipient,null,10));
				source.setShare(recipient,true);
				assertTrue(sender.sendPage(id,recipient,null,10));
				var page=queue.poll(5,TimeUnit.SECONDS);
				assertNotNull(page);
				assertFalse(inbox.receive(page));
				destination.setSource(venue,true);
				assertTrue(group.shouldAuthenticate(peer));
				assertTrue(group.allowsPush(peer));
				assertFalse(group.allowsRead(peer));
				assertFalse(inbox.receive(new P2PNode.ReceivedMessage(page.id(),peer,recipient,page.value(),false)));
				assertFalse(inbox.receive(new P2PNode.ReceivedMessage(page.id(),peer,peer,page.value(),true)));
				source.room().post(alice,"newer");
				assertTrue(sender.sendPost(id,recipient,first));
				assertTrue(inbox.receive(queue.poll(5,TimeUnit.SECONDS)));
				assertNotNull(destination.room().get(first));
				assertTrue(inbox.receive(page));
				assertTrue(inbox.receive(page));
				assertEquals(source.room().get(first),destination.room().get(first));
				var repost=source.room().repost(alice,first);
				assertTrue(sender.sendPost(id,recipient,repost));
				assertTrue(inbox.receive(queue.poll(5,TimeUnit.SECONDS)));
				assertEquals(source.room().envelope(repost),destination.room().envelope(repost));
				assertEquals(2,destination.room().events().count());
				assertEquals(1,destination.room().count());
				assertTrue(destination.room().metadata().isEmpty());
				assertEquals(0,unrelated.room().count());
				assertTrue(sender.sendMetadata(id,recipient));
				var metadata=queue.poll(5,TimeUnit.SECONDS);
				assertFalse(inbox.receive(metadata));
				assertFalse(inbox.adoptMetadata(metadata));
				destination.followSource(peer,DIDKeyAuthorizer.CONVEX);
				assertTrue(inbox.adoptMetadata(metadata));
				assertEquals(source.room().name(),destination.room().name());
				destination.setShare(venue,true);
				assertTrue(group.allowsRead(peer));
				assertTrue(group.allowsUpdates(peer));
				var rotated=agent.getAccountKey();
				binding.set((did,key) -> venue.equals(did) && rotated.equals(key));
				assertFalse(inbox.receive(page));
				assertFalse(group.allowsPush(peer));
				assertFalse(group.allowsRead(peer));
				assertFalse(group.allowsUpdates(peer));
				assertTrue(group.allowsPush(rotated));
				assertTrue(group.allowsRead(rotated));
				assertTrue(group.allowsUpdates(rotated));
				destination.setSource(venue,false);
				assertFalse(group.allowsPush(rotated));
				assertTrue(receiver.leave(id));
				assertFalse(group.allowsRead(rotated));
				assertFalse(inbox.receive(page));
				assertNull(receiver.get(id));
				assertNull(ah.value().get(Keywords.APP));
				assertNull(bh.value().get(Keywords.APP));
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
				left.mergeAt(toHost.get(5,TimeUnit.SECONDS),RoomLattice.EVENTS);
				right.mergeAt(toLeaf.get(5,TimeUnit.SECONDS),RoomLattice.EVENTS);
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
