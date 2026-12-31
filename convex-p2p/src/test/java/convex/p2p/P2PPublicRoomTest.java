package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.core.store.MemoryStore;
import convex.etch.EtchStore;
import convex.node.NodeConfig;

/** Public rooms and the people in them, shared by nodes that want them. */
class P2PPublicRoomTest {
	private final AKeyPair alice=AKeyPair.generate();
	private final AKeyPair bob=AKeyPair.generate();
	private final AKeyPair aliceNode=AKeyPair.generate();
	private final AKeyPair bobNode=AKeyPair.generate();
	private final AKeyPair hubKey=AKeyPair.generate();

	/** Completes once a change to a node's root makes the condition true. */
	private static CompletableFuture<Void> when(P2PNode node,BooleanSupplier condition) {
		var done=new CompletableFuture<Void>();
		var watch=node.getCursor().watch((before,after) -> { if (condition.getAsBoolean()) done.complete(null); });
		if (condition.getAsBoolean()) done.complete(null);
		return done.whenComplete((ignored,error) -> watch.close());
	}

	private static void await(CompletableFuture<?> future) throws Exception { future.get(10,TimeUnit.SECONDS); }

	private static P2PNode leaf(MemoryStore store,AKeyPair key) {
		return P2PNode.create(store,NodeConfig.create(Maps.of(
			NodeConfig.PORT,CVMLong.create(-1),NodeConfig.ALLOW_PRIVATE_URL,CVMBool.TRUE)),key);
	}

	/** Two outbound-only members meet through a hub that carries the room, each knowing only its ID. */
	@Test void membersMeetThroughAHubThatCarriesTheRoom() throws Exception {
		try (var hs=new MemoryStore(); var as=new MemoryStore(); var bs=new MemoryStore()) {
			var hub=P2PNode.create(hs,NodeConfig.localNetwork(),hubKey).serveAllInbound();
			var a=leaf(as,aliceNode);
			var b=leaf(bs,bobNode);
			try (var hh=hub.getNodeServer().getHost(); var ah=a.getNodeServer().getHost();
					var bh=b.getNodeServer().getHost(); hub; a; b) {
				hub.launch();
				a.launch();
				b.launch();
				a.social(alice).user(alice.getAccountKey()).profile().setName("Alice");
				var room=a.createRoom(alice,"Gardening");
				Blob id=room.roomID();
				hub.joinRoom(id);
				await(a.connect(hubKey.getAccountKey(),hub.getHostAddress()));
				await(hub.whenInboundConnectionUpgraded(aliceNode.getAccountKey()));
				var question=room.post(alice,"Which roses?");
				ah.sync();
				await(when(hub,() -> hub.rooms().room(id)!=null && hub.rooms().room(id).get(question)!=null));

				// Bob is already connected when he joins, so joining itself fetches the room and its people
				await(b.connect(hubKey.getAccountKey(),hub.getHostAddress()));
				await(hub.whenInboundConnectionUpgraded(bobNode.getAccountKey()));
				assertNull(b.rooms().room(id));
				assertTrue(b.joinRoom(id));
				await(when(b,() -> b.rooms().room(id)!=null && b.rooms().room(id).get(question)!=null));
				assertEquals(Strings.create("Gardening"),b.rooms().room(id).name());
				var social=b.social(bob);
				await(when(b,() -> Strings.create("Alice").equals(social.user(alice.getAccountKey()).profile().name())));

				var answer=b.rooms().room(id).post(DID.forKey(bob.getAccountKey()),bob::signData,"Climbing ones",question);
				bh.sync();
				await(when(a,() -> room.get(answer)!=null));
				assertEquals(b.rooms().room(id).get(answer),room.get(answer));
			}
		}
	}

	/** Following someone fetches their public state from peers this node already has. */
	@Test void followingFetchesFromConnectedPeers() throws Exception {
		try (var hs=new MemoryStore(); var bs=new MemoryStore()) {
			var hub=P2PNode.create(hs,NodeConfig.localNetwork(),hubKey).serveAllInbound();
			var b=leaf(bs,bobNode);
			try (var hh=hub.getNodeServer().getHost(); var bh=b.getNodeServer().getHost(); hub; b) {
				var post=hub.social(alice).user(alice.getAccountKey()).feed().post("Hello");
				hub.launch();
				b.launch();
				await(b.connect(hubKey.getAccountKey(),hub.getHostAddress()));
				var social=b.social(bob);
				assertNull(social.user(alice.getAccountKey()).feed().getPost(post));
				social.user(bob.getAccountKey()).follows().follow(alice.getAccountKey());
				await(when(b,() -> social.user(alice.getAccountKey()).feed().getPost(post)!=null));
			}
		}
	}

