package convex.node;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.api.ConvexRemote;
import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.ASet;
import convex.core.data.Blobs;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.prim.CVMLong;
import convex.core.message.AConnection;
import convex.core.message.Message;
import convex.core.store.MemoryStore;
import convex.lattice.LatticeComponent;
import convex.lattice.LatticeHost;
import convex.lattice.generic.SetLattice;

/**
 * Service shutdown: sync drafts and checkpoint the host, then close in reverse of
 * opening, the node before the host before the store (#778).
 */
class NodeShutdownTest {

	/**
	 * A draft synced and checkpointed at shutdown is saved, and the still-running node
	 * sends that checkpoint to a connected peer as it closes.
	 */
	@Test void finalCheckpointReachesConnectedPeer() throws Exception {
		AKeyPair senderKey=AKeyPair.createSeeded(7781);
		AKeyPair receiverKey=AKeyPair.createSeeded(7782);
		// Writing this to the socket outlasts a close that does not wait for it
		ACell draft=Blobs.createRandom(new Random(778),3_000_000);
		SetLattice<ACell> lattice=SetLattice.create();
		try (var senderStore=new MemoryStore();
				var receiverStore=new MemoryStore()) {
			LatticeHost<ASet<ACell>> receiverHost=RelayHost.open(lattice,receiverStore);
			try (receiverHost;
					var receiver=new LatticeNode<>(receiverHost,NodeConfig.port(0));
					var senderHost=LatticeHost.open(lattice.zero(),senderStore);
					var sender=new LatticeNode<>(senderHost,NodeConfig.port(0))) {
				var app=senderHost.addApplication(new LatticeComponent<>(lattice,senderHost.cursor().fork()));
				receiver.setIdentity(DID.forKey(receiverKey.getAccountKey()),receiverKey).launch();
				LatticePropagator receiverGroup=receiver.createPropagator();
				receiver.serveAllInbound(receiverGroup);
				CompletableFuture<ACell> received=new CompletableFuture<>();
				receiverGroup.setInboundLatticeListener((connection,group,path,value,changed) -> {
					if (value instanceof ASet<?> set && set.contains(draft)) received.complete(value);
				});

				sender.setIdentity(DID.forKey(senderKey.getAccountKey()),senderKey).launch();
				LatticePropagator senderGroup=sender.createPropagator();
				ConvexRemote route=ConvexRemote.connect(receiver.getHostAddress());
				senderGroup.addPeer(receiverGroup.getTransportKey(),route).get(10,TimeUnit.SECONDS);

				app.merge(Sets.of(draft));
				app.sync();
				assertFalse(senderStore.<ASet<ACell>>getRootData().contains(draft),
					"application sync alone neither saves nor publishes");
				senderHost.checkpoint();
				assertTrue(senderStore.<ASet<ACell>>getRootData().contains(draft));
				sender.close();

				received.get(10,TimeUnit.SECONDS);
				assertTrue(receiverHost.cursor().get().contains(draft));
			}
		}
	}

