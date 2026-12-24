package convex.peer;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import convex.api.Convex;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.cvm.Migrations;
import convex.core.data.Keyword;
import convex.core.data.prim.CVMLong;
import convex.core.init.Init;
import convex.core.store.MemoryStore;
import convex.net.impl.nio.NIOServer;

@Timeout(20)
class EmbeddedPeerTest {
	private final AKeyPair key=AKeyPair.generate();

	private HashMap<Keyword,Object> config(MemoryStore store) {
		var config=new HashMap<Keyword,Object>();
		config.put(Keywords.KEYPAIR,key);
		config.put(Keywords.STATE,Migrations.applyAll(Init.createState(List.of(key.getAccountKey()))));
		config.put(Keywords.STORE,store);
		config.put(Keywords.PORT,Config.NO_LISTENER);
		config.put(Keywords.AUTO_MANAGE,false);
		config.put(Keywords.OUTGOING_CONNECTIONS,0);
		return config;
	}

	@Test
	void localClientsCanQueryAndTransactWithoutAListener() throws Exception {
		try (var store=new MemoryStore()) {
			var server=API.launchPeer(config(store));
			try (server; var reader=Convex.connect(server); var writer=Convex.connect(server,Init.GENESIS_ADDRESS,key)) {
				server.launch(); // idempotent
				assertTrue(server.isLive());
				assertNull(server.getPort());
				assertNull(server.getTLSPort());
				assertNull(server.getHostAddress());
				assertEquals(0,server.getInboundConnectionCount());
				assertNull(reader.getKeyPair());
				assertNull(reader.getAddress());
				assertEquals(CVMLong.create(3),reader.querySync("(+ 1 2)").getValue());
				var result=writer.transactSync("*address*");
				assertFalse(result.isError(),result::toString);
				assertEquals(Init.GENESIS_ADDRESS,result.getValue());
			}
			server.waitForShutdown();
			assertFalse(server.isRunning());
			assertThrows(LaunchException.class,server::launch);
		}
	}

	@Test
	void rejectConflictingOrInvalidListenerOptions() throws Exception {
		try (var store=new MemoryStore()) {
			var config=config(store);
			config.put(Config.TLS_PORT,0);
			assertThrows(LaunchException.class,() -> API.launchPeer(config));
			config.remove(Config.TLS_PORT);
			config.put(Keywords.PORT,-2);
			assertThrows(LaunchException.class,() -> API.launchPeer(config));
			config.put(Keywords.PORT,0);
			config.put(Keywords.BIND_ADDRESS,"invalid address");
			assertThrows(LaunchException.class,() -> API.launchPeer(config));
		}
	}

	@Test
	void listenerFreePeerCanUseAnExplicitOutboundConnection() throws Exception {
		try (var store=new MemoryStore(); var other=new MemoryStore()) {
			var listener=config(store);
			listener.put(Keywords.PORT,0);
			listener.put(Keywords.BIND_ADDRESS,"127.0.0.1");
			var client=config(other);
			var otherKey=AKeyPair.generate();
			client.put(Keywords.KEYPAIR,otherKey);
			var genesis=Migrations.applyAll(Init.createState(List.of(key.getAccountKey(),otherKey.getAccountKey())));
			listener.put(Keywords.STATE,genesis);
			client.put(Keywords.STATE,genesis);
			try (var server=API.launchPeer(listener); var outbound=API.launchPeer(client)) {
				assertTrue(server.getPort()>0);
				assertEquals("127.0.0.1",server.getHostAddress().getAddress().getHostAddress());
				var connection=outbound.getConnectionManager().connectToPeer(server.getHostAddress())
					.get(5,TimeUnit.SECONDS);
				assertEquals(key.getAccountKey(),connection.getVerifiedPeer());
				assertEquals(CVMLong.create(3),connection.querySync("(+ 1 2)").getValue());
				assertNull(outbound.getHostAddress());
				assertEquals(0,outbound.getInboundConnectionCount());
			}
		}
	}

	@Test
	void nioAlsoHonoursExplicitLoopback() throws Exception {
		try (var store=new MemoryStore(); var server=API.launchPeer(config(store)); var nio=NIOServer.create(server)) {
			var address=InetAddress.getByName("127.0.0.1");
			nio.setBindAddress(address);
			nio.setPort(0);
			nio.launch();
			assertEquals(address,nio.getHostAddress().getAddress());
			assertTrue(nio.getPort()>0);
		}
	}
}
