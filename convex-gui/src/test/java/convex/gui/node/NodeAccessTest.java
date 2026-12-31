package convex.gui.node;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.Keyword;
import convex.core.data.prim.CVMBool;
import convex.net.PeerResolver;
import convex.node.NodeConfig;
import convex.p2p.P2PNode;
import convex.p2p.P2PNode.Inbound;

/** Letting other nodes connect to the application's node, kept in the settings in its folder. */
class NodeAccessTest {
	@RegisterExtension final TestNodes nodes=new TestNodes();

	private static <T> T get(CompletableFuture<T> future) throws Exception { return future.get(10,TimeUnit.SECONDS); }

	private static ACell state(AppNode app,Keyword field) { return app.access().state().get(field); }

	private static String address(AppNode app) { return state(app,NodeAccess.ADDRESS).toString(); }

	/** (NEVER: Windows can hold a closed store's mapping until GC.) */
	@Test void whatTheUserChoosesAppliesNowAndAtTheNextStart(@TempDir(cleanup=CleanupMode.NEVER) File folder) throws Exception {
		File file=new File(folder,AppNode.SETTINGS_FILE);
		AKeyPair key=AKeyPair.generate();
		Files.writeString(file.toPath(),"{keypair: '"+key.getSeed().toHexString()+"', maxNodeRecords: 77}");
		try (var app=AppNode.inFolder(folder)) {
			assertThrows(IllegalStateException.class,() -> app.access().listen(0,false),"The node has not started");
			P2PNode node=get(app.start());
			assertNull(state(app,NodeAccess.ADDRESS),"Off until turned on");
			assertEquals(Inbound.ALLOWED,node.getInbound());
			assertEquals(CVMBool.FALSE,state(app,NodeAccess.ANYONE));

			app.access().listen(0,false);
			assertTrue(node.getHostAddress().getAddress().isLoopbackAddress());
			assertEquals(CVMBool.FALSE,state(app,NodeAccess.EVERYWHERE));
			var name=PeerResolver.parse(address(app));
			assertEquals(node.getNodeKey(),name.key());
			assertEquals("localhost",name.uri().getHost());
			var refused=nodes.node().connect(name);
			assertThrows(ExecutionException.class,() -> get(refused));
			assertEquals("running, not connected to any other node. 1 node asks to connect",app.status().toString());
			P2PNode other=nodes.node();
			node.allow(other.getNodeKey());
			get(other.connect(name));
		}
		try (var app=AppNode.inFolder(folder)) {
			P2PNode node=get(app.start());
			assertTrue(node.getHostAddress().getAddress().isLoopbackAddress());
			app.access().serve(Inbound.ANYONE);
			assertEquals(CVMBool.TRUE,state(app,NodeAccess.ANYONE));
			get(nodes.node().connect(PeerResolver.parse(address(app))));

			app.access().stop();
			assertNull(state(app,NodeAccess.ADDRESS));
			app.access().listen(0,true);
			assertEquals(CVMBool.TRUE,state(app,NodeAccess.EVERYWHERE));
			get(nodes.node().connect(PeerResolver.parse(address(app))));
			app.access().stop();
		}
		try (var app=AppNode.inFolder(folder)) {
			P2PNode node=get(app.start());
			assertNull(node.getHostAddress());
			assertEquals(Inbound.ANYONE,node.getInbound());
			assertEquals(key.getAccountKey(),node.getNodeKey());
			assertEquals("77",new NodeSettings(file).read().get(P2PNode.MAX_NODE_RECORDS).toString(),"Settings the desktop does not know stay");
		}
		assertArrayEquals(new String[] {AppNode.SETTINGS_FILE},folder.list((dir,name) -> name.startsWith(AppNode.SETTINGS_FILE)),"No copy of the key is left behind");
	}

	/** A port that is taken does not stop the node: it says so, and the user can pick another. */
	@Test void aPortInUseIsReported(@TempDir(cleanup=CleanupMode.NEVER) File folder) throws Exception {
		int taken=nodes.node().getPort();
		File file=new File(folder,AppNode.SETTINGS_FILE);
		Files.writeString(file.toPath(),"{keypair: '"+AKeyPair.generate().getSeed().toHexString()+"', port: "+taken+"}");
		try (var app=AppNode.inFolder(folder)) {
			P2PNode node=get(app.start());
			assertTrue(node.isRunning());
			assertNull(node.getHostAddress());
			assertTrue(state(app,NodeAccess.PROBLEM).toString().contains(Integer.toString(taken)));

			app.access().listen(0,false);
			assertNull(state(app,NodeAccess.PROBLEM));
			app.access().stop();
			assertThrows(IOException.class,() -> app.access().listen(taken,true));
			assertFalse(new NodeSettings(file).read().containsKey(NodeConfig.PORT),"What failed is not kept");
		}
	}
}
