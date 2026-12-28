package convex.net.impl.netty;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.parallel.*;

import convex.api.Convex;
import convex.api.ConvexRemote;
import convex.core.Result;
import convex.core.cvm.Address;
import convex.core.cvm.Keywords;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.Vectors;
import convex.core.exceptions.BadFormatException;
import convex.core.lang.RT;
import convex.core.message.AConnection;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.store.NullStore;
import io.netty.channel.SingleThreadEventLoop;
import io.netty.channel.embedded.EmbeddedChannel;

@Execution(ExecutionMode.CONCURRENT)
@TestInstance(Lifecycle.PER_CLASS)
public class NettyServerTest {

	/**
	 * Netty's event loop threads must be daemon threads: the shutdown hook that
	 * stops them only runs once the JVM begins to exit, which a live non-daemon
	 * thread prevents, so a program that returns from main would hang (#777).
	 */
	@Test public void testEventLoopThreadsAreDaemon() throws Exception {
		Thread boss=NettyServer.getEventLoopGroup().next().submit(Thread::currentThread).get(5,TimeUnit.SECONDS);
		assertTrue(boss.isDaemon(), "non-daemon boss event loop thread: "+boss.getName());
		Thread worker=NettyConnection.getEventLoopGroup().next().submit(Thread::currentThread).get(5,TimeUnit.SECONDS);
		assertTrue(worker.isDaemon(), "non-daemon worker event loop thread: "+worker.getName());
	}

