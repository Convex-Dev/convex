package convex.node;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.api.Convex;
import convex.api.ConvexRemote;
import convex.core.Result;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Address;
import convex.core.cvm.transactions.ATransaction;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.exceptions.BadSignatureException;
import convex.core.message.AConnection;
import convex.core.message.Message;
import convex.core.store.AStore;
import convex.core.store.MemoryStore;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.net.PeerConnectionException;
import convex.net.PeerRefusedException;
import convex.net.PeerTarget;

/** Exercises real maintenance and admission using controlled time and transport completion. */
public class LatticeConnectionManagerTest {
	private static final long KEEP_ALIVE=LatticePropagatorConfig.DEFAULT_KEEP_ALIVE;
	private final AtomicLong now=new AtomicLong();
	private TestManager manager;

	@BeforeEach public void setUp() {
		now.set(0);
		manager=new TestManager(now);
	}

	@AfterEach public void close() { manager.close(); }

	private AccountKey candidate(int seed) {
		AccountKey key=AKeyPair.createSeeded(seed).getAccountKey();
		assertTrue(manager.updateDiscoveredPeer(key,Vectors.of(Strings.create("tcp://localhost:1")),1));
		return key;
	}

	private void fill(int count) {
		for (int i=0;i<100 && manager.getConnectionCount()<count;i++) {
			manager.maintainConnections();
			manager.completeDials();
		}
		manager.maintainConnections();
		assertEquals(count,manager.getConnectionCount());
	}

	@Test public void testAmbientTargetAndPendingReservations() {
		for (int i=0;i<256;i++) candidate(i);
		manager.maintainConnections();
		assertEquals(4,manager.dials.size());
		manager.maintainConnections();
		assertEquals(4,manager.dials.size(),"pending socket opens reserve their slots");
		fill(16);
		assertEquals(16,manager.openCount);
		var incumbents=manager.getConnections();
		for (int i=0;i<10;i++) manager.maintainConnections();
		assertEquals(incumbents,manager.getConnections(),"healthy ambient peers stay stable");
		assertEquals(256,manager.getDesiredPeers().size());
	}

	@Test public void testSlowDialDoesNotBlockOtherVacancies() {
		for (int i=0;i<30;i++) candidate(i);
		manager.maintainConnections();
		AccountKey slow=manager.dials.keySet().iterator().next();
		CompletableFuture<Convex> pending=manager.dials.remove(slow);
		for (int i=0;i<10;i++) {
			manager.completeDials();
			manager.maintainConnections();
		}
		assertEquals(15,manager.getConnectionCount());
		assertEquals(16,manager.openCount);
		pending.complete(new StubPeer(slow));
		assertEquals(16,manager.getConnectionCount());
	}

	@Test public void testGroupPolicyFiltersBroadcastsByProvenKey() throws Exception {
		var group=new LatticePropagator(manager.getStore(),manager);
		var sender=AKeyPair.generate().getAccountKey();
		var reader=AKeyPair.generate().getAccountKey();
		var unverified=AKeyPair.generate().getAccountKey();
		var received=new ArrayList<Message>();
		var outbound=new StubPeer(sender) {
			@Override public boolean trySend(Message m) { received.add(m); return true; }
		};
		manager.addPeer(sender,outbound).get(5,TimeUnit.SECONDS);
		manager.addPeer(unverified,new StubPeer(null)).get(5,TimeUnit.SECONDS);
		var incoming=new ArrayList<Message>();
		var inbound=new StubInbound() {
			@Override public boolean trySendMessage(Message m) { incoming.add(m); return true; }
		};
		inbound.setTrustedKey(reader);
		manager.upgradeInboundConnection(inbound).get(5,TimeUnit.SECONDS);
		var messages=java.util.List.of(Message.createPing(1),Message.createPing(2));
		var policy=LatticeGroupPolicy.members(k -> !reader.equals(k));
		assertFalse(policy.allowsUpdates(null));
		group.setPolicy(policy);
		assertEquals(1,manager.broadcastSequence(messages));
		assertEquals(messages,received);
		assertTrue(incoming.isEmpty());
		var failure=new IllegalStateException("policy lookup");
		group.setPolicy(policy.withUpdates(key -> {
			if (sender.equals(key)) throw failure;
			return reader.equals(key);
		}));
		assertEquals(1,manager.broadcast(messages.get(0)));
		assertEquals(1,manager.broadcastSequence(messages));
		assertSame(failure,group.getStatus().lastFailure().cause());
		assertEquals(3,incoming.size());
		assertEquals(messages,received);
		group.setPolicy(LatticeGroupPolicy.CLOSED);
		assertEquals(0,manager.broadcast(messages.get(0)));
		assertEquals(0,manager.broadcastSequence(messages));
	}

	@Test public void testDirectedActivityAddsSlotsButBroadcastDoesNot() {
		manager.setPeerTargets(2,1);
		for (int i=0;i<10;i++) candidate(i);
		fill(2);
		manager.broadcast(Message.createPing(1));
		manager.broadcastSequence(java.util.List.of(Message.createPing(2)));
		manager.maintainConnections();
		assertEquals(2,manager.openCount);
		AccountKey active=manager.getConnections().keySet().iterator().next();
		assertTrue(manager.trySendAuthenticated(active,Message.createPing(3)));
		fill(3);
		assertNotNull(manager.getConnection(active));
		now.addAndGet(LatticeConnectionManager.ACTIVE_RETENTION_MS+1);
		manager.maintainConnections();
		assertEquals(2,manager.getConnectionCount());
	}

	@Test public void testMostRecentActivePeerWins() {
		manager.setPeerTargets(0,1);
		AccountKey first=candidate(1),second=candidate(2);
		manager.markActive(first);
		fill(1);
		now.incrementAndGet();
		manager.markActive(second);
		manager.maintainConnections();
		manager.completeDials();
		assertNull(manager.getConnection(first));
		assertNotNull(manager.getConnection(second));
	}

	@Test public void testExplicitConnectionsExceedTargetsAndSurviveDiscoveryUpdates() {
		manager.setPeerTargets(0,0);
		for (int i=0;i<5;i++) {
			AccountKey key=candidate(i);
			manager.connectPeer(key,new InetSocketAddress("localhost",1));
			assertTrue(manager.updateDiscoveredPeer(key,Vectors.of(Strings.create("tcp://localhost:2")),2));
		}
		fill(5);
		manager.maintainConnections();
		assertEquals(5,manager.getConnectionCount());
	}

	/** A peer the operator named at an address is dialled only there, whatever discovery lists and in either order. */
	@Test public void testDiscoveryNeverReplacesAnOperatorAddress() {
		manager.setPeerTargets(0,0);
		AVector<AString> given=Vectors.of(Strings.create("tcp://localhost:9"));
		AVector<AString> listed=Vectors.of(Strings.create("tcp://localhost:2"));

		AccountKey first=AKeyPair.createSeeded(100).getAccountKey();
		manager.connectPeer(first,new InetSocketAddress("localhost",9));
		assertTrue(manager.updateDiscoveredPeer(first,listed,5));
		assertEquals(given,manager.getDesiredPeers().get(first).transports,"address, then record");
		assertTrue(manager.updateDiscoveredPeer(first,Vectors.empty(),6));
		assertEquals(given,manager.getDesiredPeers().get(first).transports,"a record with nothing to dial");

		AccountKey second=candidate(101);
		manager.connectPeer(second,new InetSocketAddress("localhost",9));
		assertTrue(manager.updateDiscoveredPeer(second,listed,7));
		assertEquals(given,manager.getDesiredPeers().get(second).transports,"record, address, then a newer record");

		// Each is dialled where the operator said, and again there once its route goes
		fill(2);
		assertEquals(URI.create("tcp://localhost:9"),manager.dialled.get(first));
		assertEquals(URI.create("tcp://localhost:9"),manager.dialled.get(second));
		manager.dialled.clear();
		((StubPeer)manager.getConnection(first)).connected=false;
		assertTrue(manager.updateDiscoveredPeer(first,listed,8));
		// The lost route is noticed and backs off before the peer is dialled again
		manager.maintainConnections();
		now.addAndGet(LatticeConnectionManager.MAX_BACKOFF_MS);
		fill(2);
		assertEquals(URI.create("tcp://localhost:9"),manager.dialled.get(first));

		// Released, the peer is a candidate where discovery lists it
		manager.releasePeer(first);
		assertEquals(listed,manager.getDesiredPeers().get(first).transports);

		// A peer named by key alone still takes its address from discovery
		AccountKey unaddressed=AKeyPair.createSeeded(102).getAccountKey();
		manager.addPeer(unaddressed);
		assertTrue(manager.updateDiscoveredPeer(unaddressed,listed,1));
		assertEquals(listed,manager.getDesiredPeers().get(unaddressed).transports);
	}