	@Test void joinedRoomsSurviveRestartAndLeavingDropsTheCopy() throws Exception {
		try (var store=new MemoryStore()) {
			Blob id;
			Blob wanted=P2PNode.roomID("0x"+"01".repeat(22)+"0000");
			var node=leaf(store,aliceNode);
			try (var host=node.getNodeServer().getHost(); node) {
				id=node.createRoom(alice,"Gardening").roomID();
				assertTrue(node.joinRoom(wanted));
				assertFalse(node.joinRoom(wanted));
				host.sync();
			}
			var reopened=leaf(store,aliceNode);
			try (var host=reopened.getNodeServer().getHost(); reopened) {
				assertEquals(List.of(wanted,id),reopened.joinedRooms());
				assertNull(reopened.rooms().room(wanted));
				assertEquals(Strings.create("Gardening"),reopened.rooms().room(id).name());
				assertTrue(reopened.leaveRoom(id));
				assertFalse(reopened.leaveRoom(id));
				assertNull(reopened.rooms().room(id));
				assertEquals(List.of(wanted),reopened.joinedRooms());
			}
		}
	}

	/** A service keeps its rooms between runs, and closing it twice is harmless. */
	@Test void serviceJoinsConfiguredRoomsAndKeepsThem() throws Exception {
		File file;
		try (var store=EtchStore.createTemp("p2p-service")) { file=store.getFile(); }
		Blob wanted=P2PNode.roomID("01".repeat(22)+"0000");
		AMap<AString,ACell> settings=Maps.of(NodeConfig.PORT,CVMLong.create(-1),
			P2PNode.STORE,file.getPath(),P2PNode.KEYPAIR,aliceNode.getSeed().toHexString());
		Blob id;
		try (var service=P2PService.open(settings.assoc(P2PNode.ROOMS,Vectors.of(wanted.toHexString())))) {
			id=service.node().createRoom(alice,"Gardening").roomID();
			service.close();
			service.await();
		}
		try (var service=P2PService.open(settings)) {
			assertEquals(aliceNode.getAccountKey(),service.node().getNodeKey());
			assertEquals(List.of(wanted,id),service.node().joinedRooms());
			assertEquals(Strings.create("Gardening"),service.node().rooms().room(id).name());
		}
		assertThrows(IllegalArgumentException.class,() -> P2PService.open(settings.dissoc(P2PNode.KEYPAIR)));
	}

	/** What a node receives is in its own store, not only in the temporary one it serves others from. */
	@Test void aServiceKeepsWhatItReceived() throws Exception {
		File file;
		try (var store=EtchStore.createTemp("p2p-service")) { file=store.getFile(); }
		AMap<AString,ACell> settings=Maps.of(NodeConfig.PORT,CVMLong.create(-1),
			P2PNode.STORE,file.getPath(),P2PNode.KEYPAIR,aliceNode.getSeed().toHexString());
		Blob id;
		try (var hub=P2PService.open(new MemoryStore(),NodeConfig.localNetwork(),AKeyPair.generate());
				var service=P2PService.open(settings)) {
			id=hub.node().createRoom(alice,"Gardening ".repeat(100)).roomID();
			service.node().joinRoom(id);
			service.node().connect(hub.node().getNodeKey(),hub.node().getHostAddress()).get(10,TimeUnit.SECONDS);
			assertNotNull(service.node().rooms().room(id).name());
		}
		try (var service=P2PService.open(settings)) {
			assertEquals(Strings.create("Gardening ".repeat(100)),service.node().rooms().room(id).name());
		}
	}

	/** One key can speak for several hosted people and agents in a public room. */
	@Test void hostedAuthorsCanPost() throws Exception {
		try (var store=new MemoryStore()) {
			var node=leaf(store,aliceNode);
			try (var host=node.getNodeServer().getHost(); node) {
				var room=node.createRoom(alice,"Gardening");
				var agent=DID.forKey(alice.getAccountKey()).append(":g:scout");
				var post=room.post(agent,alice::signData,"Pruning time",null);
				assertEquals(agent,node.rooms().room(room.roomID()).get(post).actor());
				assertThrows(IllegalArgumentException.class,() -> room.post(agent,bob::signData,"Not me",null));
			}
		}
	}

	@Test void configuredRoomsAreReadAsHexIDs() {
		String id="02".repeat(22)+"0000";
		assertEquals(List.of(),P2PNode.rooms(NodeConfig.create()));
		assertEquals(List.of(Blob.parse(id)),P2PNode.rooms(NodeConfig.create(Maps.of(P2PNode.ROOMS,Vectors.of(id)))));
		for (var bad:new ACell[] {Strings.create(id),Vectors.of("room"),Vectors.of("0x01"),
				Vectors.of("02".repeat(24)),Vectors.of((Object)null)}) {
			assertThrows(IllegalArgumentException.class,() -> P2PNode.rooms(NodeConfig.create(Maps.of(P2PNode.ROOMS,bad))));
		}
		assertThrows(IllegalArgumentException.class,() -> P2PNode.roomID(null));
	}
}