	/**
	 * A draft synced and checkpointed at shutdown also reaches a peer that connected
	 * to this node over an upgraded inbound route (#787).
	 */
	@Test void finalCheckpointReachesInboundPeer() throws Exception {
		AKeyPair senderKey=AKeyPair.createSeeded(7871);
		AKeyPair receiverKey=AKeyPair.createSeeded(7872);
		// Writing this to the socket outlasts a close that does not wait for it
		ACell draft=Blobs.createRandom(new Random(787),3_000_000);
		SetLattice<ACell> lattice=SetLattice.create();
		try (var senderStore=new MemoryStore();
				var receiverStore=new MemoryStore()) {
			LatticeHost<ASet<ACell>> receiverHost=RelayHost.open(lattice,receiverStore);
			try (receiverHost;
					var receiver=new LatticeNode<>(receiverHost,NodeConfig.port(0));
					var senderHost=LatticeHost.open(lattice.zero(),senderStore);
					var sender=new LatticeNode<>(senderHost,NodeConfig.port(0))) {
				var app=senderHost.addApplication(new LatticeComponent<>(lattice,senderHost.cursor().fork()));
				sender.setIdentity(DID.forKey(senderKey.getAccountKey()),senderKey).launch();
				LatticePropagator senderGroup=sender.createPropagator();
				senderGroup.setChallengerAdmission(receiverKey.getAccountKey()::equals);
				sender.serveAllInbound(senderGroup);

				receiver.setIdentity(DID.forKey(receiverKey.getAccountKey()),receiverKey).launch();
				LatticePropagator receiverGroup=receiver.createPropagator();
				CompletableFuture<ACell> received=new CompletableFuture<>();
				receiverGroup.setInboundLatticeListener((connection,group,path,value,changed) -> {
					if (value instanceof ASet<?> set && set.contains(draft)) received.complete(value);
				});

				// Receiver dials sender (hub); sender challenges back and upgrades the inbound socket
				CompletableFuture<AConnection> upgraded=senderGroup.getConnectionManager()
					.whenInboundConnectionUpgraded(receiverKey.getAccountKey());
				ConvexRemote route=ConvexRemote.connect(sender.getHostAddress());
				receiverGroup.addPeer(senderGroup.getTransportKey(),route).get(10,TimeUnit.SECONDS);
				upgraded.get(10,TimeUnit.SECONDS);

				app.merge(Sets.of(draft));
				app.sync();
				senderHost.checkpoint();
				sender.close();

				assertNull(sender.getHostAddress(),"accept socket is closed");
				assertFalse(sender.getListener().isRunning());
				received.get(10,TimeUnit.SECONDS);
				assertTrue(receiverHost.cursor().get().contains(draft));
			}
		}
	}

	/**
	 * Stopping acceptance refuses new TCP connections while keeping established
	 * inbound sockets open until close (#787).
	 */
	@Test void stopAcceptingRefusesNewConnectionsWhileKeepingEstablishedSocketsOpen() throws Exception {
		AKeyPair hubKey=AKeyPair.createSeeded(7873);
		AKeyPair peerKey=AKeyPair.createSeeded(7874);
		ACell item=Blobs.createRandom(new Random(7875),1_000);
		SetLattice<ACell> lattice=SetLattice.create();
		try (var hubStore=new MemoryStore();
				var peerStore=new MemoryStore()) {
			LatticeHost<ASet<ACell>> peerHost=RelayHost.open(lattice,peerStore);
			try (peerHost;
					var peer=new LatticeNode<>(peerHost,NodeConfig.port(0));
					var hubHost=LatticeHost.open(lattice.zero(),hubStore);
					var hub=new LatticeNode<>(hubHost,NodeConfig.port(0))) {
				hubHost.addApplication(new LatticeComponent<>(lattice,hubHost.cursor()));
				hub.setIdentity(DID.forKey(hubKey.getAccountKey()),hubKey).launch();
				LatticePropagator hubGroup=hub.createPropagator();
				hubGroup.setChallengerAdmission(peerKey.getAccountKey()::equals);
				hub.serveAllInbound(hubGroup);
				InetSocketAddress hubAddress=new InetSocketAddress(
					InetAddress.getLoopbackAddress(),hub.getHostAddress().getPort());

				peer.setIdentity(DID.forKey(peerKey.getAccountKey()),peerKey).launch();
				LatticePropagator peerGroup=peer.createPropagator();
				CompletableFuture<ACell> received=new CompletableFuture<>();
				peerGroup.setInboundLatticeListener((connection,group,path,value,changed) -> {
					if (value instanceof ASet<?> set && set.contains(item)) received.complete(value);
				});

				CompletableFuture<AConnection> upgraded=hubGroup.getConnectionManager()
					.whenInboundConnectionUpgraded(peerKey.getAccountKey());
				ConvexRemote route=ConvexRemote.connect(hubAddress);
				peerGroup.addPeer(hubGroup.getTransportKey(),route).get(10,TimeUnit.SECONDS);
				upgraded.get(10,TimeUnit.SECONDS);

				// Stop accepting new sockets; accept port closes while established socket stays live
				hub.getListener().stopAccepting();
				assertNull(hub.getHostAddress());
				assertFalse(hub.getListener().isRunning());
				assertThrows(IOException.class,() -> {
					try (Socket probe=new Socket()) {
						probe.connect(hubAddress,2_000);
					}
				},"accept socket refuses new connections after stopAccepting");

				// Existing inbound route still carries a broadcast before close()
				hubHost.merge(Sets.of(item));
				hubHost.checkpoint();
				assertTrue(hubStore.<ASet<ACell>>getRootData().contains(item));
				received.get(10,TimeUnit.SECONDS);
				assertTrue(peerHost.cursor().get().contains(item));
			}
		}
	}