	/**
	 * Once the listening channel has closed, its port refuses connections, even before
	 * the event loop selects again.
	 */
	@Test public void testStopAcceptingReleasesPort() throws Exception {
		try (NettyServer server=new NettyServer(0)) {
			server.launch();
			InetSocketAddress address=new InetSocketAddress(InetAddress.getLoopbackAddress(),server.getPort());
			CountDownLatch stopped=new CountDownLatch(1);
			CountDownLatch probed=new CountDownLatch(1);
			// Stopping on the event loop, then holding it there, keeps it from selecting
			NettyServer.getEventLoopGroup().next().execute(() -> {
				server.stopAccepting();
				stopped.countDown();
				try {
					probed.await(10,TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			});
			try {
				assertTrue(stopped.await(10,TimeUnit.SECONDS));
				assertThrows(IOException.class,() -> {
					try (Socket probe=new Socket()) {
						probe.connect(address,2_000);
					}
				});
			} finally {
				probed.countDown();
			}
		}
	}

	/**
	 * A server stops cleanly while another server, sharing the event loop, has just
	 * accepted one connection and has a second waiting.
	 */
	@Test public void testStopAcceptingWhileOtherServerAccepts() throws Exception {
		try (NettyServer busy=new NettyServer(0); NettyServer server=new NettyServer(0);
				Socket first=new Socket(); Socket second=new Socket()) {
			busy.launch();
			server.launch();
			InetSocketAddress address=new InetSocketAddress(InetAddress.getLoopbackAddress(),busy.getPort());
			FutureTask<Void> stop=new FutureTask<>(server::stopAccepting,null);
			Thread stopper=new Thread(stop);
			CompletableFuture<Void> staged=new CompletableFuture<>();
			SingleThreadEventLoop loop=(SingleThreadEventLoop) NettyServer.getEventLoopGroup().next();
			loop.execute(() -> {
				try {
					first.connect(address,2_000);
				} catch (Throwable e) {
					staged.completeExceptionally(e);
					return;
				}
				// Queued at the end of this pass, so it runs in the next one, after that
				// pass has accepted the first connection
				loop.executeAfterEventLoopIteration(() -> loop.execute(() -> {
					try {
						second.connect(address,2_000);
						stopper.start();
						// Holds the pass until the stop waits on the loop, so the close runs in it
						long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
						while (stopper.getState()!=Thread.State.WAITING && System.nanoTime()<deadline) Thread.onSpinWait();
						staged.complete(null);
					} catch (Throwable e) {
						staged.completeExceptionally(e);
					}
				}));
			});
			staged.get(20,TimeUnit.SECONDS);
			stop.get(10,TimeUnit.SECONDS);
		}
	}

	@Test public void testServerSetup() throws IOException, InterruptedException, TimeoutException, BadFormatException {
		try (NettyServer server = new NettyServer(0)) {
			server.launch();
			Integer port=server.getPort();
			
			assertNotNull(port);
			InetSocketAddress addr=server.getHostAddress();
			assertEquals(port,addr.getPort());
			
			CompletableFuture<Message> rec=new CompletableFuture<>();
			NettyConnection client=NettyConnection.connect(addr, m->{
				rec.complete(m);
			});
			try {
				client.send(Message.createQuery(10, "*address*", Address.create(17)));
				Message m=rec.join();
				assertEquals(RT.cvm(10),m.getResultID());
			} finally {
				client.close();
				assertTrue(client.isClosed());
			}

			{ // Regular client
				try (Convex convex=Convex.connect(addr)) {
					Result r=convex.query(Keywords.FOO).join();
					assertFalse(r.isError());
					AVector<?> v= RT.ensureVector(r.getValue());

					AVector<?> expected=Vectors.of(MessageTag.QUERY,0,Keywords.FOO,null);
					assertEquals(expected,v);
				}
			}
			
			{ // Netty client
				try (Convex convex=ConvexRemote.connectNetty(addr)) {
					Result r=convex.query(":hello").join();
					assertFalse(r.isError());
				}
			}
		}
	}
	
	@Test public void testBigMessage() throws IOException, InterruptedException, TimeoutException, BadFormatException {
		try (NettyServer server = new NettyServer(0)) {
			server.launch();
			server.setReceiveAction(m->{
				Result r;
				try {
					m.getPayload(NullStore.INSTANCE);
					r = Result.create(m.getRequestID(), m.getPayload(), null);
				} catch (BadFormatException e) {
					throw new Error("Bad format",e);
				}
				m.returnResult(r);
			});
			Integer port=server.getPort();
			
			assertNotNull(port);
			InetSocketAddress socketAddr=server.getHostAddress();
			assertEquals(port,socketAddr.getPort());
			
			ArrayBlockingQueue<Message> queue=new ArrayBlockingQueue<>(100);
		
			NettyConnection client=NettyConnection.connect(socketAddr, m->{
				queue.add(m);
			});
			try {
				Blob blob=Blobs.createRandom(100000).toFlatBlob();
				Message mq=Message.createQuery(10, blob, Address.create(17));
				client.send(mq);
				Message m=queue.poll(1000,TimeUnit.MILLISECONDS);
				assertEquals(RT.cvm(10),m.getResultID());
			} finally {
				client.close();
			}


		}
	}

	/**
	 * #482: the inbound connection limit is configurable; connections beyond the
	 * limit are closed by the server. The two accepted clients complete a query
	 * round-trip first, guaranteeing their channels are registered before the
	 * third connection attempts — no sleeps needed.
	 */
	@Test public void testMaxClientConnections() throws Exception {
		try (NettyServer server = new NettyServer(0)) {
			server.setMaxClientConnections(2);
			assertEquals(2, server.getMaxClientConnections());
			server.launch();
			InetSocketAddress addr = server.getHostAddress();

			try (Convex c1 = Convex.connect(addr);
					Convex c2 = Convex.connect(addr)) {
				assertFalse(c1.query(":one").join().isError());
				assertFalse(c2.query(":two").join().isError());
				assertEquals(2, server.getClientConnectionCount());

				// Third connection is rejected: the server closes it, so the
				// socket observes EOF (read returns -1)
				try (java.net.Socket s = new java.net.Socket()) {
					s.connect(addr, 5000);
					s.setSoTimeout(10000);
					assertEquals(-1, s.getInputStream().read(),
						"Connection beyond the limit should be closed by the server");
				}
			}
		}
	}

	/**
	 * #41: an inbound frame whose declared VLQ length exceeds MAX_MESSAGE_LENGTH
	 * is rejected during length parsing — before any body bytes are buffered —
	 * and the connection is closed. The server remains healthy for other clients.
	 */
	@Test public void testOversizedFrameRejected() throws Exception {
		try (NettyServer server = new NettyServer(0)) {
			server.launch();
			InetSocketAddress addr = server.getHostAddress();

			try (java.net.Socket s = new java.net.Socket()) {
				s.connect(addr, 5000);
				s.setSoTimeout(10000);
				// Four continuation bytes declare a VLQ length of 2^28-1
				// (~268MB), over the 50MB transport cap — rejected mid-parse
				s.getOutputStream().write(new byte[] {(byte)0xFF,(byte)0xFF,(byte)0xFF,(byte)0xFF});
				s.getOutputStream().flush();
				assertEquals(-1, s.getInputStream().read(),
					"Server should close a connection declaring an oversized frame");
			}

			// Server still healthy after rejecting the hostile frame
			Convex convex = Convex.connect(addr);
			try {
				assertFalse(convex.query(":still-alive").join().isError());
			} finally {
				convex.close();
			}
		}
	}

	/** A server-specific limit is enforced while parsing the length prefix. */
	@Test public void testConfiguredMessageLimit() throws Exception {
		try (NettyServer server = new NettyServer(0)) {
			server.setMaxMessageLength(64);
			assertEquals(64, server.getMaxMessageLength());
			server.launch();

			try (java.net.Socket s = new java.net.Socket()) {
				s.connect(server.getHostAddress(), 5000);
				s.setSoTimeout(10000);
				// A one-byte VLQ declares 65 body bytes. It is rejected before a
				// body buffer or complete message byte array is allocated.
				s.getOutputStream().write(65);
				s.getOutputStream().flush();
				assertEquals(-1, s.getInputStream().read());
			}
		}
	}

	/**
	 * #566: when an inbound channel closes, the handler fires the disconnect action with its
	 * connection, letting the server release per-connection state eagerly. Uses an
	 * EmbeddedChannel so the channelInactive lifecycle is driven deterministically.
	 */
	@Test public void testChannelInactiveFiresDisconnect() {
		NettyInboundHandler handler = new NettyInboundHandler(msg -> null, null);
		EmbeddedChannel ch = new EmbeddedChannel(handler);
		ServerOutboundQueue outbound = new ServerOutboundQueue(1 << 20, 1 << 20);
		try {
			NettyServerConnection conn = new NettyServerConnection(ch, handler, outbound);
			handler.setConnection(conn);

			CompletableFuture<AConnection> disconnected = new CompletableFuture<>();
			handler.setDisconnectAction(disconnected::complete);

			ch.close();

			assertTrue(disconnected.isDone(), "channelInactive should fire the disconnect action");
			assertEquals(conn, disconnected.getNow(null));
		} finally {
			// Stops the queue's writer thread
			outbound.close();
		}
	}
}
