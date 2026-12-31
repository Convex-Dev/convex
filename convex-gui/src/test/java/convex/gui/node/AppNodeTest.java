package convex.gui.node;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.Blob;
import convex.core.util.Utils;
import convex.net.PeerResolver;
import convex.p2p.P2PNode;

/** The application's node: started once, shared, and stopped with the application. */
class AppNodeTest {
	@RegisterExtension final TestNodes nodes=new TestNodes();

	private static <T> T get(CompletableFuture<T> future) throws Exception { return future.get(10,TimeUnit.SECONDS); }

	private static Throwable failure(CompletableFuture<?> future) {
		return assertThrows(ExecutionException.class,() -> get(future)).getCause();
	}

	@Test void everyWindowGetsTheSameNodeUntilItIsClosed() throws Exception {
		var app=new AppNode(TestNodes::service);
		assertEquals("not started",app.status().toString());
		var first=app.start();
		P2PNode node=get(first);
		assertSame(node,get(app.start()));
		assertTrue(node.isRunning());
		app.close();
		assertFalse(node.isRunning());
		assertInstanceOf(IllegalStateException.class,failure(app.start()));
		app.close();
		new AppNode(TestNodes::service).close(); // never started
	}

	@Test void aFailedStartIsReportedAndTriedAgain() throws Exception {
		var attempts=new AtomicInteger();
		try (var app=new AppNode(() -> {
			if (attempts.incrementAndGet()==1) throw new IOException("Disk is full");
			return TestNodes.service();
		})) {
			assertEquals("Disk is full",failure(app.start()).getMessage());
			assertEquals("not running. Disk is full",app.status().toString());
			assertTrue(get(app.start()).isRunning());
			get(app.start());
			assertEquals(2,attempts.get());
		}
	}

	@Test void closingWaitsForAStartInProgress() throws Exception {
		var opening=new CountDownLatch(1);
		var proceed=new CountDownLatch(1);
		var app=new AppNode(() -> {
			opening.countDown();
			proceed.await();
			return TestNodes.service();
		});
		var start=app.start();
		opening.await();
		assertEquals("starting",app.status().toString());
		var closed=CompletableFuture.runAsync(app::close);
		assertFalse(closed.isDone());
		proceed.countDown();
		get(closed);
		assertFalse(get(start).isRunning());
	}

	@Test void statusFollowsConnections() throws Exception {
		var hub=nodes.node();
		try (var app=new AppNode(TestNodes::service)) {
			var node=get(app.start());
			assertEquals("running, not connected to any other node",app.status().toString());
			var connected=new CompletableFuture<Void>();
			Runnable check=() -> { if (app.status().toString().equals("connected to 1 node")) connected.complete(null); };
			Runnable stop=app.changes().subscribe(check);
			get(node.connect(PeerResolver.parse("0x"+hub.getNodeKey().toHexString()+"@tcp://localhost:"+hub.getPort())));
			get(connected);
			stop.run();
		}
	}

	/** The node keeps its key, its rooms and the user's address book in its folder. (NEVER: Windows can hold a closed store's mapping until GC.) */
	@Test void aFolderKeepsTheNodeAndServesOneCopyAtATime(@TempDir(cleanup=CleanupMode.NEVER) File temp) throws Exception {
		File folder=new File(temp,"p2p");
		Blob room;
		ACell key;
		var second=AppNode.inFolder(folder);
		try (var first=AppNode.inFolder(folder)) {
			P2PNode node=get(first.start());
			key=node.getNodeKey();
			assertNull(node.getHostAddress(),"Connects to others only, unless its settings say otherwise");
			room=node.createRoom(AKeyPair.generate(),"Gardening").roomID();
			first.addressBook().setName(DID.forKey(node.getNodeKey()),"This computer");
			assertInstanceOf(IOException.class,failure(second.start()));
			assertTrue(second.status().toString().contains("another copy"),second.status()::toString);
		}
		try (second) {
			P2PNode node=get(second.start());
			assertEquals(key,node.getNodeKey());
			assertEquals("Gardening",Utils.toString(node.rooms().room(room).name()));
			assertEquals("This computer",Utils.toString(second.addressBook().name(DID.forKey(node.getNodeKey()))));
		}
	}
}