	/** A seed named explicitly is released once other peers fill the ambient slots. */
	@Test public void testExplicitPeerIsReleasedOnceOthersMeetTheAmbientTarget() {
		manager.setPeerTargets(2,0);
		AccountKey seed=AKeyPair.createSeeded(100).getAccountKey();
		manager.connectPeer(seed,new InetSocketAddress("localhost",1));
		// The seed's own record arrives, as it does once this node pulls its registry
		assertTrue(manager.updateDiscoveredPeer(seed,Vectors.of(Strings.create("tcp://localhost:1")),1));
		CompletableFuture<Void> met=manager.whenAmbientTargetMet();
		fill(1);
		assertFalse(met.isDone(),"an explicit route does not count towards the target");
		candidate(1);
		candidate(2);
		fill(3);
		assertTrue(met.isDone());

		manager.releasePeer(seed);
		assertNull(manager.getConnection(seed),"the route this node opened is closed");
		assertTrue(manager.getDesiredPeers().containsKey(seed),"it stays a candidate");
		for (int i=0;i<10;i++) {
			manager.maintainConnections();
			manager.completeDials();
		}
		assertEquals(2,manager.getConnectionCount(),"the peers that replaced it keep their slots");
		assertNull(manager.getConnection(seed));
	}

	@Test public void testAmbientTargetFutureCompletesWhenMetAndFailsOnClose() {
		manager.setPeerTargets(0,0);
		assertFalse(manager.whenAmbientTargetMet().isDone(),"even a target of zero needs one route");
		manager.setPeerTargets(2,0);
		candidate(1);
		fill(1);
		CompletableFuture<Void> lowered=manager.whenAmbientTargetMet();
		assertFalse(lowered.isDone());
		manager.setPeerTargets(1,0);
		assertTrue(lowered.isDone() && !lowered.isCompletedExceptionally(),"lowering the target can meet it");
		assertTrue(manager.whenAmbientTargetMet().isDone(),"already met, so at once");
		manager.setPeerTargets(2,0);
		CompletableFuture<Void> waiting=manager.whenAmbientTargetMet();
		manager.close();
		assertTrue(waiting.isCompletedExceptionally());
		assertTrue(manager.whenAmbientTargetMet().isCompletedExceptionally());
	}

	@Test public void testIsolationFutureCompletesOnceNoRouteIsLeft() {
		assertTrue(manager.whenIsolated().isDone(),"a node with no route is isolated at once");
		AccountKey key=candidate(1);
		fill(1);
		CompletableFuture<Void> isolated=manager.whenIsolated();
		StubInbound inbound=new StubInbound();
		inbound.setTrustedKey(candidate(2));
		manager.upgradeInboundConnection(inbound);

		manager.getConnection(key).close();
		manager.maintainConnections();
		assertFalse(isolated.isDone(),"a route the peer opened still connects this node");
		manager.removeUpgradedInboundConnection(inbound);
		manager.maintainConnections();
		assertTrue(isolated.isDone() && !isolated.isCompletedExceptionally());

		// The lost routes count as failures, so a route returns after their backoff
		manager.setPeerTargets(1,0);
		now.addAndGet(LatticeConnectionManager.MAX_BACKOFF_MS);
		fill(1);
		CompletableFuture<Void> closing=manager.whenIsolated();
		assertFalse(closing.isDone());
		manager.close();
		assertTrue(closing.isCompletedExceptionally());
	}

	@Test public void testReleaseKeepsInboundRoutesAndForgetsPeersWithNothingToDial() {
		AccountKey seed=AKeyPair.createSeeded(100).getAccountKey();
		CompletableFuture<Convex> connecting=manager.connectPeer(seed,new InetSocketAddress("localhost",1));
		StubInbound inbound=new StubInbound();
		inbound.setTrustedKey(seed);
		manager.upgradeInboundConnection(inbound);
		manager.releasePeer(seed);
		assertSame(inbound,manager.getUpgradedInboundConnection(seed),"the route the peer opened stays");
		assertFalse(inbound.isClosed());
		assertTrue(connecting.isCancelled(),"the intent is withdrawn, so the wait is abandoned");

		AccountKey named=AKeyPair.createSeeded(101).getAccountKey();
		manager.addPeer(named);
		manager.releasePeer(named);
		assertFalse(manager.getDesiredPeers().containsKey(named),"nothing to dial, so not a candidate");

		AccountKey unlisted=AKeyPair.createSeeded(102).getAccountKey();
		manager.addPeer(unlisted,new InetSocketAddress("localhost",1));
		manager.releasePeer(unlisted);
		assertFalse(manager.getDesiredPeers().containsKey(unlisted),"an operator's address alone makes no candidate");

		AccountKey discovered=candidate(1);
		manager.releasePeer(discovered);
		assertTrue(manager.getDesiredPeers().containsKey(discovered),"a candidate is left as it is");
	}

	/** A candidate that failed since it was last reached is still retried, but no longer believed good. */
	@Test public void testStarvedOnceEveryCandidateLeftToDialHasFailed() {
		manager.setPeerTargets(1,0);
		assertTrue(manager.whenStarved().isDone(),"a node that knows no peer is starved at once");
		AccountKey failing=candidate(1);
		CompletableFuture<Void> starved=manager.whenStarved();
		assertFalse(starved.isDone(),"a candidate not yet tried is believed good");
		manager.maintainConnections();
		manager.maintainConnections();
		assertFalse(starved.isDone(),"an attempt in flight may yet succeed");
		manager.dials.remove(failing).completeExceptionally(new java.io.IOException("refused"));
		manager.maintainConnections();
		assertTrue(starved.isDone() && !starved.isCompletedExceptionally());

		candidate(2);
		CompletableFuture<Void> fresh=manager.whenStarved();
		assertFalse(fresh.isDone(),"a new candidate is believed good");
		fill(1);
		assertFalse(fresh.isDone(),"the slot is filled");
		manager.close();
		assertTrue(fresh.isCancelled(),"closing abandons the wait");
		assertTrue(manager.whenStarved().isCancelled());
	}

	/** A named peer released with its route kept becomes an ordinary peer that fills a slot. */
	@Test public void testReleaseKeepingTheRouteLeavesAnOrdinaryPeer() {
		manager.setPeerTargets(1,0);
		AccountKey known=AKeyPair.createSeeded(100).getAccountKey();
		manager.connectPeer(known,new InetSocketAddress("localhost",1));
		assertTrue(manager.updateDiscoveredPeer(known,Vectors.of(Strings.create("tcp://localhost:1")),1));
		fill(1);
		CompletableFuture<Void> met=manager.whenAmbientTargetMet();
		assertFalse(met.isDone(),"a named route does not count towards the slots");

		manager.releasePeer(known,true);
		assertNotNull(manager.getConnection(known),"the route stays open");
		assertTrue(met.isDone(),"as an ordinary peer it fills the slot");
		for (int i=0;i<10;i++) {
			manager.maintainConnections();
			manager.completeDials();
		}
		assertNotNull(manager.getConnection(known),"ambient selection keeps it");

		// An operator's address alone makes no candidate: the route stays, with nothing to dial
		AccountKey unlisted=AKeyPair.createSeeded(101).getAccountKey();
		manager.connectPeer(unlisted,new InetSocketAddress("localhost",2));
		fill(2);
		manager.releasePeer(unlisted,true);
		assertNotNull(manager.getConnection(unlisted),"the route stays open");
		assertNull(manager.getDesiredPeers().get(unlisted).transports,"with nothing to dial");
		assertTrue(manager.updateDiscoveredPeer(unlisted,Vectors.of(Strings.create("tcp://localhost:2")),1),
			"until discovery lists it");

		AccountKey unreached=AKeyPair.createSeeded(102).getAccountKey();
		manager.connectPeer(unreached,new InetSocketAddress("localhost",3));
		manager.releasePeer(unreached,true);
		assertFalse(manager.getDesiredPeers().containsKey(unreached),"a peer without a route or a candidate entry is forgotten");
	}

	@Test public void testOutstandingWorkIsNotTrimmedAndBootstrapIsNotActivity() {
		manager.setPeerTargets(1,1);
		candidate(1);
		fill(1);
		AccountKey key=manager.getConnections().keySet().iterator().next();
		CompletableFuture<Void> operation=new CompletableFuture<>();
		manager.withPeer(key,false,() -> operation);
		manager.setPeerTargets(0,1);
		manager.maintainConnections();
		assertNotNull(manager.getConnection(key),"unfinished bootstrap retains its route");
		operation.complete(null);
		manager.maintainConnections();
		assertNull(manager.getConnection(key),"bootstrap did not earn active retention");
	}