	/**
	 * A stalled inbound route whose socket never finishes writing must not hang
	 * node.close() past the group's shutdown timeout, and must still be closed (#787).
	 */
	@Test void stalledInboundRouteDoesNotBlockShutdown() throws Exception {
		AKeyPair hubKey=AKeyPair.createSeeded(7876);
		AKeyPair peerKey=AKeyPair.createSeeded(7877);
		SetLattice<ACell> lattice=SetLattice.create();
		CompletableFuture<Void> flushRequested=new CompletableFuture<>();
		AConnection stalled=new AConnection() {
			volatile boolean closed;
			@Override public void setMaxMessageLength(int limit) {}
			@Override public boolean sendMessage(Message message) { return !closed; }
			@Override public boolean trySendMessage(Message message) { return !closed; }
			@Override public InetSocketAddress getRemoteAddress() { return null; }
			@Override public boolean isClosed() { return closed; }
			@Override public void close() { closed=true; }
			@Override public long getReceivedCount() { return 0; }
			@Override public CompletableFuture<Void> flushOutbound() {
				flushRequested.complete(null);
				return new CompletableFuture<>(); // never completes
			}
		};
		stalled.setTrustedKey(peerKey.getAccountKey());

		try (var store=new MemoryStore();
				var host=LatticeHost.open(lattice.zero(),store);
				var node=new LatticeNode<>(host,NodeConfig.port(0))) {
			node.setIdentity(DID.forKey(hubKey.getAccountKey()),hubKey).launch();
			LatticePropagatorConfig config=LatticePropagatorConfig.create(
				Maps.of(LatticePropagatorConfig.INBOUND_SHUTDOWN_TIMEOUT,CVMLong.create(150)));
			LatticePropagator group=node.createPropagator(config);
			group.attachInboundConnection(stalled);
			assertSame(stalled,group.getConnectionManager().upgradeInboundConnection(stalled).get(5,TimeUnit.SECONDS));

			host.merge(Sets.of(Blobs.createRandom(new Random(7878),64)));
			host.checkpoint();

			long startNanos=System.nanoTime();
			node.close();
			long elapsedMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-startNanos);

			assertTrue(flushRequested.isDone(),"shutdown attempted to flush the upgraded inbound route");
			assertTrue(stalled.isClosed(),"stalled inbound socket is closed after timeout");
			assertTrue(elapsedMs<5_000L,"shutdown must stay bounded by inboundShutdownTimeout, took "+elapsedMs+" ms");
		}
	}

	/**
	 * Live state merged after the final checkpoint, as a peer's merge arriving while
	 * the node closes would be, is saved when the host closes after the node.
	 */
	@Test void liveMergeAfterCheckpointIsSavedByHostClose() throws Exception {
		SetLattice<ACell> lattice=SetLattice.create();
		ACell early=Blobs.createRandom(new Random(7783),100);
		ACell late=Blobs.createRandom(new Random(7784),100);
		try (var store=new MemoryStore()) {
			try (var host=LatticeHost.open(lattice.zero(),store);
					var node=new LatticeNode<>(host,NodeConfig.port(0))) {
				host.addApplication(new LatticeComponent<>(lattice,host.cursor()));
				node.launch();
				host.merge(Sets.of(early));
				host.checkpoint();
				host.merge(Sets.of(late));
				assertFalse(store.<ASet<ACell>>getRootData().contains(late));
			} // closes the node, then the host
			ASet<ACell> saved=store.getRootData();
			assertTrue(saved.contains(early));
			assertTrue(saved.contains(late),"the host's close saves what arrived after the checkpoint");
		}
	}
}
