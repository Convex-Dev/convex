package convex.node;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.message.AConnection;
import convex.core.store.MemoryStore;
import convex.lattice.generic.MaxLattice;

/**
 * A group's sender policy ({@link InboundAdmission}) decides whether a value
 * arriving on it reaches the host: a refused value is not merged, and the
 * policy can change while the group runs.
 */
public class InboundAdmissionTest {

	@Test
	public void testRefusedValuesDoNotReachTheHost() throws Exception {
		var aliceKey=AKeyPair.generate();
		var bobKey=AKeyPair.generate();
		var aliceStore=new MemoryStore();
		var bobStore=new MemoryStore();
		var lattice=MaxLattice.create();
		var aliceGroup=new LatticePropagator(aliceStore,LatticePropagatorConfig.create());
		var bobGroup=new LatticePropagator(bobStore,LatticePropagatorConfig.create());
		aliceGroup.setTransportKeyPair(aliceKey);
		bobGroup.setTransportKeyPair(bobKey);

		var admit=new AtomicBoolean(true);
		var consulted=new AtomicInteger();
		var incoming=new CompletableFuture<AConnection>();
		aliceGroup.setInboundAdmission((connection,path) -> {
			consulted.incrementAndGet();
			assertNotNull(connection,"the policy is told which connection the value came over");
			return admit.get();
		});
		try (var alice=new NodeServer<>(RelayHost.open(lattice,aliceStore),NodeConfig.localNetwork());
			var bob=new NodeServer<>(RelayHost.open(lattice,bobStore),NodeConfig.port(-1));
			var listener=new LatticeListener(NodeConfig.localNetwork())) {
			alice.addPropagator(aliceGroup);
			bob.addPropagator(bobGroup);
			listener.registerPropagator(aliceGroup);
			listener.setSelector(connection -> { incoming.complete(connection); return aliceGroup; });
			alice.launch();
			bob.launch();
			listener.launch();

			// Bob dials Alice and proves who he is; his publications reach her over that connection
			aliceGroup.getConnectionManager().addPeer(bobKey.getAccountKey());
			bobGroup.getConnectionManager().connectPeer(aliceKey.getAccountKey(),
				new InetSocketAddress("localhost",listener.getPort())).get(5,TimeUnit.SECONDS);
			aliceGroup.authenticateInboundRoute(incoming.get(5,TimeUnit.SECONDS),bobKey.getAccountKey());
			aliceGroup.getConnectionManager().whenInboundConnectionUpgraded(bobKey.getAccountKey()).get(5,TimeUnit.SECONDS);

			publish(bob,1);
			assertTrue(eventually(() -> CVMLong.create(1).equals(alice.getLocalValue())),"an admitted value is merged");

			admit.set(false);
			int before=consulted.get();
			publish(bob,2);
			assertTrue(eventually(() -> consulted.get()>before),"the policy is asked about the next value");
			Thread.sleep(300);
			assertEquals(CVMLong.create(1),alice.getLocalValue(),"a refused value is not merged");

			admit.set(true);
			publish(bob,3);
			assertTrue(eventually(() -> CVMLong.create(3).equals(alice.getLocalValue())),"admitted again: merged");
		}
	}

	private static void publish(NodeServer<AInteger> node,long value) {
		node.getCursor().set(CVMLong.create(value));
		node.getHost().sync();
	}

	private static boolean eventually(java.util.function.BooleanSupplier condition) throws InterruptedException {
		long deadline=System.currentTimeMillis()+5000;
		while (System.currentTimeMillis()<deadline) {
			if (condition.getAsBoolean()) return true;
			Thread.sleep(20);
		}
		return condition.getAsBoolean();
	}
}