	@Test public void testSilentPeerIsReplacedBeforeItsRetryAndLateProbeIsHarmless() {
		manager.setPeerTargets(1,0);
		candidate(1); candidate(2);
		fill(1);
		AccountKey failed=manager.getConnections().keySet().iterator().next();
		StubPeer old=(StubPeer)manager.getConnection(failed);
		manager.respond=false;
		now.addAndGet(KEEP_ALIVE);
		manager.maintainConnections();
		CompletableFuture<Void> probe=manager.probes.get(old);
		assertNotNull(probe);
		now.addAndGet(LatticeConnectionManager.PROBE_TIMEOUT_MS);
		manager.maintainConnections();
		assertFalse(old.isConnected());
		assertFalse(manager.dials.containsKey(failed),"failed candidate is in backoff");
		assertEquals(1,manager.dials.size(),"another candidate replaces it immediately");
		manager.completeDials();
		probe.complete(null);
		assertEquals(1,manager.getConnectionCount());
		assertNull(manager.getConnection(failed));
	}

	@Test public void testQuietPeerGetsKeepAliveBeforeProbingAndFullGraceAfterError() {
		candidate(1); fill(1);
		AccountKey key=manager.getConnections().keySet().iterator().next();
		Convex peer=manager.getConnection(key);
		manager.respond=false;
		now.set(KEEP_ALIVE-1);
		manager.maintainConnections();
		assertTrue(manager.probes.isEmpty(),"quiet peers are not probed within the keep-alive");
		now.incrementAndGet();
		manager.maintainConnections();
		CompletableFuture<Void> probe=manager.probes.get(peer);
		assertNotNull(probe);
		// The endpoint's own request timeout can be shorter than the liveness grace.
		now.addAndGet(8_000);
		probe.completeExceptionally(new java.util.concurrent.TimeoutException());
		manager.maintainConnections();
		assertSame(peer,manager.getConnection(key));
		now.set(KEEP_ALIVE+LatticeConnectionManager.PROBE_TIMEOUT_MS-1);
		manager.maintainConnections();
		assertSame(peer,manager.getConnection(key),"an early probe error cannot shorten the grace period");
		now.incrementAndGet();
		manager.maintainConnections();
		assertNull(manager.getConnection(key));
		assertFalse(peer.isConnected());
	}

	@Test public void testOngoingPropagationKeepsAmbientPeersWithoutProbesOrChurn() {
		for (int i=0;i<30;i++) candidate(i);
		fill(16);
		var incumbents=manager.getConnections();
		// Model an hour of normal root announcements without advancing any active-peer lease.
		for (int i=0;i<120;i++) {
			now.addAndGet(LatticePropagatorConfig.DEFAULT_ROOT_ANNOUNCEMENT_INTERVAL);
			incumbents.forEach((key,peer) -> manager.received(key,peer));
			manager.maintainConnections();
			assertEquals(incumbents,manager.getConnections());
		}
		assertTrue(manager.probes.isEmpty());
		assertEquals(16,manager.openCount);
	}

	@Test public void testPropagationCancelsProbeEvenInSameClockTick() {
		AccountKey key=candidate(1); fill(1);
		Convex peer=manager.getConnection(key);
		manager.respond=false;
		now.addAndGet(KEEP_ALIVE);
		manager.maintainConnections();
		CompletableFuture<Void> oldProbe=manager.probes.get(peer);
		assertNotNull(oldProbe);
		manager.received(key,peer);
		now.addAndGet(LatticeConnectionManager.PROBE_TIMEOUT_MS);
		manager.maintainConnections();
		assertSame(peer,manager.getConnection(key),"propagation satisfies liveness without a PING reply");
		now.addAndGet(KEEP_ALIVE-LatticeConnectionManager.PROBE_TIMEOUT_MS);
		manager.maintainConnections();
		CompletableFuture<Void> newProbe=manager.probes.get(peer);
		assertNotSame(oldProbe,newProbe);
		oldProbe.completeExceptionally(new IllegalStateException("late failure"));
		assertSame(peer,manager.getConnection(key));
		assertFalse(newProbe.isDone());
		manager.received(key,peer);
		newProbe.completeExceptionally(new IllegalStateException("late failure after propagation"));
		now.addAndGet(LatticeConnectionManager.PROBE_TIMEOUT_MS);
		manager.maintainConnections();
		assertSame(peer,manager.getConnection(key));
	}

	@Test public void testPhysicalOutboundTrafficCountsOnlyForItsCurrentSocket() {
		AccountKey key=candidate(1);
		StubInbound physical=new StubInbound();
		ConnectedStubPeer peer=new ConnectedStubPeer(key,physical);
		manager.addPeer(key,peer).join();
		now.addAndGet(KEEP_ALIVE);
		manager.received(key,physical);
		manager.maintainConnections();
		assertTrue(manager.probes.isEmpty(),"endpoint-decoded traffic refreshes the outbound client's health");
		manager.respond=false;
		now.addAndGet(KEEP_ALIVE);
		StubInbound stale=new StubInbound();
		stale.setTrustedKey(key);
		manager.received(key,stale);
		manager.maintainConnections();
		assertNotNull(manager.probes.get(peer),"a different socket cannot refresh this route");
	}

	@Test public void testClosedPeerIsReplacedWithoutWaitingForIdleProbe() {
		manager.setPeerTargets(1,0);
		candidate(1); candidate(2); fill(1);
		AccountKey key=manager.getConnections().keySet().iterator().next();
		manager.getConnection(key).close();
		manager.maintainConnections();
		assertEquals(1,manager.dials.size());
		assertFalse(manager.dials.containsKey(key));
		manager.completeDials();
		assertEquals(1,manager.getConnectionCount());
		assertTrue(manager.probes.isEmpty());
	}

	@Test public void testReceiveTrafficDefersProbeWithoutBecomingActivity() {
		candidate(1); fill(1);
		AccountKey key=manager.getConnections().keySet().iterator().next();
		now.addAndGet(KEEP_ALIVE);
		manager.received(key,manager.getConnection(key));
		manager.maintainConnections();
		assertTrue(manager.probes.isEmpty());
		manager.setPeerTargets(0,1);
		manager.maintainConnections();
		assertNull(manager.getConnection(key));
	}

	@Test public void testLateFailedProbeCannotCloseReplacement() {
		AccountKey key=candidate(1); fill(1);
		StubPeer old=(StubPeer)manager.getConnection(key);
		manager.respond=false;
		now.addAndGet(KEEP_ALIVE);
		manager.maintainConnections();
		StubPeer replacement=new StubPeer(key);
		manager.addPeer(key,replacement).join();
		manager.probes.get(old).completeExceptionally(new IllegalStateException("old route failed"));
		assertSame(replacement,manager.getConnection(key));
		assertTrue(replacement.isConnected());
	}

	@Test public void testInboundRouteTakesNoSlotAndIsNotClosedByTrimming() {
		manager.setPeerTargets(1,0);
		AccountKey key=candidate(1);
		AccountKey other=candidate(2);
		StubInbound inbound=new StubInbound();
		inbound.setTrustedKey(key);
		manager.upgradeInboundConnection(inbound);
		manager.maintainConnections();
		assertEquals(Set.of(other),manager.dials.keySet(),"the inbound peer is not dialled and takes no slot");
		manager.setPeerTargets(0,0);
		manager.maintainConnections();
		assertSame(inbound,manager.getUpgradedInboundConnection(key));
		manager.close();
		assertFalse(inbound.isClosed(),"listener retains physical ownership");
	}

	/** A caller waiting for a connection gets one, though the peer has already opened its own. */
	@Test public void testAPeerThatConnectedInIsDialledForACallerThatWaits() {
		AccountKey key=candidate(1);
		StubInbound inbound=new StubInbound();
		inbound.setTrustedKey(key);
		manager.upgradeInboundConnection(inbound);
		CompletableFuture<Convex> connecting=manager.connectPeer(key,new InetSocketAddress("localhost",1));
		assertFalse(connecting.isDone());

		manager.maintainConnections();
		assertEquals(Set.of(key),manager.dials.keySet());
		StubPeer peer=new StubPeer(key);
		manager.dials.remove(key).complete(peer);
		assertSame(peer,connecting.join());
		assertSame(inbound,manager.getUpgradedInboundConnection(key),"the peer's own connection stays");

		// With no one waiting, the peer's own connection is enough
		peer.close();
		manager.maintainConnections();
		assertTrue(manager.dials.isEmpty());
	}

