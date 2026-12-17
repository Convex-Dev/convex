package convex.node;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import convex.core.message.LocalConnection;
import convex.core.message.Message;
import convex.core.store.MemoryStore;

public class LatticeProtocolEndpointTest {

	/** A closed endpoint turns away a new connection and does not keep it. */
	@Test
	public void testClosedEndpointTurnsAwayConnections() throws Exception {
		var config=LatticePropagatorConfig.create();
		var group=new LatticePropagator(new MemoryStore(),config);
		var connection=LocalConnection.createPair(message -> true,message -> true);
		var endpoint=new LatticeProtocolEndpoint(group,null,config);
		endpoint.start();
		endpoint.close();

		assertThrows(IllegalStateException.class,() -> endpoint.attachInbound(connection));
		assertFalse(endpoint.ownsInbound(connection),"a connection turned away is not kept");
	}

	/** stopIngress rejects late messages and new attachments while leaving established sockets open (#787). */
	@Test
	public void testStopIngressLeavesEstablishedConnectionsOpenUntilClosed() throws Exception {
		var config=LatticePropagatorConfig.create();
		var group=new LatticePropagator(new MemoryStore(),config);
		var existing=LocalConnection.createPair(message -> true,message -> true);
		var late=LocalConnection.createPair(message -> true,message -> true);
		var endpoint=new LatticeProtocolEndpoint(group,null,config);
		endpoint.start();
		endpoint.attachInbound(existing);

		endpoint.stopIngress();
		assertFalse(existing.isClosed(),"established inbound socket stays open for final broadcast");
		assertTrue(endpoint.ownsInbound(existing));
		assertThrows(IllegalStateException.class,() -> endpoint.attachInbound(late));
		assertFalse(endpoint.ownsInbound(late));

		Message ping=Message.createPing(1L).withConnection(existing);
		var retry=endpoint.deliver(ping);
		assertNotNull(retry,"messages arriving after stopIngress are rejected");
		assertFalse(retry.test(ping));

		endpoint.closeInboundConnections();
		assertTrue(existing.isClosed(),"inbound socket closes once final broadcast phase ends");
		assertFalse(endpoint.ownsInbound(existing));
	}
}