	/** Peers that connect in take no ambient or active slot, so cannot displace this node's choices. */
	@Test public void testInboundRoutesCannotDisplaceChosenPeers() {
		manager.setPeerTargets(2,1);
		List<AccountKey> keys=new ArrayList<>();
		for (int i=0;i<8;i++) keys.add(candidate(i));
		fill(2);
		manager.markActive(manager.getConnections().keySet().iterator().next());
		fill(3);
		Map<AccountKey,Convex> chosen=manager.getConnections();

		now.incrementAndGet();
		for (AccountKey key:keys) {
			if (chosen.containsKey(key)) continue;
			StubInbound inbound=new StubInbound();
			inbound.setTrustedKey(key);
			manager.upgradeInboundConnection(inbound);
			manager.markActive(key);
		}
		for (int i=0;i<10;i++) manager.maintainConnections();
		assertEquals(chosen,manager.getConnections());
		assertEquals(3,manager.openCount);
	}

	/** A candidate is a node to dial: records with no supported transport take no slot. */
	@Test public void testOnlyDialableRecordsAreCandidates() {
		manager.setMaxDesiredPeers(1);
		AccountKey leaf=AKeyPair.createSeeded(1).getAccountKey();
		assertFalse(manager.updateDiscoveredPeer(leaf,Vectors.empty(),1));
		assertFalse(manager.updateDiscoveredPeer(leaf,Vectors.of(Strings.create("wss://localhost:1")),2));
		AccountKey node=candidate(2);
		fill(1);

		// A newer record with nothing to dial leaves the pool, and its route is retired
		assertFalse(manager.updateDiscoveredPeer(node,Vectors.empty(),2));
		assertFalse(manager.getDesiredPeers().containsKey(node));
		manager.maintainConnections();
		assertEquals(0,manager.getConnectionCount());
		candidate(3);

		// Explicit intent keeps its entry whatever discovery advertises
		AccountKey named=AKeyPair.createSeeded(4).getAccountKey();
		manager.addPeer(named);
		assertTrue(manager.updateDiscoveredPeer(named,Vectors.empty(),1));
		assertTrue(manager.getDesiredPeers().containsKey(named));
	}

	@Test public void testLateDialAfterCloseIsClosed() {
		candidate(1);
		manager.maintainConnections();
		var attempt=manager.dials.entrySet().iterator().next();
		manager.close();
		StubPeer late=new StubPeer(attempt.getKey());
		attempt.getValue().complete(late);
		assertFalse(late.isConnected());
		assertEquals(0,manager.getConnectionCount());
	}

	@Test public void testPendingAuthenticationReservesSlotsAndTimesOut() {
		manager.setKeyPair(AKeyPair.generate());
		var routes=manager.routes();
		for (int i=0;i<20;i++) candidate(i);
		manager.maintainConnections();
		var attempts=new ArrayList<>(manager.dials.entrySet());
		manager.dials.clear();
		for (var entry:attempts) entry.getValue().complete(new UnverifiedPeer(entry.getKey()));
		assertEquals(4,manager.getPendingConnectionCount());
		manager.maintainConnections();
		assertTrue(routes.value().isEmpty());
		assertEquals(4,manager.openCount);
		now.addAndGet(LatticeConnectionManager.ADMISSION_TIMEOUT_MS);
		manager.maintainConnections();
		assertEquals(0,manager.getPendingConnectionCount());
		assertEquals(4,manager.dials.size());
		for (var entry:attempts) assertFalse(manager.dials.containsKey(entry.getKey()));
	}

	@Test public void testInboundProbeFailureIsRetiredByItsOwner() {
		AccountKey key=candidate(1);
		StubInbound inbound=new StubInbound();
		inbound.setTrustedKey(key);
		manager.setInboundProbe(connection -> new CompletableFuture<>(),AConnection::close);
		manager.upgradeInboundConnection(inbound);
		manager.respond=false;
		now.addAndGet(KEEP_ALIVE);
		manager.maintainConnections();
		assertNotNull(manager.probes.get(inbound));
		now.addAndGet(LatticeConnectionManager.PROBE_TIMEOUT_MS);
		manager.maintainConnections();
		assertNull(manager.getUpgradedInboundConnection(key));
		assertTrue(inbound.isClosed());
	}

	/** Another connection proving the same key leaves a route that answers, and replaces one that does not. */
	@Test public void testLiveInboundRouteIsKeptAgainstAnotherProof() {
		AccountKey key=AKeyPair.createSeeded(120).getAccountKey();
		List<AConnection> retired=new ArrayList<>();
		manager.setInboundProbe(connection -> new CompletableFuture<>(),retired::add);
		manager.respond=false;
		StubInbound first=new StubInbound();
		first.setTrustedKey(key);
		assertSame(first,manager.upgradeInboundConnection(first).join(),"nothing held, so no probe");
		assertTrue(manager.probes.isEmpty());

		StubInbound second=new StubInbound();
		second.setTrustedKey(key);
		CompletableFuture<AConnection> kept=manager.upgradeInboundConnection(second);
		assertFalse(kept.isDone(),"the live route is probed first");
		assertSame(first,manager.getUpgradedInboundConnection(key));
		manager.probes.get(first).complete(null);
		assertSame(first,kept.join());
		assertSame(first,manager.getUpgradedInboundConnection(key));
		assertEquals(List.of(second),retired);

		StubInbound third=new StubInbound();
		third.setTrustedKey(key);
		CompletableFuture<AConnection> replaced=manager.upgradeInboundConnection(third);
		manager.probes.get(first).completeExceptionally(new IllegalStateException("no answer"));
		assertSame(third,replaced.join());
		assertSame(third,manager.getUpgradedInboundConnection(key));
		assertEquals(List.of(second,first),retired);

		third.close();
		StubInbound fourth=new StubInbound();
		fourth.setTrustedKey(key);
		assertSame(fourth,manager.upgradeInboundConnection(fourth).join(),"a closed route is not probed");
	}

	@Test public void routeSnapshotsTrackAuthenticationAndDirection() {
		AccountKey key=candidate(1);
		AccountKey unverified=candidate(2);
		manager.addPeer(unverified,new UnverifiedPeer(unverified)).join();
		manager.addPeer(key,new StubPeer(key)).join();
		var routes=manager.routes();
		var first=routes.snapshot();
		assertEquals(Maps.of(key,Maps.of(LatticeConnectionManager.INBOUND,false,LatticeConnectionManager.OUTBOUND,true)),first.value());
		assertThrows(ReadOnlyCursorException.class,routes::sync);
		var changes=new ArrayList<ACell>();
		try (var watch=routes.watch((before,after) -> changes.add(after.value()))) {
			StubPeer replacement=new StubPeer(key);
			manager.addPeer(key,replacement).join();
			manager.maintainConnections();
			assertTrue(changes.isEmpty(),"replacing a socket preserves the route");
			StubInbound inbound=new StubInbound();
			inbound.setTrustedKey(key);
			manager.upgradeInboundConnection(inbound).join();
			manager.maintainConnections();
			assertEquals(Maps.of(LatticeConnectionManager.INBOUND,true,LatticeConnectionManager.OUTBOUND,true),routes.value().get(key));
			replacement.close();
			manager.maintainConnections();
			assertEquals(Maps.of(LatticeConnectionManager.INBOUND,true,LatticeConnectionManager.OUTBOUND,false),routes.value().get(key));
			assertEquals(Set.of(key),manager.getAuthenticatedRouteKeys());
			manager.removeUpgradedInboundConnection(inbound);
			manager.maintainConnections();
			assertTrue(routes.value().isEmpty());
			assertEquals(3,changes.size());
			assertFalse(first.value().isEmpty());
		}
	}

	@Test public void runningManagerPublishesRoutesAndClearsOnShutdown() throws Exception {
		var key=AKeyPair.createSeeded(421).getAccountKey();
		var routes=manager.routes();
		var installed=new CompletableFuture<ACell>();
		var cleared=new CompletableFuture<ACell>();
		try (var watch=routes.watch((before,after) -> {
			if (after.value().isEmpty()) cleared.complete(before.value());
			else installed.complete(after.value());
		})) {
			manager.start();
			StubInbound inbound=new StubInbound();
			inbound.setTrustedKey(key);
			manager.upgradeInboundConnection(inbound).get(5,TimeUnit.SECONDS);
			assertEquals(Maps.of(key,Maps.of(LatticeConnectionManager.INBOUND,true,LatticeConnectionManager.OUTBOUND,false)),
				installed.get(5,TimeUnit.SECONDS));
			manager.close();
			assertEquals(installed.join(),cleared.get(5,TimeUnit.SECONDS));
			assertTrue(routes.value().isEmpty());
			assertFalse(inbound.isClosed(),"the listener still owns its socket");
		}
	}

	/** Contact means an authenticated route: verified admissions and upgraded inbound routes only. */
	@Test public void testContactHandlerReportsOnlyAuthenticatedRoutes() {
		List<AccountKey> contacted=new ArrayList<>();
		manager.setContactHandlers(contacted::add,null);
		AccountKey verified=candidate(1);
		manager.addPeer(verified,new StubPeer(verified)).join();
		AccountKey unverified=candidate(2);
		manager.addPeer(unverified,new UnverifiedPeer(unverified)).join();
		AccountKey inbound=candidate(3);
		StubInbound connection=new StubInbound();
		connection.setTrustedKey(inbound);
		manager.upgradeInboundConnection(connection);
		assertEquals(List.of(verified,inbound),contacted);
	}

	/** A healthy route is reported again once per quiet interval, whether heard from or probed. */
	@Test public void testContactHandlerReportsAHealthyRouteAgain() {
		List<AccountKey> contacted=new ArrayList<>();
		manager.setContactHandlers(contacted::add,null);
		AccountKey key=candidate(1);
		fill(1);
		Object route=manager.getConnections().get(key);
		assertEquals(List.of(key),contacted);

		now.addAndGet(KEEP_ALIVE-1);
		manager.received(key,route);
		now.incrementAndGet();
		manager.maintainConnections();
		manager.maintainConnections();
		assertEquals(List.of(key,key),contacted,"heard from: reported once, without a probe");
		assertTrue(manager.probes.isEmpty());

		now.addAndGet(KEEP_ALIVE);
		manager.maintainConnections();
		assertNotNull(manager.probes.get(route));
		manager.maintainConnections();
		assertEquals(List.of(key,key,key),contacted,"answered a probe");
	}

	/** Root announcements that arrive late, as they do under load, keep a route from being probed. */
	@Test public void testLateRootAnnouncementsNeedNoProbe() {
		AccountKey key=candidate(1);
		fill(1);
		Object route=manager.getConnections().get(key);
		for (int i=0; i<10; i++) {
			now.addAndGet(LatticePropagatorConfig.DEFAULT_ROOT_ANNOUNCEMENT_INTERVAL+5_000);
			manager.maintainConnections();
			manager.received(key,route);
		}
		assertTrue(manager.probes.isEmpty());
	}

	/** A configured keep-alive decides when a quiet route is probed. */
	@Test public void testConfiguredKeepAliveProbesAQuietRoute() {
		manager.setKeepAlive(5_000);
		AccountKey key=candidate(1);
		fill(1);
		Object route=manager.getConnections().get(key);
		now.addAndGet(4_999);
		manager.maintainConnections();
		assertTrue(manager.probes.isEmpty());
		now.incrementAndGet();
		manager.maintainConnections();
		assertNotNull(manager.probes.get(route));
	}

	/** A failed dial and a failed identity challenge are each reported for their peer. */
	@Test public void testFailureHandlerReportsFailedDialsAndChallenges() {
		List<AccountKey> failed=new ArrayList<>();
		manager.setContactHandlers(null,failed::add);
		manager.setKeyPair(AKeyPair.generate());
		AccountKey refused=candidate(1);
		manager.maintainConnections();
		manager.dials.remove(refused).completeExceptionally(new IllegalStateException("refused"));
		assertEquals(List.of(refused),failed);

		AccountKey challenged=candidate(2);
		manager.maintainConnections();
		manager.dials.remove(challenged).complete(new UnverifiedPeer(challenged));
		now.addAndGet(LatticeConnectionManager.ADMISSION_TIMEOUT_MS);
		manager.maintainConnections();
		assertEquals(List.of(refused,challenged),failed);
	}

	/** An authenticated route that stops answering is reported as a failure. */
	@Test public void testFailureHandlerReportsARouteThatStopsAnswering() {
		List<AccountKey> failed=new ArrayList<>();
		manager.setContactHandlers(null,failed::add);
		AccountKey key=candidate(1);
		fill(1);
		manager.respond=false;
		now.addAndGet(KEEP_ALIVE);
		manager.maintainConnections();
		now.addAndGet(LatticeConnectionManager.PROBE_TIMEOUT_MS);
		manager.maintainConnections();
		assertEquals(List.of(key),failed);
	}

	/**
	 * Maintenance running while addPeer admits a supplied connection must not dial
	 * the same peer: the dialled connection would replace the supplied one.
	 */
	@Test public void testSuppliedConnectionIsNotDialledWhileAdmitted() throws Exception {
		AccountKey key=AKeyPair.createSeeded(806).getAccountKey();
		StubPeer supplied=new StubPeer(key) {
			boolean checked;
			// addPeer checks the connection before installing it: run maintenance in that gap
			@Override public boolean isConnected() {
				if (!checked) {
					checked=true;
					manager.maintainConnections();
				}
				return super.isConnected();
			}
			@Override public InetSocketAddress getHostAddress() {
				return new InetSocketAddress("localhost",1);
			}
		};

		CompletableFuture<Convex> admitted=manager.addPeer(key,supplied);
		assertTrue(manager.dials.isEmpty(),"no second connection is dialled");
		assertSame(supplied,admitted.getNow(null));
		assertSame(supplied,manager.getConnection(key));
		manager.maintainConnections();
		assertTrue(manager.dials.isEmpty(),"an admitted peer is not dialled");
	}

	/** A maintenance pass during the final write must not retire the route and discard it (#778). */
	@Test public void testCloseKeepsRoutesOpenUntilWritten() throws Exception {
		manager.setPeerTargets(1,0);
		candidate(1);
		fill(1);
		StubPeer peer=(StubPeer)manager.getConnections().values().iterator().next();
		manager.setPeerTargets(0,0); // the next pass would retire this route

		CompletableFuture<Void> closing=CompletableFuture.runAsync(() -> manager.close(60_000));
		try {
			peer.flushRequested.get(5,TimeUnit.SECONDS);
			manager.maintainConnections();
			assertTrue(peer.isConnected(),"no route is retired while close waits for its messages");
			peer.written.complete(null);
			closing.get(5,TimeUnit.SECONDS);
			assertFalse(peer.isConnected());
		} finally {
			// Lets a close still waiting for the write end now, not at its 60 second timeout
			peer.written.complete(null);
		}
	}

	/** A route that never finishes writing is closed at the timeout. */
	@Test public void testCloseStopsWaitingAtTimeout() {
		candidate(1);
		fill(1);
		StubPeer peer=(StubPeer)manager.getConnections().values().iterator().next();
		manager.close(1);
		assertTrue(peer.flushRequested.isDone());
		assertFalse(peer.isConnected());
	}

	/** close() closes routes without waiting for their messages. */
	@Test public void testCloseWithoutTimeoutDoesNotWait() {
		candidate(1);
		fill(1);
		StubPeer peer=(StubPeer)manager.getConnections().values().iterator().next();
		manager.close();
		assertFalse(peer.flushRequested.isDone());
		assertFalse(peer.isConnected());
	}

	private static final URI ENDPOINT=URI.create("tcp://localhost:1");

	/** A node known only by its endpoint is admitted under the key it proves, then is explicit intent there. */
	@Test public void testEndpointPeerIsAdmittedUnderTheKeyItProves() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		AccountKey remote=AKeyPair.createSeeded(201).getAccountKey();
		CompletableFuture<Convex> connecting=manager.connectPeer(ENDPOINT);
		assertFalse(connecting.isDone());
		manager.maintainConnections();
		IdentifyingPeer peer=new IdentifyingPeer(remote);
		manager.endpointDials.remove(ENDPOINT).complete(peer);

		assertSame(peer,connecting.getNow(null));
		assertEquals(Arrays.asList(null,remote),peer.challengedFor,
			"challenged for no key, then naming the key it proved");
		assertEquals(remote,peer.getVerifiedPeer());
		assertSame(peer,manager.getConnection(remote));
		assertTrue(manager.getAuthenticatedRouteKeys().contains(remote));
		assertEquals(Vectors.of(Strings.create(ENDPOINT.toString())),manager.getDesiredPeers().get(remote).transports);
		manager.maintainConnections();
		assertTrue(manager.endpointDials.isEmpty(),"the endpoint is not dialled again");
		assertTrue(manager.dials.isEmpty(),"the admitted peer is not dialled again");
	}

	/** An unreachable endpoint is retried after a backoff, and fails once its few attempts run out. */
	@Test public void testEndpointAttemptsRunOutQuickly() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		CompletableFuture<Convex> connecting=manager.connectPeer(ENDPOINT);
		for (int attempt=1;attempt<=LatticeConnectionManager.MAX_ENDPOINT_ATTEMPTS;attempt++) {
			manager.maintainConnections();
			assertFalse(connecting.isDone());
			manager.endpointDials.remove(ENDPOINT).completeExceptionally(new java.net.ConnectException("Connection refused"));
			manager.maintainConnections();
			assertTrue(manager.endpointDials.isEmpty(),"a failed attempt waits for its backoff");
			now.addAndGet(LatticeConnectionManager.MAX_BACKOFF_MS);
		}
		Throwable failure=failure(connecting);
		assertInstanceOf(PeerConnectionException.class,failure);
		assertFalse(failure instanceof PeerRefusedException,"unreachable, not refused");
		assertInstanceOf(java.net.ConnectException.class,failure.getCause(),"the network error is kept");
		manager.maintainConnections();
		assertTrue(manager.endpointDials.isEmpty(),"the intent is dropped");
		assertTrue(manager.getDesiredPeers().isEmpty());
	}

	/** The error a failed future reports to a caller. */
	private static Throwable failure(CompletableFuture<?> future) {
		return assertThrows(CompletionException.class,future::join).getCause();
	}

	/** A node that proves no key, as one refusing the challenge does, is never admitted. */
	@Test public void testEndpointThatProvesNoKeyIsNotAdmitted() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		CompletableFuture<Convex> connecting=manager.connectPeer(ENDPOINT);
		for (int attempt=1;attempt<=LatticeConnectionManager.MAX_ENDPOINT_ATTEMPTS;attempt++) {
			manager.maintainConnections();
			IdentifyingPeer refusing=new IdentifyingPeer(null);
			manager.endpointDials.remove(ENDPOINT).complete(refusing);
			assertFalse(refusing.isConnected(),"the client that proved nothing is closed");
			now.addAndGet(LatticeConnectionManager.MAX_BACKOFF_MS);
		}
		assertInstanceOf(PeerRefusedException.class,failure(connecting));
		assertEquals(0,manager.getConnectionCount());
		assertTrue(manager.getDesiredPeers().isEmpty());
	}

	/** A node whose challenge reply proves it misbehaved, as a forged signature does, is refused with that evidence. */
	@Test public void testEndpointWithForgedChallengeReplyIsRefused() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		AccountKey claimed=AKeyPair.createSeeded(201).getAccountKey();
		CompletableFuture<Convex> connecting=manager.connectPeer(ENDPOINT);
		for (int attempt=1;attempt<=LatticeConnectionManager.MAX_ENDPOINT_ATTEMPTS;attempt++) {
			manager.maintainConnections();
			ForgingPeer forging=new ForgingPeer(claimed);
			manager.endpointDials.remove(ENDPOINT).complete(forging);
			assertFalse(forging.isConnected(),"the client that sent a forged reply is closed");
			now.addAndGet(LatticeConnectionManager.MAX_BACKOFF_MS);
		}
		Throwable failure=failure(connecting);
		assertInstanceOf(PeerRefusedException.class,failure);
		assertTrue(causedBy(failure,BadSignatureException.class),"the forged reply is the cause");
		assertNull(manager.getConnection(claimed));
	}

	/** A peer offered for admission whose challenge reply is forged is refused with that evidence. */
	@Test public void testAdmissionWithForgedChallengeReplyIsRefused() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		AccountKey key=AKeyPair.createSeeded(201).getAccountKey();
		ForgingPeer forging=new ForgingPeer(key);
		Throwable failure=failure(manager.addPeer(key,forging));
		assertInstanceOf(PeerRefusedException.class,failure);
		assertTrue(causedBy(failure,BadSignatureException.class),"the forged reply is the cause");
		assertFalse(forging.isConnected());
		assertNull(manager.getConnection(key));
	}

	/** Whether the failure or any of its causes is of the given type. */
	private static boolean causedBy(Throwable failure,Class<? extends Throwable> type) {
		for (Throwable t=failure;t!=null;t=t.getCause()) {
			if (type.isInstance(t)) return true;
		}
		return false;
	}

	/** A node that proves its key but drops before admission fails the caller and leaves nothing to dial. */
	@Test public void testEndpointDroppedBeforeAdmissionLeavesNoIntent() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		AccountKey remote=AKeyPair.createSeeded(201).getAccountKey();
		CompletableFuture<Convex> connecting=manager.connectPeer(ENDPOINT);
		manager.maintainConnections();
		IdentifyingPeer dropping=new IdentifyingPeer(remote) {
			@Override public CompletableFuture<AccountKey> verifyPeer(AccountKey expected,ACell context) {
				CompletableFuture<AccountKey> proved=super.verifyPeer(expected,context);
				close();
				return proved;
			}
		};
		manager.endpointDials.remove(ENDPOINT).complete(dropping);
		Throwable failure=failure(connecting);
		assertInstanceOf(PeerConnectionException.class,failure);
		assertFalse(failure instanceof PeerRefusedException,"dropped, not refused");
		assertFalse(manager.getDesiredPeers().containsKey(remote));
		manager.maintainConnections();
		assertTrue(manager.dials.isEmpty(),"nothing is left to dial");
	}

	/** An endpoint that turns out to be this node fails at once. */
	@Test public void testEndpointThatIsThisNodeIsRefused() {
		AKeyPair own=AKeyPair.createSeeded(200);
		manager.setKeyPair(own);
		CompletableFuture<Convex> connecting=manager.connectPeer(ENDPOINT);
		manager.maintainConnections();
		IdentifyingPeer self=new IdentifyingPeer(own.getAccountKey());
		manager.endpointDials.remove(ENDPOINT).complete(self);
		assertInstanceOf(PeerRefusedException.class,failure(connecting));
		assertFalse(self.isConnected());
		assertNull(manager.getConnection(own.getAccountKey()));
		assertTrue(manager.getDesiredPeers().isEmpty());
	}

	/**
	 * Without a key of its own the manager cannot challenge, so it refuses at once, as for
	 * an unknown transport: misuse, reported unchecked, not as a connection failure.
	 */
	@Test public void testEndpointNeedsAKeyPairAndATransport() {
		assertInstanceOf(IllegalStateException.class,failure(manager.connectPeer(ENDPOINT)));
		manager.setKeyPair(AKeyPair.createSeeded(200));
		assertInstanceOf(IllegalArgumentException.class,failure(manager.connectPeer(URI.create("https://localhost:1"))));
		manager.maintainConnections();
		assertTrue(manager.endpointDials.isEmpty());
	}

	/** Closing abandons a waiting endpoint, and a client opened after close is closed, not admitted. */
	@Test public void testCloseFailsEndpointIntents() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		CompletableFuture<Convex> connecting=manager.connectPeer(ENDPOINT);
		manager.maintainConnections();
		CompletableFuture<Convex> inFlight=manager.endpointDials.remove(ENDPOINT);
		manager.close();
		assertTrue(connecting.isCancelled());
		assertTrue(manager.connectPeer(ENDPOINT).isCancelled(),"a closed manager abandons a new attempt");
		IdentifyingPeer late=new IdentifyingPeer(AKeyPair.createSeeded(201).getAccountKey());
		inFlight.complete(late);
		assertFalse(late.isConnected());
		assertEquals(0,manager.getConnectionCount());
	}

	/** A client still answering its challenge closes with the manager, not when the challenge times out. */
	@Test public void testCloseClosesAClientBeingIdentified() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		CompletableFuture<Convex> connecting=manager.connectPeer(ENDPOINT);
		manager.maintainConnections();
		UnverifiedPeer challenged=new UnverifiedPeer(AKeyPair.createSeeded(201).getAccountKey());
		manager.endpointDials.remove(ENDPOINT).complete(challenged);
		assertTrue(challenged.isConnected(),"waiting for its challenge to be answered");
		manager.close();
		assertTrue(connecting.isCancelled());
		assertFalse(challenged.isConnected());
	}

	/** Closing interrupts a probe running on a worker, and returns once the worker has ended. */
	@Test public void testCloseWaitsForAWorker() throws Exception {
		AccountKey key=candidate(1);
		StubInbound inbound=new StubInbound();
		inbound.setTrustedKey(key);
		Thread closer=Thread.currentThread();
		CountDownLatch started=new CountDownLatch(1);
		AtomicBoolean closeReturned=new AtomicBoolean();
		AtomicBoolean ended=new AtomicBoolean();
		manager.setInboundProbe(connection -> {
			started.countDown();
			try {
				new CountDownLatch(1).await();
			} catch (InterruptedException e) {
				// Ends only once the close waits for it, so a close that does not wait finds it running
				while (closer.getState()!=Thread.State.TIMED_WAITING && !closeReturned.get()) Thread.onSpinWait();
			}
			ended.set(true);
			return new CompletableFuture<>();
		},AConnection::close);
		manager.workerProbes=true;
		manager.upgradeInboundConnection(inbound);
		now.addAndGet(KEEP_ALIVE);
		manager.maintainConnections();
		assertTrue(started.await(5,TimeUnit.SECONDS));
		manager.close();
		boolean waited=ended.get();
		closeReturned.set(true);
		assertTrue(waited,"the worker ended before close returned");
	}

	private static PeerTarget target(List<AccountKey> keys,String... endpoints) {
		AVector<AString> uris=Vectors.empty();
		for (String endpoint:endpoints) uris=uris.conj(Strings.create(endpoint));
		AVector<AccountKey> keyVector=Vectors.create(keys);
		return new PeerTarget(Strings.create("test peer"),keyVector,uris);
	}

	/** A target naming one key is challenged for it alone, then held: kept, but never given an address or redialled. */
	@Test public void testTargetPeerIsHeldUntilItsRouteGoes() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		AccountKey remote=AKeyPair.createSeeded(201).getAccountKey();
		CompletableFuture<Convex> connecting=manager.connectPeer(target(List.of(remote),"tcp://localhost:1"));
		manager.maintainConnections();
		IdentifyingPeer peer=new IdentifyingPeer(remote);
		manager.endpointDials.remove(ENDPOINT).complete(peer);

		assertSame(peer,connecting.getNow(null));
		assertEquals(List.of(remote),peer.challengedFor,"challenged once, naming the key");
		assertSame(peer,manager.getConnection(remote));
		assertNull(manager.getDesiredPeers().get(remote).transports,"nothing to redial");
		CompletableFuture<Void> gone=manager.whenDisconnected(remote);
		assertFalse(gone.isDone());

		assertTrue(manager.updateDiscoveredPeer(remote,Vectors.of(Strings.create("tcp://localhost:2")),5));
		assertNull(manager.getDesiredPeers().get(remote).transports,"discovery gives a held peer no address");
		manager.maintainConnections();
		assertSame(peer,manager.getConnection(remote),"held, not trimmed");

		peer.close();
		manager.maintainConnections();
		assertTrue(gone.isDone());
		assertFalse(manager.getDesiredPeers().containsKey(remote),"forgotten once its route has gone");
		now.addAndGet(LatticeConnectionManager.MAX_BACKOFF_MS);
		manager.maintainConnections();
		assertTrue(manager.dials.isEmpty() && manager.endpointDials.isEmpty(),"not redialled");
	}

	/** An endpoint is dialled as the operator's own unless its target says it was located for the peer. */
	@Test public void testOnlyALocatedTargetIsDialledAsAFoundAddress() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		AVector<AccountKey> keys=Vectors.of(AKeyPair.createSeeded(201).getAccountKey());
		URI written=URI.create("tcp://localhost:1"),found=URI.create("tcp://localhost:2"),bare=URI.create("tcp://localhost:3");
		manager.connectPeer(new PeerTarget(Strings.create("written"),keys,Vectors.of(Strings.create(written.toString()))));
		manager.connectPeer(new PeerTarget(Strings.create("found"),keys,Vectors.of(Strings.create(found.toString())),true));
		manager.connectPeer(bare);
		manager.maintainConnections();
		assertEquals(Map.of(written,false,found,true,bare,false),manager.located);
	}

	/** A target listing several keys learns the key first and admits only one it lists. */
	@Test public void testTargetAdmitsOnlyAKeyItLists() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		AccountKey listed=AKeyPair.createSeeded(201).getAccountKey();
		AccountKey rotated=AKeyPair.createSeeded(202).getAccountKey();
		AccountKey stranger=AKeyPair.createSeeded(203).getAccountKey();

		CompletableFuture<Convex> refused=manager.connectPeer(target(List.of(listed,rotated),"tcp://localhost:1"));
		for (int attempt=1;attempt<=LatticeConnectionManager.MAX_ENDPOINT_ATTEMPTS;attempt++) {
			manager.maintainConnections();
			IdentifyingPeer other=new IdentifyingPeer(stranger);
			manager.endpointDials.remove(ENDPOINT).complete(other);
			assertFalse(other.isConnected(),"a node proving an unlisted key is closed");
			now.addAndGet(LatticeConnectionManager.MAX_BACKOFF_MS);
		}
		assertTrue(refused.isCompletedExceptionally());
		assertNull(manager.getConnection(stranger));

		CompletableFuture<Convex> admitted=manager.connectPeer(target(List.of(listed,rotated),"tcp://localhost:1"));
		manager.maintainConnections();
		IdentifyingPeer peer=new IdentifyingPeer(rotated);
		manager.endpointDials.remove(ENDPOINT).complete(peer);
		assertSame(peer,admitted.getNow(null));
		assertEquals(Arrays.asList(null,rotated),peer.challengedFor);
	}

	/** A target's endpoints are tried in turn, each at least once, before it fails. */
	@Test public void testTargetTriesEachEndpointInTurn() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		AccountKey remote=AKeyPair.createSeeded(201).getAccountKey();
		URI second=URI.create("tls://localhost:2");
		CompletableFuture<Convex> connecting=manager.connectPeer(target(List.of(remote),
			"tcp://localhost:1","wss://localhost/x","tls://localhost:2"));
		List<URI> dialled=new ArrayList<>();
		for (int attempt=1;attempt<=LatticeConnectionManager.MAX_ENDPOINT_ATTEMPTS;attempt++) {
			manager.maintainConnections();
			URI endpoint=manager.endpointDials.keySet().iterator().next();
			dialled.add(endpoint);
			manager.endpointDials.remove(endpoint).completeExceptionally(new java.net.ConnectException("Connection refused"));
			now.addAndGet(LatticeConnectionManager.MAX_BACKOFF_MS);
		}
		assertEquals(List.of(ENDPOINT,second,ENDPOINT),dialled,"an unsupported transport is skipped");
		assertTrue(connecting.isCompletedExceptionally());
		assertTrue(manager.getDesiredPeers().isEmpty());
	}

	/** A peer already desired intent keeps it when admitted from a target, and is redialled after its route goes. */
	@Test public void testDesiredPeerAdmittedFromATargetIsStillRedialled() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		AccountKey remote=AKeyPair.createSeeded(201).getAccountKey();
		manager.addPeer(remote,new InetSocketAddress("localhost",3));
		manager.maintainConnections();
		manager.dials.remove(remote).completeExceptionally(new java.net.ConnectException("Connection refused"));

		CompletableFuture<Convex> connecting=manager.connectPeer(target(List.of(remote),"tcp://localhost:1"));
		manager.maintainConnections();
		IdentifyingPeer peer=new IdentifyingPeer(remote);
		manager.endpointDials.remove(ENDPOINT).complete(peer);
		assertSame(peer,connecting.getNow(null));
		assertEquals(Vectors.of(Strings.create("tcp://localhost:3")),manager.getDesiredPeers().get(remote).transports);

		peer.close();
		manager.maintainConnections();
		now.addAndGet(LatticeConnectionManager.MAX_BACKOFF_MS);
		manager.maintainConnections();
		assertTrue(manager.dials.containsKey(remote),"desired intent is redialled");
	}

	/** Cancelling abandons a target, and a node opened for it meanwhile is closed, not admitted. */
	@Test public void testCancellingATargetAbandonsIt() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		AccountKey remote=AKeyPair.createSeeded(201).getAccountKey();
		CompletableFuture<Convex> early=manager.connectPeer(target(List.of(remote),"tcp://localhost:1"));
		early.cancel(false);
		manager.maintainConnections();
		assertTrue(manager.endpointDials.isEmpty());

		CompletableFuture<Convex> late=manager.connectPeer(target(List.of(remote),"tcp://localhost:1"));
		manager.maintainConnections();
		CompletableFuture<Convex> inFlight=manager.endpointDials.remove(ENDPOINT);
		late.cancel(false);
		IdentifyingPeer peer=new IdentifyingPeer(remote);
		inFlight.complete(peer);
		assertFalse(peer.isConnected());
		assertNull(manager.getConnection(remote));
		assertTrue(manager.getDesiredPeers().isEmpty());
	}

	/** A target with nowhere this node can dial, or naming only this node, fails at once. */
	@Test public void testTargetThatCannotBeDialledOrIsThisNodeFails() {
		AKeyPair own=AKeyPair.createSeeded(200);
		manager.setKeyPair(own);
		assertTrue(manager.connectPeer(target(List.of(),"wss://localhost/x")).isCompletedExceptionally());
		assertTrue(manager.connectPeer(target(List.of(own.getAccountKey()),"tcp://localhost:1")).isCompletedExceptionally());
		manager.maintainConnections();
		assertTrue(manager.endpointDials.isEmpty());
	}

	/** Waiting for a route to go completes at once without one, on release, and on close. */
	@Test public void testWhenDisconnectedCompletesOnReleaseAndClose() {
		manager.setKeyPair(AKeyPair.createSeeded(200));
		assertTrue(manager.whenDisconnected(AKeyPair.createSeeded(209).getAccountKey()).isDone());

		AccountKey released=AKeyPair.createSeeded(201).getAccountKey();
		AccountKey kept=AKeyPair.createSeeded(202).getAccountKey();
		for (AccountKey key:List.of(released,kept)) {
			manager.connectPeer(target(List.of(key),"tcp://localhost:1"));
			manager.maintainConnections();
			manager.endpointDials.remove(ENDPOINT).complete(new IdentifyingPeer(key));
		}
		CompletableFuture<Void> releasedGone=manager.whenDisconnected(released);
		CompletableFuture<Void> keptGone=manager.whenDisconnected(kept);
		manager.releasePeer(released);
		manager.maintainConnections();
		assertTrue(releasedGone.isDone());
		assertFalse(manager.getDesiredPeers().containsKey(released));
		assertFalse(keptGone.isDone());
		manager.close();
		assertTrue(keptGone.isDone());
	}

	/** close(timeout) waits for upgraded inbound routes to finish writing before revoking them (#787). */
	@Test public void testCloseWaitsForUpgradedInboundRouteFlush() throws Exception {
		AccountKey key=AKeyPair.createSeeded(7871).getAccountKey();
		FlushableStubInbound inbound=new FlushableStubInbound();
		inbound.setTrustedKey(key);
		assertSame(inbound,manager.upgradeInboundConnection(inbound).join());

		CompletableFuture<Void> closing=CompletableFuture.runAsync(() -> manager.close(60_000));
		inbound.flushRequested.get(5,TimeUnit.SECONDS);
		assertFalse(closing.isDone(),"close waits for upgraded inbound route flush");
		assertSame(inbound,manager.getUpgradedInboundConnection(key));
		inbound.written.complete(null);
		closing.get(5,TimeUnit.SECONDS);
		assertNull(manager.getUpgradedInboundConnection(key));
		assertFalse(inbound.isClosed(),"manager revokes logical route without closing listener-owned socket");
	}

	/** An upgraded inbound route that never finishes writing does not block close past the timeout (#787). */
	@Test public void testCloseStopsWaitingForStalledUpgradedInboundRoute() {
		AccountKey key=AKeyPair.createSeeded(7872).getAccountKey();
		FlushableStubInbound inbound=new FlushableStubInbound();
		inbound.setTrustedKey(key);
		assertSame(inbound,manager.upgradeInboundConnection(inbound).join());

		manager.close(1);
		assertTrue(inbound.flushRequested.isDone());
		assertNull(manager.getUpgradedInboundConnection(key));
	}

	private static class TestManager extends LatticeConnectionManager {
		final Map<AccountKey,CompletableFuture<Convex>> dials=new LinkedHashMap<>();
		final Map<URI,CompletableFuture<Convex>> endpointDials=new LinkedHashMap<>();
		/** Whether each endpoint was last dialled as one located for its peer, not written by the operator. */
		final Map<URI,Boolean> located=new HashMap<>();
		/** The endpoint each peer was last dialled at. */
		final Map<AccountKey,URI> dialled=new HashMap<>();
		final Map<Object,CompletableFuture<Void>> probes=new HashMap<>();
		int openCount;
		boolean respond=true;
		/** Probes run as the manager runs them, on its workers. */
		boolean workerProbes;
		TestManager(AtomicLong now) { super(new MemoryStore(),now::get); }
		@Override CompletableFuture<Convex> openPeer(DesiredPeer peer) {
			openCount++;
			CompletableFuture<Convex> future=new CompletableFuture<>();
			dialled.put(peer.peerKey,resolveTransport(peer));
			dials.put(peer.peerKey,future);
			return future;
		}
		@Override CompletableFuture<Convex> openEndpoint(URI endpoint,boolean located) {
			this.located.put(endpoint,located);
			CompletableFuture<Convex> future=new CompletableFuture<>();
			endpointDials.put(endpoint,future);
			return future;
		}
		@Override CompletableFuture<?> probePeer(Object route) {
			if (workerProbes) return super.probePeer(route);
			CompletableFuture<Void> future=new CompletableFuture<>();
			probes.put(route,future);
			if (respond) future.complete(null);
			return future;
		}
		void completeDials() {
			for (var entry:new ArrayList<>(dials.entrySet())) {
				dials.remove(entry.getKey());
				entry.getValue().complete(new StubPeer(entry.getKey()));
			}
		}
	}

	private static class StubPeer extends Convex {
		volatile boolean connected=true;
		final CompletableFuture<Void> flushRequested=new CompletableFuture<>();
		final CompletableFuture<Void> written=new CompletableFuture<>();
		StubPeer(AccountKey key) { super(null,null); setVerifiedPeer(key); }
		@Override public boolean isConnected() { return connected; }
		@Override public boolean trySend(Message message) { return connected; }
		@Override public CompletableFuture<Void> flushOutbound() {
			flushRequested.complete(null);
			return written;
		}
		@Override public void close() { connected=false; }
		@Override public void reconnect() { connected=true; }
		@Override public InetSocketAddress getHostAddress() { return null; }
		@Override public String toString() { return "Policy test peer"; }
		@Override public CompletableFuture<Result> transact(SignedData<ATransaction> tx) { throw new UnsupportedOperationException(); }
		@Override public CompletableFuture<Result> messageRaw(Blob message) { throw new UnsupportedOperationException(); }
		@Override public CompletableFuture<Result> message(Message message) { throw new UnsupportedOperationException(); }
		@Override public <T extends ACell> CompletableFuture<T> acquire(Hash hash,AStore store) { throw new UnsupportedOperationException(); }
		@Override public CompletableFuture<Result> requestStatus() { throw new UnsupportedOperationException(); }
		@Override protected CompletableFuture<Result> sendChallenge(SignedData<ACell> data) { throw new UnsupportedOperationException(); }
		@Override public CompletableFuture<Result> query(ACell query,Address address) { throw new UnsupportedOperationException(); }
	}

	private static class StubInbound extends AConnection {
		boolean closed;
		// No wire decoding or buffering in this policy-only test double.
		@Override public void setMaxMessageLength(int limit) {}
		@Override public boolean sendMessage(Message message) { return !closed; }
		@Override public boolean trySendMessage(Message message) { return !closed; }
		@Override public InetSocketAddress getRemoteAddress() { return null; }
		@Override public boolean isClosed() { return closed; }
		@Override public void close() { closed=true; }
		@Override public long getReceivedCount() { return 0; }
	}

	private static class FlushableStubInbound extends StubInbound {
		final CompletableFuture<Void> flushRequested=new CompletableFuture<>();
		final CompletableFuture<Void> written=new CompletableFuture<>();
		@Override public CompletableFuture<Void> flushOutbound() {
			flushRequested.complete(null);
			return written;
		}
	}

	private static class ConnectedStubPeer extends ConvexRemote {
		ConnectedStubPeer(AccountKey key,AConnection physical) {
			super(null,null);
			setConnection(physical);
			setVerifiedPeer(key);
		}
	}

	/** A newly opened client proving the given key, or none, to a challenge naming no key or that key. */
	private static class IdentifyingPeer extends StubPeer {
		final AccountKey proves;
		final List<AccountKey> challengedFor=new ArrayList<>();
		IdentifyingPeer(AccountKey proves) { super(proves); setVerifiedPeer(null); this.proves=proves; }
		@Override public CompletableFuture<AccountKey> verifyPeer(AccountKey expected,ACell context) {
			challengedFor.add(expected);
			AccountKey proved=(expected==null || expected.equals(proves)) ? proves : null;
			if (proved!=null) setVerifiedPeer(proved);
			return CompletableFuture.completedFuture(proved);
		}
	}

	/** A newly opened client whose challenge reply has a forged signature, as its verification reports. */
	private static class ForgingPeer extends IdentifyingPeer {
		ForgingPeer(AccountKey claims) { super(claims); }
		@Override public CompletableFuture<AccountKey> verifyPeer(AccountKey expected,ACell context) {
			return CompletableFuture.failedFuture(new CompletionException(
				new BadSignatureException("Challenge response signature does not verify",null)));
		}
	}

	private static class UnverifiedPeer extends StubPeer {
		UnverifiedPeer(AccountKey key) { super(key); setVerifiedPeer(null); }
		@Override public CompletableFuture<AccountKey> verifyPeer(AccountKey expected,ACell context) {
			return new CompletableFuture<>();
		}
	}
}
