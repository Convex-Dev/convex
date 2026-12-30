package convex.node;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.slf4j.event.Level;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.ErrorCodes;
import convex.core.Result;
import convex.core.cpos.CPoSConstants;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Address;
import convex.core.cvm.transactions.ATransaction;
import convex.core.data.AccountKey;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.api.Convex;
import convex.api.ConvexRemote;
import convex.core.data.ASet;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.Cells;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.data.Ref;
import convex.core.message.AConnection;
import convex.core.message.ChallengeSigner;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.message.MessageType;
import convex.core.exceptions.BadFormatException;
import convex.core.exceptions.MissingDataException;
import convex.core.exceptions.ResultException;
import convex.core.exceptions.StoreException;
import convex.core.store.AStore;
import convex.core.store.MemoryStore;
import convex.etch.Etch;
import convex.etch.EtchStore;
import convex.lattice.ALattice;
import convex.lattice.ALatticeApplication;
import convex.lattice.Lattice;
import convex.lattice.LatticeContext;
import convex.lattice.LatticeHost;
import convex.lattice.cursor.ACursor;
import convex.lattice.generic.KeyedLattice;
import convex.lattice.generic.MaxLattice;
import convex.lattice.generic.SetLattice;
import convex.net.PeerConnectionException;
import convex.net.impl.netty.NettyServer;
import convex.peer.ExpectedLogs;

/**
 * Tests for NodeServer class.
 * 
 * Basic smoke tests for creating and operating a local NodeServer instance.
 */
public class NodeServerTest {

	private NodeServer<AInteger> maxNodeServer;
	private NodeServer<ASet<ACell>> setNodeServer;
	private AStore store;
	private final ConcurrentHashMap<NodeServer<?>,LatticeListener> transports=
		new ConcurrentHashMap<>();

	@BeforeEach
	public void setUp() {
		store = new MemoryStore();
	}

	@AfterEach
	public void tearDown() {
		List<Executable> cleanup=new ArrayList<>();
		// Listeners before their nodes, nodes before the store they use
		for (LatticeListener transport:transports.values()) cleanup.add(transport::close);
		NodeServer<?> maxNode=maxNodeServer;
		NodeServer<?> setNode=setNodeServer;
		AStore testStore=store;
		if (maxNode != null) cleanup.add(maxNode::close);
		if (setNode != null) cleanup.add(setNode::close);
		if (testStore != null) cleanup.add(testStore::close);
		// Cleared first: the instance is shared by the class's tests, and the next must not close these again
		transports.clear();
		maxNodeServer=null;
		setNodeServer=null;
		store=null;
		assertAll("Close this test's listeners, nodes and store",cleanup);
	}

	/** A relay node: the host's live application admits the whole lattice, the node replicates it. */
	private static final class TestNode<V extends ACell> extends NodeServer<V> {
		TestNode(ALattice<V> lattice,AStore store) { this(lattice,store,null); }
		TestNode(ALattice<V> lattice,AStore store,NodeConfig config) {
			this(lattice,store,config,LatticeContext.EMPTY);
		}
		TestNode(ALattice<V> lattice,AStore store,NodeConfig config,LatticeContext context) {
			super(relay(lattice,store,config,context),config);
		}
		/** A node over an assembled host whose applications decide what they take. */
		TestNode(LatticeHost<V> host,NodeConfig config) {
			super(host,config);
		}
		private static <V extends ACell> LatticeHost<V> relay(ALattice<V> lattice,AStore store,
				NodeConfig config,LatticeContext context) {
			try {
				return RelayHost.open(lattice,store,context);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
	}

	/** Attaches the complete identity-view group used by single-policy tests. */
	private static <V extends ACell> LatticePropagator propagator(NodeServer<V> node) {
		List<LatticePropagator> existing=node.getPropagators();
		if (!existing.isEmpty()) return existing.get(0);
		LatticePropagator result=unattachedPropagator(node);
		node.addPropagator(result);
		return result;
	}

	/** Creates the identity-view group so a test can configure policy before attachment. */
	private static <V extends ACell> LatticePropagator unattachedPropagator(
			NodeServer<V> node) {
		return new LatticePropagator(node.getStore(),LatticePropagatorConfig.from(node.getConfig()));
	}

	/** Explicit public test policy: every network connection uses one configured view. */
	private void allowSingleGroupInbound(NodeServer<?> node) {
		LatticePropagator propagator=propagator(node);
		selectInboundPropagator(node,connection -> propagator);
	}

	private LatticeListener transport(NodeServer<?> node) {
		return transports.computeIfAbsent(node,ignored ->
			new LatticeListener(NodeConfig.port(0)));
	}

	private void selectInboundPropagator(NodeServer<?> node,
			java.util.function.Function<AConnection,LatticePropagator> selector) {
		LatticeListener transport=transport(node);
		for (LatticePropagator propagator:node.getPropagators()) {
			transport.registerPropagator(propagator);
		}
		transport.setSelector(selector);
	}

	private InetSocketAddress address(NodeServer<?> node)
			throws IOException,InterruptedException {
		LatticeListener transport=transport(node);
		if (!transport.isRunning()) {
			for (LatticePropagator propagator:node.getPropagators()) {
				transport.registerPropagator(propagator);
			}
			transport.launch();
		}
		return transport.getHostAddress();
	}

	/** Syncs the authoritative root, then waits for the separately owned view. */
	private static void syncAndAwaitPropagator(NodeServer<?> node) throws Exception {
		CompletableFuture<ACell> announced=propagator(node).nextAnnounce();
		node.getHost().sync();
		announced.get(5,TimeUnit.SECONDS);
	}

	/**
	 * Test creating a NodeServer with MaxLattice
	 */
	@Test
	public void testCreateMaxLatticeServer() {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);

		assertNotNull(maxNodeServer);
		assertNotNull(maxNodeServer.getHost());
		assertNotNull(maxNodeServer.getStore());
		assertNotNull(maxNodeServer.getCursor());
		assertFalse(maxNodeServer.isRunning());
	}

	/**
	 * Test creating a NodeServer with SetLattice
	 */
	@Test
	public void testCreateSetLatticeServer() {
		ALattice<ASet<ACell>> lattice = SetLattice.create();
		setNodeServer = new TestNode<>(lattice, store);

		assertNotNull(setNodeServer);
		assertNotNull(setNodeServer.getHost());
		assertNotNull(setNodeServer.getStore());
		assertNotNull(setNodeServer.getCursor());
		assertFalse(setNodeServer.isRunning());
	}

	/** A local host needs no implicit/default propagator group. */
	@Test
	public void testLaunchWithoutPropagatorsPersistsLocally() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
		assertTrue(maxNodeServer.getPropagators().isEmpty());

		maxNodeServer.launch();
		maxNodeServer.getCursor().set(CVMLong.create(17));
		maxNodeServer.getHost().sync();

		assertEquals(CVMLong.create(17),store.getRootData());
		assertTrue(maxNodeServer.isRunning());
	}

	/** Runtime policy remains on the propagator group, not the authoritative node. */
	@Test
	public void testPropagatorPolicyCanChangeWhileRunning() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
		LatticePropagator group=unattachedPropagator(maxNodeServer);
		group.setTransportKeyPair(AKeyPair.generate());
		group.setPublicationFilter(value -> value);
		group.setApplicationMessageHandler(message -> false);
		group.setInboundLatticeListener((connection,owner,path,value,changed) -> {});

		maxNodeServer.addPropagator(group);
		maxNodeServer.launch();
		assertSame(group,maxNodeServer.getPropagators().get(0));
		group.setTransportKeyPair(AKeyPair.generate());
		group.setPublicationFilter(value -> CVMLong.ONE);
		group.setApplicationMessageHandler(message -> true);
		group.setInboundLatticeListener(null);
		assertEquals(CVMLong.ONE,group.getLastAnnouncedValue());
	}

	/** Attachment transfers lifecycle ownership even if the host never launches. */
	@Test
	public void testCloseBeforeLaunchClosesAttachedPropagator() throws IOException {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
		CloseTrackingPropagator group=new CloseTrackingPropagator(store);
		maxNodeServer.addPropagator(group);

		maxNodeServer.close();

		assertTrue(group.closed);
		assertTrue(group.manager.closed,
			"pre-launch shutdown must release manager-owned routes");
		assertEquals(NodeServer.LifecycleState.STOPPED,maxNodeServer.getLifecycleState());
	}

	/** A JVM failure closing one group still closes the others and stops the server. */
	@Test
	public void testJvmFailureClosingOneGroupClosesTheRest() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
		InternalError failure=new InternalError("simulated close");
		LatticePropagator broken=new LatticePropagator(store,LatticePropagatorConfig.create()) {
			@Override public void close() {
				super.close();
				throw failure;
			}
		};
		CloseTrackingPropagator healthy=new CloseTrackingPropagator(store);
		maxNodeServer.addPropagator(broken);
		maxNodeServer.addPropagator(healthy);
		maxNodeServer.launch();

		assertSame(failure,assertThrows(InternalError.class,maxNodeServer::close));
		assertTrue(healthy.closed);
		assertEquals(NodeServer.LifecycleState.STOPPED,maxNodeServer.getLifecycleState());
	}

	/** Running out of memory notifying one group fails that group's notification alone. */
	@Test
	public void testGroupOutOfMemoryOnNotificationIsIsolated() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
		LatticePropagator broken=new LatticePropagator(store,LatticePropagatorConfig.create()) {
			@Override public void triggerBroadcast(ACell value) {
				throw new OutOfMemoryError("simulated notification");
			}
		};
		LatticePropagator healthy=new LatticePropagator(store,LatticePropagatorConfig.create());
		maxNodeServer.addPropagator(broken);
		maxNodeServer.addPropagator(healthy);
		maxNodeServer.launch();
		CompletableFuture<LatticePropagator.Failure> failure=broken.nextFailure();
		CompletableFuture<ACell> announced=healthy.nextAnnounce();

		// The node warns of the group it isolates as it syncs
		try (ExpectedLogs logs=ExpectedLogs.carrying(broken).open()) {
			maxNodeServer.getCursor().set(CVMLong.create(23));
			maxNodeServer.getHost().sync();
		}
		assertEquals(CVMLong.create(23),announced.get(5,TimeUnit.SECONDS));
		assertTrue(failure.get(5,TimeUnit.SECONDS).cause() instanceof OutOfMemoryError);
		assertTrue(maxNodeServer.isRunning());
	}

	/** Running out of memory publishing one value fails that publication alone: later values are published. */
	@Test
	public void testGroupOutOfMemoryOnPublicationIsIsolated() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
		ExpectedLogs logs=ExpectedLogs.onThreads(LatticePropagator.class.getName()).open();
		LatticePropagator group=new LatticePropagator(store,LatticePropagatorConfig.create()) {
			@Override public ACell processSnapshot(ACell value) throws IOException {
				if (CVMLong.create(13).equals(value)) {
					// The group warns of the publication it isolates
					logs.expectOnThisThread();
					throw new OutOfMemoryError("simulated publication");
				}
				return super.processSnapshot(value);
			}
		};
		maxNodeServer.addPropagator(group);
		maxNodeServer.launch();
		CompletableFuture<LatticePropagator.Failure> failure=group.nextFailure();

		try (logs) {
			maxNodeServer.getCursor().set(CVMLong.create(13));
			maxNodeServer.getHost().sync();
			assertTrue(failure.get(5,TimeUnit.SECONDS).cause() instanceof OutOfMemoryError);
		}
		CompletableFuture<ACell> announced=group.nextAnnounce();
		maxNodeServer.getCursor().set(CVMLong.create(23));
		maxNodeServer.getHost().sync();
		assertEquals(CVMLong.create(23),announced.get(5,TimeUnit.SECONDS));
	}

	/** A failure of the JVM itself while publishing stops the group's publication visibly. */
	@Test
	public void testFatalErrorStopsPublicationVisibly() throws Exception {
		InternalError error=new InternalError("simulated publication");
		ExpectedLogs logs=ExpectedLogs.carrying(error).open();
		try (logs) {
			maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
			LatticePropagator group=new LatticePropagator(store,LatticePropagatorConfig.create()) {
				@Override public ACell processSnapshot(ACell value) throws IOException {
					if (CVMLong.create(13).equals(value)) throw error;
					return super.processSnapshot(value);
				}
			};
			maxNodeServer.addPropagator(group);
			maxNodeServer.launch();
			CompletableFuture<LatticePropagator.Failure> failure=group.nextFailure();

			maxNodeServer.getCursor().set(CVMLong.create(13));
			maxNodeServer.getHost().sync();
			// Logged before the failure is recorded
			LatticePropagator.Failure recorded=failure.get(5,TimeUnit.SECONDS);
			assertSame(error,recorded.cause());
			assertEquals("publication processing",recorded.operation());
		}
		logs.assertLogged(Level.ERROR,error);
	}

	/** Every propagation-group callback is optional, isolated fan-out. */
	@Test
	public void testPropagatorFailuresCannotBreakAuthoritativeLoop() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
		FailingPropagator broken=new FailingPropagator(store);
		LatticePropagator healthy=new LatticePropagator(store,LatticePropagatorConfig.create());
		maxNodeServer.addPropagator(broken);
		maxNodeServer.addPropagator(healthy);
		CompletableFuture<LatticePropagator.Failure> failureSignal=broken.nextFailure();

		// The node warns of each failure of the group it isolates
		ExpectedLogs logs=ExpectedLogs.carrying(broken).open();
		try (logs) {
			maxNodeServer.launch();
			assertTrue(maxNodeServer.isRunning(),"a failed propagator group must not fail launch");
			assertEquals("initial view materialisation",
				failureSignal.get(5,TimeUnit.SECONDS).operation());
			assertTrue(broken.getStatus().hasFailures());
			assertFalse(healthy.getStatus().hasFailures());
			assertTrue(healthy.getStatus().isOperational());
			CompletableFuture<ACell> announced=healthy.nextAnnounce();
			maxNodeServer.getCursor().set(CVMLong.create(23));
			maxNodeServer.getHost().sync();

			assertEquals(CVMLong.create(23),store.getRootData());
			assertEquals(CVMLong.create(23),announced.get(5,TimeUnit.SECONDS));
			maxNodeServer.close();
		}
		assertEquals(NodeServer.LifecycleState.STOPPED,maxNodeServer.getLifecycleState());
	}

	private static final class FailingPropagator extends LatticePropagator {
		FailingPropagator(AStore store) {
			super(store,LatticePropagatorConfig.create());
		}

		@Override public ACell processSnapshot(ACell value) {
			throw new IllegalStateException("simulated materialisation failure");
		}

		@Override public synchronized void start() {
			throw new IllegalStateException("simulated launch failure");
		}

		@Override public void triggerBroadcast(ACell value) {
			throw new IllegalStateException("simulated notification failure");
		}

		@Override public void triggerAndClose(ACell finalValue) {
			throw new IllegalStateException("simulated publication shutdown failure");
		}
	}

	private static final class CloseTrackingPropagator extends LatticePropagator {
		boolean closed;
		final CloseTrackingConnectionManager manager;

		CloseTrackingPropagator(AStore store) {
			this(store,new CloseTrackingConnectionManager(store));
		}

		private CloseTrackingPropagator(AStore store,CloseTrackingConnectionManager manager) {
			super(store,manager,LatticePropagatorConfig.create());
			this.manager=manager;
		}

		@Override public void close() {
			closed=true;
			super.close();
		}
	}

	private static final class CloseTrackingConnectionManager
			extends LatticeConnectionManager {
		boolean closed;

		CloseTrackingConnectionManager(AStore store) {
			super(store);
		}

		@Override public void close() {
			closed=true;
			super.close();
		}
	}

	/**
	 * Test initial value is lattice zero
	 */
	@Test
	public void testInitialValue() {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);

		AInteger initialValue = maxNodeServer.getLocalValue();
		assertNotNull(initialValue);
		assertEquals(CVMLong.ZERO, initialValue);
		assertEquals(lattice.zero(), initialValue);
	}

	/**
	 * Test value cursor operations
	 */
	@Test
	public void testValueCursor() {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);

		ACursor<AInteger> cursor = maxNodeServer.getCursor();
		assertNotNull(cursor);

		// Initial value should be zero
		assertEquals(CVMLong.ZERO, cursor.get());

		// Set a new value
		cursor.set(CVMLong.ONE);
		assertEquals(CVMLong.ONE, cursor.get());
		assertEquals(CVMLong.ONE, maxNodeServer.getLocalValue());

		// Update using getAndSet
		AInteger oldValue = cursor.getAndSet(CVMLong.TWO);
		assertEquals(CVMLong.ONE, oldValue);
		assertEquals(CVMLong.TWO, cursor.get());
	}

	/**
	 * Test mergeValue method with MaxLattice
	 */
	@Test
	public void testMergeValue() {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);

		// Start with zero
		assertEquals(CVMLong.ZERO, maxNodeServer.getLocalValue());

		// Merge with a value using the public mergeValue method
		AInteger merged = maxNodeServer.mergeValue(CVMLong.ONE);
		assertNotNull(merged);
		assertEquals(CVMLong.ONE, merged);
		assertEquals(CVMLong.ONE, maxNodeServer.getLocalValue());

		// Merge with larger value
		merged = maxNodeServer.mergeValue(CVMLong.create(5));
		assertNotNull(merged);
		assertEquals(CVMLong.create(5), merged);
		assertEquals(CVMLong.create(5), maxNodeServer.getLocalValue());

		// Merge with smaller value (should keep larger)
		merged = maxNodeServer.mergeValue(CVMLong.create(3));
		assertNotNull(merged);
		// Max lattice should keep the maximum value
		assertEquals(CVMLong.create(5), merged);
		assertEquals(CVMLong.create(5), maxNodeServer.getLocalValue());
		
		// Test merging null value (should return null)
		AInteger nullResult = maxNodeServer.mergeValue(null);
		assertEquals(null, nullResult);
	}

	/**
	 * #562: an inbound value of the wrong type for the target lattice is rejected cleanly
	 * and leaves the cursor unchanged (the merge aborts atomically).
	 */
	@Test
	public void testWrongTypeMergeRejected() {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		var c = maxNodeServer.getCursor();
		c.set(CVMLong.create(5));

		// A correct-type value merges (MaxLattice keeps the larger)
		assertTrue(maxNodeServer.mergeIncoming(CVMLong.create(7)));
		assertEquals(CVMLong.create(7), c.get());

		// A wrong-type value is rejected without a warning, as bad data from another node; the cursor is unchanged
		ExpectedLogs logs=ExpectedLogs.onThreads(NodeServer.class.getName(),Thread.currentThread()).ifLogged().open();
		try (logs) {
			assertFalse(maxNodeServer.mergeIncoming(convex.core.data.Blob.wrap(new byte[8])));
		}
		assertEquals(List.of(),logs.records());
		assertEquals(CVMLong.create(7), c.get());
	}

	@Test
	public void testHostAndPropagationDefaultsAndOverrides() {
		NodeConfig hostDefaults=NodeConfig.create();
		assertEquals(4*1024*1024,hostDefaults.getMaxMessageSize());
		assertEquals(256,hostDefaults.getMaxConnections());

		LatticePropagatorConfig groupDefaults=LatticePropagatorConfig.create();
		assertEquals(groupDefaults.getMaxMessageSize(),groupDefaults.getMaxDeltaMessageSize());
		assertEquals(16*1024*1024,groupDefaults.getMaxDeltaBroadcastSize());
		assertEquals(convex.core.cpos.CPoSConstants.MAX_MESSAGE_LENGTH,
			groupDefaults.getMaxTrustedMessageSize());
		assertEquals(256,groupDefaults.getMaxConnections());
		assertEquals(1024,groupDefaults.getInboundQueueSize());
		assertEquals(16,groupDefaults.getMaxDataRequests());
		assertEquals(16*1024*1024,groupDefaults.getMaxInboundQueueBytes());
		assertEquals(10_000L,groupDefaults.getInboundShutdownTimeout());

		NodeConfig host = NodeConfig.create(Maps.of(
			NodeConfig.MAX_MESSAGE_SIZE, CVMLong.create(8192),
			NodeConfig.MAX_CONNECTIONS, CVMLong.create(12)));
		assertEquals(8192,host.getMaxMessageSize());
		assertEquals(12,host.getMaxConnections());

		LatticePropagatorConfig group=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_MESSAGE_SIZE,CVMLong.create(8192),
			LatticePropagatorConfig.MAX_DELTA_MESSAGE_SIZE,CVMLong.create(16384),
			LatticePropagatorConfig.MAX_DELTA_BROADCAST_SIZE,CVMLong.create(32768),
			LatticePropagatorConfig.MAX_TRUSTED_MESSAGE_SIZE,CVMLong.create(65536),
			LatticePropagatorConfig.MAX_CONNECTIONS,CVMLong.create(12),
			LatticePropagatorConfig.INBOUND_QUEUE_SIZE,CVMLong.create(34),
			LatticePropagatorConfig.MAX_DATA_REQUESTS,CVMLong.create(5),
			LatticePropagatorConfig.MAX_INBOUND_QUEUE_BYTES,CVMLong.create(65536),
			LatticePropagatorConfig.INBOUND_SHUTDOWN_TIMEOUT,CVMLong.create(56)));
		assertEquals(8192,group.getMaxMessageSize());
		assertEquals(16384,group.getMaxDeltaMessageSize());
		assertEquals(32768,group.getMaxDeltaBroadcastSize());
		assertEquals(65536,group.getMaxTrustedMessageSize());
		assertEquals(12,group.getMaxConnections());
		assertEquals(34,group.getInboundQueueSize());
		assertEquals(5,group.getMaxDataRequests());
		assertEquals(65536,group.getMaxInboundQueueBytes());
		assertEquals(56,group.getInboundShutdownTimeout());

		LatticePropagatorConfig invalid=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.INBOUND_QUEUE_SIZE,CVMLong.ZERO));
		assertThrows(IllegalArgumentException.class,invalid::getInboundQueueSize);
		LatticePropagatorConfig invalidDataRequests=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_DATA_REQUESTS,CVMLong.ZERO));
		assertThrows(IllegalArgumentException.class,invalidDataRequests::getMaxDataRequests);
		LatticePropagatorConfig invalidTimeout=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.INBOUND_SHUTDOWN_TIMEOUT,CVMLong.ZERO));
		assertThrows(IllegalArgumentException.class, invalidTimeout::getInboundShutdownTimeout);
		LatticePropagatorConfig invalidDeltaBudget=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_DELTA_MESSAGE_SIZE,CVMLong.create(4096),
			LatticePropagatorConfig.MAX_DELTA_BROADCAST_SIZE,CVMLong.create(2048)));
		assertThrows(IllegalArgumentException.class,invalidDeltaBudget::getMaxDeltaBroadcastSize);
		LatticePropagatorConfig invalidInboundBytes=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_MESSAGE_SIZE,CVMLong.create(4096),
			LatticePropagatorConfig.MAX_INBOUND_QUEUE_BYTES,CVMLong.create(2048)));
		assertThrows(IllegalArgumentException.class,invalidInboundBytes::getMaxInboundQueueBytes);
		assertThrows(IllegalArgumentException.class,
			() -> new LatticePropagator(store,invalidTimeout),
			"invalid endpoint policy must be rejected while the application configures the group");

		LatticePropagatorConfig aboveProtocolMaximum=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_TRUSTED_MESSAGE_SIZE,
			CVMLong.create(convex.core.cpos.CPoSConstants.MAX_MESSAGE_LENGTH + 1)));
		assertThrows(IllegalArgumentException.class, aboveProtocolMaximum::getMaxTrustedMessageSize);
	}

	/** Records the thread used for a real MaxLattice merge. */
	static final class RecordingLattice extends ALattice<AInteger> {
		private final ALattice<AInteger> delegate = MaxLattice.create();
		final Set<String> mergeThreads=ConcurrentHashMap.newKeySet();

		@Override public AInteger merge(AInteger ownValue, AInteger otherValue) {
			mergeThreads.add(Thread.currentThread().getName());
			return delegate.merge(ownValue, otherValue);
		}
		@Override public AInteger zero() { return delegate.zero(); }
		@Override public boolean checkForeign(AInteger value) { return delegate.checkForeign(value); }
		@Override public <T extends ACell> ALattice<T> path(ACell childKey) { return delegate.path(childKey); }
	}

	/** Memory store that counts durable root updates. */
	static final class CountingMemoryStore extends MemoryStore {
		final AtomicInteger rootWrites = new AtomicInteger();

		@Override public <T extends ACell> Ref<T> setRootData(T data) {
			rootWrites.incrementAndGet();
			return super.setRootData(data);
		}
	}

	/** Memory store with a switchable fundamental root-write failure. */
	static final class FailingMemoryStore extends MemoryStore {
		volatile boolean failRootWrites;
		volatile int failOnRootWrite = -1;
		final AtomicInteger rootWrites = new AtomicInteger();

		@Override public <T extends ACell> Ref<T> setRootData(T data) {
			int writeNumber = rootWrites.incrementAndGet();
			if (failRootWrites || writeNumber == failOnRootWrite) {
				throw new StoreException("simulated primary-store failure");
			}
			return super.setRootData(data);
		}
	}

	/**
	 * #561: a merge that fails, including by overflowing the stack on a maliciously
	 * deep value or running out of memory, is rejected and leaves the cursor unchanged.
	 * Running out of memory, and a probable defect, warn the first time at a node; a
	 * stack overflow is the sender's bad data, which does not.
	 */
	@Test
	public void testFailedMergeRejected() throws IOException {
		List<Error> errors=List.of(new StackOverflowError("simulated"),new OutOfMemoryError("simulated"),
			new NoClassDefFoundError("simulated"));
		for (Error error: errors) {
			ExpectedLogs logs=ExpectedLogs.onThreads(NodeServer.class.getName(),Thread.currentThread()).ifLogged().open();
			try (logs; TestNode<AInteger> node=new TestNode<>(new PoisonedLattice(CVMLong.create(7),error),store,NodeConfig.port(-1))) {
				var c=node.getCursor();
				c.set(CVMLong.create(5));
				assertFalse(node.mergeIncoming(CVMLong.create(7)),error.toString());
				assertEquals(CVMLong.create(5),c.get(),error.toString());
			}
			if (error instanceof StackOverflowError) {
				assertEquals(List.of(),logs.records());
			} else {
				logs.assertLogged(Level.WARN,error);
			}
		}
	}

	/** A failure of the JVM itself in a merge is not contained, and leaves the cursor unchanged. */
	@Test
	public void testJvmFailureInMergePropagates() {
		maxNodeServer=new TestNode<>(new PoisonedLattice(CVMLong.create(7),new InternalError("simulated")),
			store,NodeConfig.port(-1));
		var c=maxNodeServer.getCursor();
		c.set(CVMLong.create(5));
		assertThrows(InternalError.class,() -> maxNodeServer.mergeIncoming(CVMLong.create(7)));
		assertEquals(CVMLong.create(5),c.get());
	}

	/** A lattice whose merge of one chosen value throws a chosen Error, and otherwise keeps the larger value. */
	static final class PoisonedLattice extends ALattice<AInteger> {
		private final ACell poison;
		private final Error error;
		PoisonedLattice(ACell poison, Error error) { this.poison=poison; this.error=error; }
		@Override public AInteger merge(AInteger ownValue, AInteger otherValue) {
			if (poison.equals(otherValue)) throw error;
			return MaxLattice.create().merge(ownValue,otherValue);
		}
		@Override public AInteger zero() { return CVMLong.ZERO; }
		@Override public boolean checkForeign(AInteger value) { return true; }
		@Override public <T extends ACell> ALattice<T> path(ACell childKey) { return null; }
	}

	/** A correlated LATTICE_VALUE of a value at the root. */
	private static Message rootValue(long id, ACell value, AConnection conn) {
		AVector<?> payload=Vectors.create(MessageTag.LATTICE_VALUE,CVMLong.create(id),Vectors.empty(),value);
		return Message.create(MessageType.LATTICE_VALUE,payload).withConnection(conn);
	}

	/**
	 * Running out of memory merging one lattice message fails that message alone, with a
	 * load error that does not count against its sender, and later messages are still
	 * handled.
	 */
	@Test
	public void testOutOfMemoryInMergeFailsOnlyItsMessage() throws Exception {
		OutOfMemoryError error=new OutOfMemoryError("simulated");
		maxNodeServer=new TestNode<>(new PoisonedLattice(CVMLong.create(13),error),
			store,NodeConfig.port(-1));
		maxNodeServer.addPropagator(new LatticePropagator(store,LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_CONSECUTIVE_REJECTS,CVMLong.create(2)))));
		maxNodeServer.launch();
		LatticePropagator group=propagator(maxNodeServer);
		ScriptedPeer sender=new ScriptedPeer();
		ScriptedPeer honest=new ScriptedPeer();

		ExpectedLogs logs=ExpectedLogs.carrying(error).open();
		try (logs) {
			group.handleIncomingMessage(latticeValue(Blob.wrap(new byte[8]),sender)); // reject 1
			group.handleIncomingMessage(rootValue(1,CVMLong.create(13),sender));
			group.handleIncomingMessage(rootValue(2,CVMLong.create(42),honest));
			assertEquals(ErrorCodes.LOAD,sender.awaitResult(1).getErrorCode(),
				"the message whose merge ran out of memory fails with a load error");
		}
		logs.assertLogged(Level.WARN,error);
		assertFalse(sender.isClosed(),"running out of memory is not the sender's fault, so not a second reject");
		assertFalse(honest.awaitResult(2).isError(),"a later message is handled");
		assertEquals(CVMLong.create(42),maxNodeServer.getLocalValue());
	}

	/**
	 * Running out of memory handling one lattice message outside the merge, here
	 * returning its result, closes that message's connection alone: later messages are
	 * still handled.
	 */
	@Test
	public void testOutOfMemoryReplyingClosesOnlyItsConnection() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
		LatticePropagator group=propagator(maxNodeServer);
		maxNodeServer.launch();
		ScriptedPeer faulting=new ScriptedPeer();
		OutOfMemoryError error=new OutOfMemoryError("simulated");
		faulting.onReply=error;
		ScriptedPeer honest=new ScriptedPeer();

		ExpectedLogs logs=ExpectedLogs.carrying(error).open();
		try (logs) {
			assertNull(group.deliverIncomingMessage(rootValue(1,CVMLong.create(13),faulting)));
			assertNull(group.deliverIncomingMessage(rootValue(2,CVMLong.create(42),honest)));
			// Handled in order, so the failure was logged before this reply
			assertFalse(honest.awaitResult(2).isError(),"a later message is handled");
		}
		logs.assertLogged(Level.WARN,error);
		assertNull(faulting.onReply,"replying ran out of memory");
		assertTrue(faulting.isClosed(),"the connection whose reply ran out of memory is closed");
	}

	/** An Error that no message can be blamed for stops the group's inbound processing visibly. */
	@Test
	public void testFatalErrorStopsInboundVisibly() throws Exception {
		InternalError error=new InternalError("simulated");
		ExpectedLogs logs=ExpectedLogs.carrying(error).open();
		try (logs) {
			maxNodeServer=new TestNode<>(new PoisonedLattice(CVMLong.create(13),error),
				store,NodeConfig.port(-1));
			LatticePropagator group=propagator(maxNodeServer);
			maxNodeServer.launch();
			CompletableFuture<LatticePropagator.Failure> failure=group.nextFailure();
			ScriptedPeer peer=new ScriptedPeer();

			assertNull(group.deliverIncomingMessage(rootValue(1,CVMLong.create(13),peer)));
			// Logged before the failure is recorded
			assertSame(error,failure.get(5,TimeUnit.SECONDS).cause());
			assertNotNull(group.deliverIncomingMessage(rootValue(2,CVMLong.create(42),peer)),
				"a group whose inbound processing stopped refuses further messages");
		}
		logs.assertLogged(Level.ERROR,error);
	}

	/**
	 * Test mergeValue with SetLattice
	 */
	@Test
	public void testMergeSetValue() {
		ALattice<ASet<ACell>> lattice = SetLattice.create();
		setNodeServer = new TestNode<>(lattice, store);

		// Start with empty set
		assertTrue(setNodeServer.getLocalValue().isEmpty());

		// Merge with a set containing values using the public mergeValue method
		ASet<ACell> merged = setNodeServer.mergeValue(Sets.of(CVMLong.ONE, CVMLong.TWO));
		assertNotNull(merged);
		assertTrue(merged.contains(CVMLong.ONE));
		assertTrue(merged.contains(CVMLong.TWO));
		assertEquals(2, merged.count());

		ASet<ACell> result = setNodeServer.getLocalValue();
		assertTrue(result.contains(CVMLong.ONE));
		assertTrue(result.contains(CVMLong.TWO));
		assertEquals(2, result.count());

		// Merge with overlapping set
		merged = setNodeServer.mergeValue(Sets.of(CVMLong.TWO, CVMLong.create(3)));
		assertNotNull(merged);
		assertTrue(merged.contains(CVMLong.ONE));
		assertTrue(merged.contains(CVMLong.TWO));
		assertTrue(merged.contains(CVMLong.create(3)));
		assertEquals(3, merged.count());

		result = setNodeServer.getLocalValue();
		assertTrue(result.contains(CVMLong.ONE));
		assertTrue(result.contains(CVMLong.TWO));
		assertTrue(result.contains(CVMLong.create(3)));
		assertEquals(3, result.count());
	}

	/**
	 * Test peer management via the propagator
	 */
	@Test
	public void testPeerManagement() throws Exception {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		propagator(maxNodeServer);
		// Test explicit membership independently of automatic connection maintenance,
		// which may replace client instances while reconciling desired peer routes.

		LatticePropagator propagator = propagator(maxNodeServer);
		assertNotNull(propagator);

		// Create Convex connections to the server (using loopback addresses for testing)
		InetSocketAddress serverAddress = address(maxNodeServer);
		try (ConvexRemote peer1 = ConvexRemote.connect(serverAddress);
				ConvexRemote peer2 = ConvexRemote.connect(serverAddress)) {

			// Initially no peers
			Set<Convex> peers = propagator.getPeers();
			assertTrue(peers.isEmpty());

			// Add peers with identity keys
			AccountKey key1 = AKeyPair.generate().getAccountKey();
			AccountKey key2 = AKeyPair.generate().getAccountKey();
			propagator.addPeer(key1, peer1).get(5,TimeUnit.SECONDS);
			propagator.addPeer(key2, peer2).get(5,TimeUnit.SECONDS);

			peers = propagator.getPeers();
			assertEquals(2, peers.size());
			assertTrue(peers.contains(peer1));
			assertTrue(peers.contains(peer2));

			// Remove a peer by identity
			propagator.removePeer(key1);
			peers = propagator.getPeers();
			assertEquals(1, peers.size());
			assertTrue(peers.contains(peer2));
			assertFalse(peers.contains(peer1));
		}
	}

	/**
	 * Test pull(Convex) using Convex connection
	 */
	@Test
	public void testPullFromPeer() throws Exception {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		allowSingleGroupInbound(maxNodeServer);
		maxNodeServer.launch();

		// Create a Convex connection to the server
		InetSocketAddress serverAddress = address(maxNodeServer);
		ConvexRemote peer = ConvexRemote.connect(serverAddress);
		
		try {
			// Pull from peer - should get the current value (zero initially)
			CompletableFuture<AInteger> future =
				maxNodeServer.pull(propagator(maxNodeServer),peer);
			AInteger result = future.get(5, TimeUnit.SECONDS);
			
			assertNotNull(result);
			assertEquals(CVMLong.ZERO, result); // Should return initial zero value
		} finally {
			peer.close();
		}
	}

	/**
	 * Test that server cannot be launched twice
	 */
	@Test
	public void testLaunchTwice() throws IOException, InterruptedException {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);

		// First launch should work (even though network server is stubbed)
		maxNodeServer.launch();
		assertTrue(maxNodeServer.isRunning());

		// Second launch should throw exception
		assertThrows(IllegalStateException.class, () -> {
			maxNodeServer.launch();
		});
	}

	/**
	 * Test close operation
	 */
	@Test
	public void testClose() throws IOException, InterruptedException {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);

		maxNodeServer.launch();
		assertTrue(maxNodeServer.isRunning());

		maxNodeServer.close();
		assertFalse(maxNodeServer.isRunning());

		// Closing again should be safe
		maxNodeServer.close();
		assertFalse(maxNodeServer.isRunning());
	}

	/**
	 * Test that getLocalValue returns current cursor value
	 */
	@Test
	public void testGetLocalValue() {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);

		// Initial value
		AInteger value1 = maxNodeServer.getLocalValue();
		assertEquals(CVMLong.ZERO, value1);

		// Update cursor directly
		maxNodeServer.getCursor().set(CVMLong.create(42));

		// getLocalValue should reflect the change
		AInteger value2 = maxNodeServer.getLocalValue();
		assertEquals(CVMLong.create(42), value2);
	}

	/**
	 * Test connecting to NodeServer with ConvexRemote
	 */
	@Test
	public void testConvexRemoteConnection() throws IOException, InterruptedException, java.util.concurrent.TimeoutException {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		
		// Launch the server
		maxNodeServer.launch();
		assertTrue(maxNodeServer.isRunning());
		
		// Get the server address
		InetSocketAddress serverAddress = address(maxNodeServer);
		assertNotNull(serverAddress, "Server should have a host address after launch");
		
		// Connect with ConvexRemote
		try (ConvexRemote convex = ConvexRemote.connect(serverAddress)) {
			assertNotNull(convex, "ConvexRemote connection should be created");
			assertTrue(convex.isConnected(), "ConvexRemote should be connected");

			// Clean up
			convex.close();
			assertFalse(convex.isConnected(), "ConvexRemote should be disconnected after close");
		}
	}
	
	/**
	 * Test that a PING request returns a result
	 */
	@Test
	public void testPingRequest() throws IOException, InterruptedException, java.util.concurrent.TimeoutException, java.util.concurrent.ExecutionException {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		allowSingleGroupInbound(maxNodeServer);
		
		// Launch the server
		maxNodeServer.launch();
		assertTrue(maxNodeServer.isRunning());
		
		// Get the server address
		InetSocketAddress serverAddress = address(maxNodeServer);
		assertNotNull(serverAddress, "Server should have a host address after launch");
		
		// Connect with ConvexRemote
		ConvexRemote convex = ConvexRemote.connect(serverAddress);
		assertNotNull(convex, "ConvexRemote connection should be created");
		
		try {
			// Create a PING message with ID 1
			// Payload format: [:PING id]
			CVMLong pingId = CVMLong.create(1);
			AVector<?> pingPayload = Vectors.create(MessageTag.PING, pingId);
			Message pingMessage = Message.create(MessageType.PING, pingPayload);
			
			// Send PING message and wait for result
			CompletableFuture<Result> resultFuture = convex.message(pingMessage);
			Result result = resultFuture.get(5, TimeUnit.SECONDS);
			
			// Verify result
			assertNotNull(result, "PING should return a result");
			assertEquals(pingId, result.getID(), "Result ID should match PING ID");
			assertFalse(result.isError(), "PING should succeed");
			assertNotNull(result.getValue(), "PING result should have a value");
		} finally {
			convex.close();
		}
	}
	
	/**
	 * Test that a LATTICE_QUERY request with an empty path returns a valid lattice value
	 */
	@Test
	public void testLatticeQueryEmptyPath() throws Exception {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		allowSingleGroupInbound(maxNodeServer);
		
		// Launch the server
		maxNodeServer.launch();
		assertTrue(maxNodeServer.isRunning());

		// The network query reads the propagator's separately announced view.
		maxNodeServer.getCursor().set(CVMLong.create(42));
		syncAndAwaitPropagator(maxNodeServer);
		
		// Get the server address
		InetSocketAddress serverAddress = address(maxNodeServer);
		assertNotNull(serverAddress, "Server should have a host address after launch");
		
		// Connect with ConvexRemote
		ConvexRemote convex = ConvexRemote.connect(serverAddress);
		assertNotNull(convex, "ConvexRemote connection should be created");
		
		try {
			// Create a LATTICE_QUERY message with empty path
			// Payload format: [:LQ id []]
			CVMLong queryId = CVMLong.create(2);
			AVector<ACell> emptyPath = Vectors.empty();
			AVector<?> queryPayload = Vectors.create(MessageTag.LATTICE_QUERY, queryId, emptyPath);
			Message queryMessage = Message.create(MessageType.LATTICE_QUERY, queryPayload);
			
			// Send LATTICE_QUERY message and wait for result
			CompletableFuture<Result> resultFuture = convex.message(queryMessage);
			Result result = resultFuture.get(5, TimeUnit.SECONDS);
			
			// Verify result
			assertNotNull(result, "LATTICE_QUERY should return a result");
			assertEquals(queryId, result.getID(), "Result ID should match query ID");
			assertFalse(result.isError(), "LATTICE_QUERY should succeed");
			
			// Verify the returned value is a valid lattice value (should be 42)
			ACell value = result.getValue();
			assertNotNull(value, "LATTICE_QUERY result should have a value");
			assertEquals(CVMLong.create(42), value, "LATTICE_QUERY should return the current lattice value");
		} finally {
			convex.close();
		}
	}

	/**
	 * Basic public-node configuration: the sole propagator shares the authoritative
	 * cursor store, and explicit operator policy grants an inbound Peer that one view.
	 * The Peer must be able to query the announced root and acquire its full value tree
	 * from the same store; otherwise larger query results cannot be consumed.
	 */
	@Test
	public void testPublicSinglePropagatorSharesNodeStore() throws Exception {
		Blob branch = Blobs.createRandom(400);
		ASet<ACell> expected = Sets.of(branch);
		setNodeServer = new TestNode<>(SetLattice.create(), store);
		allowSingleGroupInbound(setNodeServer);
		setNodeServer.launch();

		LatticePropagator propagator = propagator(setNodeServer);
		assertNotNull(propagator);
		assertSame(store, propagator.getStore(),
			"the application group should share the authoritative cursor store");

		setNodeServer.mergeValue(expected);
		syncAndAwaitPropagator(setNodeServer);
		Hash rootHash = expected.getHash();

		try (AStore peerStore = new MemoryStore();
				ConvexRemote peer = ConvexRemote.connect(address(setNodeServer))) {
			peer.setStore(peerStore);
			AVector<?> query = Vectors.create(
				MessageTag.LATTICE_QUERY, CVMLong.create(70), Vectors.empty());
			Result result = peer.message(Message.create(MessageType.LATTICE_QUERY, query))
				.get(5, TimeUnit.SECONDS);

			assertFalse(result.isError());
			assertEquals(rootHash, result.getValue().getHash(),
				"the public view should be the sole propagator's announced root");
			ACell acquired = peer.acquire(rootHash, peerStore).get(5, TimeUnit.SECONDS);
			assertEquals(expected, acquired);
			assertNotNull(peerStore.refForHash(branch.getHash()),
				"missing branches should be served from the selected shared store");
		}
	}
	
	/**
	 * An inbound listener connection has no propagator identity, so it must not gain
	 * accidental access to the NodeServer's primary store.
	 */
	@Test
	public void testUnscopedDataRequestCannotReadPrimaryStore() throws Exception {
		Blob privateValue = Cells.persist(Blobs.createRandom(400), store);
		maxNodeServer = new TestNode<>(MaxLattice.create(), store);
		maxNodeServer.launch();

		try (ConvexRemote convex = ConvexRemote.connect(address(maxNodeServer))) {
			Message request = Message.createDataRequest(CVMLong.create(71), privateValue.getHash());
			Result denied=convex.message(request).get(5,TimeUnit.SECONDS);
			assertEquals(ErrorCodes.TRUST,denied.getErrorCode());
			assertEquals(CVMLong.create(71),denied.getID());
		}
	}

	/** Unverified public clients cannot pre-seed the propagator store with DATA. */
	@Test
	public void testUnverifiedDataDoesNotPersist() throws Exception {
		maxNodeServer = new TestNode<>(MaxLattice.create(), store);
		allowSingleGroupInbound(maxNodeServer);
		maxNodeServer.launch();
		Blob unsolicited=Blobs.createRandom(400);

		try (ConvexRemote convex = ConvexRemote.connect(address(maxNodeServer))) {
			assertTrue(convex.trySend(Message.createDataMessage(
				List.of(unsolicited),(int)CPoSConstants.MAX_MESSAGE_LENGTH)));

			// A following request is an ordered-dispatch barrier; no timing wait is needed.
			AVector<?> query=Vectors.create(MessageTag.LATTICE_QUERY,
				CVMLong.create(701),Vectors.empty());
			assertFalse(convex.message(Message.create(MessageType.LATTICE_QUERY,query))
				.get(5,TimeUnit.SECONDS).isError());
			assertNull(store.refForHash(unsolicited.getHash()));
		}
	}

	/**
	 * Which values are wanted is the application's decision, not the transport's: a
	 * value no application takes leaves the root unchanged, and the delivery still
	 * completes without counting as a rejection.
	 */
	@Test
	public void testApplicationTakingNothingLeavesRootUnchanged() throws Exception {
		try (AStore ingressStore=new MemoryStore();
				LatticeHost<ASet<ACell>> host=LatticeHost.create(Sets.empty(),ingressStore)) {
			ASet<ACell> value=Sets.of(Blobs.createRandom(400));
			var indifferent=new ALatticeApplication<ASet<ACell>>(host.cursor().fork()) {
				@Override public ASet<ACell> merge(ACell incoming) { return cursor().get(); }
			};
			host.addApplication(indifferent);
			try (NodeServer<ASet<ACell>> node=new TestNode<>(host,null)) {
				LatticePropagator ingress=unattachedPropagator(node);
				node.addPropagator(ingress);
				selectInboundPropagator(node,connection -> ingress);
				node.launch();
				try (ConvexRemote peer=ConvexRemote.connect(address(node))) {
					AVector<?> payload=Vectors.create(MessageTag.LATTICE_VALUE,
						null,Vectors.empty(),value);
					Result result=peer.request(Message.create(
						MessageType.LATTICE_VALUE,payload)).get(5,TimeUnit.SECONDS);
					assertFalse(result.isError());
					assertEquals(0L,ingress.getInboundStats().mergesRejected());
					assertTrue(node.getLocalValue().isEmpty());
				}
			}
		}
	}

	/** An assigned listener connection reads only its selected propagator store. */
	@Test
	public void testInboundDataRequestUsesSelectedPropagatorStore() throws Exception {
		try (AStore primaryStore = new MemoryStore();
				AStore publicStore = new MemoryStore()) {
			Blob privateValue = Cells.persist(Blobs.createRandom(400), primaryStore);
			Blob publicValue = Cells.persist(Blobs.createRandom(400), publicStore);
			LatticePropagator primary = new LatticePropagator(primaryStore);
			LatticePropagator publicPropagator = new LatticePropagator(publicStore);

			try (NodeServer<AInteger> node = new TestNode<>(MaxLattice.create(), primaryStore)) {
				node.addPropagator(primary);
				node.addPropagator(publicPropagator);
				selectInboundPropagator(node,connection -> publicPropagator);
				node.launch();

				try (ConvexRemote peer = ConvexRemote.connect(address(node))) {
					Message request = Message.createDataRequest(CVMLong.create(74),
						publicValue.getHash(), privateValue.getHash());
					Result result = peer.message(request).get(5, TimeUnit.SECONDS);
					AVector<?> values = result.getValue();

					assertFalse(result.isError());
					assertEquals(publicValue, values.get(0));
					assertNull(values.get(1),
						"an assigned public connection must not search the primary store");
				}
			}
		}
	}

	/** An unassigned connection cannot select the primary lattice query view. */
	@Test
	public void testUnscopedLatticeQueryCannotReadPrimaryView() throws Exception {
		maxNodeServer = new TestNode<>(MaxLattice.create(), store);
		maxNodeServer.launch();

		try (ConvexRemote convex = ConvexRemote.connect(address(maxNodeServer))) {
			AVector<?> payload = Vectors.create(
				MessageTag.LATTICE_QUERY, CVMLong.create(73), Vectors.empty());
			Result denied=convex.message(Message.create(MessageType.LATTICE_QUERY,payload))
				.get(5,TimeUnit.SECONDS);
			assertEquals(ErrorCodes.TRUST,denied.getErrorCode());
			assertEquals(CVMLong.create(73),denied.getID());
		}
	}

	/**
	 * A configured propagator connection serves reverse requests from its own store
	 * and does not search another propagator's store. Futures provide deterministic
	 * synchronisation with both network directions and the virtual request worker.
	 */
	@Test
	public void testPropagatorDataRequestUsesOnlyItsStore() throws Exception {
		try (AStore allowedStore = new MemoryStore();
				AStore otherStore = new MemoryStore();
				AStore decodeStore = new MemoryStore();
				NettyServer requester = new NettyServer(0)) {
			Blob allowed = Cells.persist(Blobs.createRandom(400), allowedStore);
			Blob other = Cells.persist(Blobs.createRandom(400), otherStore);
			CompletableFuture<AConnection> reverseConnection = new CompletableFuture<>();
			CompletableFuture<Message> responseFuture = new CompletableFuture<>();

			requester.setReceiveAction(message -> {
				try {
					if (message.getResultID() != null) {
						responseFuture.complete(message);
					} else {
						reverseConnection.complete(message.getConnection());
					}
				} catch (Exception e) {
					responseFuture.completeExceptionally(e);
					reverseConnection.completeExceptionally(e);
				}
			});
			requester.launch();

			LatticeConnectionManager manager = new LatticeConnectionManager(allowedStore);
			ConvexRemote peer = ConvexRemote.connect(requester.getHostAddress());
			try {
				manager.addPeer(AKeyPair.generate().getAccountKey(), peer);
				assertTrue(peer.trySend(Message.createPing(1)));

				AConnection connection = reverseConnection.get(5, TimeUnit.SECONDS);
				Message request = Message.createDataRequest(CVMLong.create(72),
					allowed.getHash(), other.getHash());
				assertTrue(connection.sendMessage(request));

				Message response = responseFuture.get(5, TimeUnit.SECONDS);
				response.getPayload(decodeStore);
				Result result = response.toResult();
				AVector<?> values = result.getValue();
				assertEquals(CVMLong.create(72), result.getID());
				assertEquals(allowed, values.get(0),
					"data announced to this propagator should be serviceable");
				assertNull(values.get(1),
					"the manager must not search a different propagator store");
			} finally {
				assertAll("Close the manager and its peer",manager::close,peer::close);
			}
		}
	}

	/**
	 * Reverse DATA_REQUESTs over every route draw on one pool: with it held by one
	 * route, another route's request waits rather than being refused, and is served
	 * once the pool is free again. Each request reports what it needs as it is
	 * delivered, so no step depends on timing.
	 */
	@Test
	public void testReverseDataRequestsShareOnePool() throws Exception {
		try (BlockingReadMemoryStore servingStore = new BlockingReadMemoryStore();
				LatticeConnectionManager manager = new LatticeConnectionManager(servingStore)) {
			manager.setDataRequestLimit(1);
			Blob value = Cells.persist(Blobs.createRandom(400), servingStore);
			servingStore.blockedHash = value.getHash();
			var route0 = manager.dataRequestDelivery();
			var route1 = manager.dataRequestDelivery();
			ScriptedPeer peer = new ScriptedPeer();
			try {
				assertNull(route0.apply(dataRequest(81, value, peer)));
				// Route 0's request holds the pool's only permit at the store gate
				assertTrue(servingStore.requested.await(5, TimeUnit.SECONDS));
				Message waiting = dataRequest(82, value, peer);
				Predicate<Message> retry = route1.apply(waiting);
				assertNotNull(retry, "a request finding the pool taken waits rather than being refused");
				CompletableFuture<Boolean> taken = testAsync(retry, waiting);

				servingStore.release.countDown();
				assertTrue(taken.get(5, TimeUnit.SECONDS));
				assertServed(value, peer.awaitResult(81));
				assertServed(value, peer.awaitResult(82));
			} finally {
				servingStore.release.countDown();
			}
		}
	}

	/** One route holds at most a quarter of the pool, so another route is served while the first waits. */
	@Test
	public void testReverseDataRequestRouteShare() throws Exception {
		try (BlockingReadMemoryStore servingStore = new BlockingReadMemoryStore();
				LatticeConnectionManager manager = new LatticeConnectionManager(servingStore)) {
			manager.setDataRequestLimit(8);
			Blob value = Cells.persist(Blobs.createRandom(400), servingStore);
			servingStore.blockedHash = value.getHash();
			var route0 = manager.dataRequestDelivery();
			var route1 = manager.dataRequestDelivery();
			ScriptedPeer peer = new ScriptedPeer();
			try {
				// The first two hold route 0's share of two behind the store gate
				assertNull(route0.apply(dataRequest(81, value, peer)));
				assertNull(route0.apply(dataRequest(82, value, peer)));
				Message third = dataRequest(83, value, peer);
				Predicate<Message> retry = route0.apply(third);
				assertNotNull(retry, "a route beyond its share waits though the pool has permits to spare");
				assertNull(route1.apply(dataRequest(84, value, peer)), "another route is served at once");
				CompletableFuture<Boolean> taken = testAsync(retry, third);

				servingStore.release.countDown();
				assertTrue(taken.get(5, TimeUnit.SECONDS));
				for (long id = 81; id <= 84; id++) assertServed(value, peer.awaitResult(id));
			} finally {
				servingStore.release.countDown();
			}
		}
	}

	/** A request that gives up waiting returns what it took, so later requests on its route are served. */
	@Test
	public void testAbandonedDataRequestWaitReturnsPermits() throws Exception {
		try (BlockingReadMemoryStore servingStore = new BlockingReadMemoryStore();
				LatticeConnectionManager manager = new LatticeConnectionManager(servingStore)) {
			manager.setDataRequestLimit(1);
			Blob value = Cells.persist(Blobs.createRandom(400), servingStore);
			servingStore.blockedHash = value.getHash();
			var route0 = manager.dataRequestDelivery();
			var route1 = manager.dataRequestDelivery();
			ScriptedPeer peer = new ScriptedPeer();
			try {
				assertNull(route0.apply(dataRequest(81, value, peer)));
				assertTrue(servingStore.requested.await(5, TimeUnit.SECONDS));
				Message abandoned = dataRequest(82, value, peer);
				Predicate<Message> retry = route1.apply(abandoned);
				assertNotNull(retry);
				CompletableFuture<Boolean> gaveUp = new CompletableFuture<>();
				Thread waiter = Thread.ofVirtual().start(() -> gaveUp.complete(retry.test(abandoned)));
				// Parked only for the pool, so it already holds its route's permit
				awaitTimedWait(waiter);
				waiter.interrupt();
				assertFalse(gaveUp.get(5, TimeUnit.SECONDS), "an interrupted wait gives up");

				servingStore.release.countDown();
				assertServed(value, peer.awaitResult(81));
				Message later = dataRequest(83, value, peer);
				Predicate<Message> laterRetry = route1.apply(later);
				if (laterRetry != null) assertTrue(laterRetry.test(later));
				assertServed(value, peer.awaitResult(83));
			} finally {
				servingStore.release.countDown();
			}
		}
	}

	/** Closing the manager waits for a request being served, which reads the store uninterrupted. */
	@Test
	public void testCloseWaitsForADataRequestBeingServed() throws Exception {
		try (BlockingReadMemoryStore servingStore = new BlockingReadMemoryStore()) {
			LatticeConnectionManager manager = new LatticeConnectionManager(servingStore);
			Blob value = Cells.persist(Blobs.createRandom(400), servingStore);
			servingStore.blockedHash = value.getHash();
			ScriptedPeer peer = new ScriptedPeer();
			Thread closer = null;
			try {
				assertNull(manager.dataRequestDelivery().apply(dataRequest(81, value, peer)));
				assertTrue(servingStore.requested.await(5, TimeUnit.SECONDS));
				closer = Thread.ofVirtual().start(manager::close);
				while (closer.getState() != Thread.State.TIMED_WAITING) {
					assertTrue(closer.isAlive(), "closing waits for the request being served");
					Thread.onSpinWait();
				}
				servingStore.release.countDown();
				closer.join();
				assertServed(value, peer.awaitResult(81));
			} finally {
				servingStore.release.countDown();
				if (closer == null) {
					manager.close();
				} else {
					// After the release, which its close waits for; before the store closes
					closer.join();
				}
			}
		}
	}

	/** A data request arriving once the manager has closed is dropped, never served from a store that may be closed. */
	@Test
	public void testDataRequestAfterCloseIsDropped() throws Exception {
		try (BlockingReadMemoryStore servingStore = new BlockingReadMemoryStore()) {
			LatticeConnectionManager manager = new LatticeConnectionManager(servingStore);
			Blob value = Cells.persist(Blobs.createRandom(400), servingStore);
			// A request served despite the close would stay at the store gate, still counted
			servingStore.blockedHash = value.getHash();
			var route = manager.dataRequestDelivery();
			manager.close();
			try {
				assertNull(route.apply(dataRequest(81, value, new ScriptedPeer())), "a dropped request asks for no retry");
				assertEquals(0, manager.getDataRequestCount(), "a data request was served after close");
			} finally {
				servingStore.release.countDown();
			}
		}
	}

	@Test
	public void testReverseHashReadChecksCurrentPolicy() throws Exception {
		LatticePropagator group=launchTwoRejectGroup(store,1);
		Blob value=Cells.persist(Blobs.createRandom(400),store);
		var route=group.getConnectionManager().dataRequestDelivery();
		ScriptedPeer peer=new ScriptedPeer();
		group.setPolicy(LatticeGroupPolicy.CLOSED);
		assertNull(route.apply(dataRequest(1,value,peer)));
		assertEquals(ErrorCodes.TRUST,peer.awaitResult(1).getErrorCode());
		var failure=new IllegalStateException("unavailable");
		group.setPolicy(LatticeGroupPolicy.CLOSED.withRead(key -> { throw failure; }));
		assertNull(route.apply(dataRequest(2,value,peer)));
		assertEquals(ErrorCodes.EXCEPTION,peer.awaitResult(2).getErrorCode());
		assertSame(failure,group.getStatus().lastFailure().cause());
		group.setPolicy(LatticeGroupPolicy.CLOSED.withRead(peer.getTrustedKey()::equals));
		assertNull(route.apply(dataRequest(3,value,peer)));
		assertServed(value,peer.awaitResult(3));
	}

	private static Message dataRequest(long id, Blob value, AConnection connection) {
		return Message.createDataRequest(CVMLong.create(id), value.getHash()).withConnection(connection);
	}

	/** Spins until a thread parks with a timeout, the only wait it can reach here. */
	private static void awaitTimedWait(Thread thread) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (thread.getState() != Thread.State.TIMED_WAITING) {
			assertTrue(System.nanoTime() < deadline, "the thread should wait for a permit");
			Thread.onSpinWait();
		}
	}

	/** Runs a delivery's retry on its own thread, as a paused connection does. */
	private static CompletableFuture<Boolean> testAsync(Predicate<Message> retry, Message message) {
		return CompletableFuture.supplyAsync(() -> retry.test(message), task -> Thread.ofVirtual().start(task));
	}

	private static void assertServed(Blob value, Result result) {
		assertFalse(result.isError(), "expected data, got " + result);
		assertEquals(value, ((AVector<?>) result.getValue()).get(0));
	}

	/**
	 * An unverified connection may submit a complete lattice value, but cannot
	 * trigger missing-cell acquisition into any node store.
	 */
	@Test
	public void testUnverifiedIncompleteValueDoesNotAcquire() throws Exception {
		try (AStore primaryStore = new MemoryStore();
				AStore ingressStore = new MemoryStore();
				BlockingReadMemoryStore sourceStore = new BlockingReadMemoryStore()) {
			Blob missingBranch = Blobs.createRandom(400);
			ASet<ACell> remoteValue = Sets.of(missingBranch);
			remoteValue = Cells.persist(remoteValue, sourceStore);
			sourceStore.blockedHash = missingBranch.getHash();

			LatticePropagator primary = new LatticePropagator(primaryStore);
			LatticePropagator ingress = new LatticePropagator(ingressStore);
			try (NodeServer<ASet<ACell>> receiver = new TestNode<>(
					SetLattice.create(),primaryStore)) {
				receiver.addPropagator(primary);
				receiver.addPropagator(ingress);
				selectInboundPropagator(receiver,connection -> ingress);
				receiver.launch();

				LatticeConnectionManager sourceManager = new LatticeConnectionManager(sourceStore);
				ConvexRemote source = ConvexRemote.connect(address(receiver));
				try {
					sourceManager.addPeer(AKeyPair.generate().getAccountKey(), source);
					AVector<?> payload = Vectors.create(
						MessageTag.LATTICE_VALUE, null, Vectors.empty(), remoteValue);
					// Encode only the protocol root. The large Blob remains an indirect
					// reference which an unverified receiver must reject.
					Message partial = Message.create(
						MessageType.LATTICE_VALUE, payload, payload.getEncoding());
					assertTrue(source.trySend(partial));
					// A correlated ping on the same ordered connection is the processing
					// barrier; no timing poll or sleep is needed.
					Result barrier=source.message(Message.createPing(81))
						.get(5,TimeUnit.SECONDS);
					assertFalse(barrier.isError());
					assertEquals(1L,sourceStore.requested.getCount(),
						"unverified input must not start missing-data acquisition");
					assertTrue(receiver.getLocalValue().isEmpty(),
						"partial data must never reach the lattice cursor");
					assertNull(primaryStore.refForHash(missingBranch.getHash()),
						"acquisition must not deposit unvalidated data in the primary store");
					assertNull(ingressStore.refForHash(missingBranch.getHash()),
						"the withheld branch should not appear before its response arrives");
				} finally {
					sourceStore.release.countDown();
					assertAll("Close the source's manager and route",sourceManager::close,source::close);
				}
			}
		}
	}

	/**
	 * NodeServer owns each inbound Acquiror until its worker has actually stopped.
	 * This models a store operation that cannot honour interruption immediately: the
	 * first close must report an incomplete shutdown, and a retry is safe once the
	 * operation reaches its controlled completion point.
	 */
	@Test
	public void testCloseWaitsForInboundAcquirorTermination() throws Exception {
		MemoryStore primaryStore = new MemoryStore();
		BlockingAcquisitionMemoryStore ingressStore = new BlockingAcquisitionMemoryStore();
		MemoryStore sourceStore = new MemoryStore();
		NodeServer<ASet<ACell>> receiver = null;
		LatticeConnectionManager sourceManager = null;
		ConvexRemote source = null;
		try {
			Blob missingBranch = Blobs.createRandom(400);
			ASet<ACell> remoteValue = Cells.persist(Sets.of(missingBranch), sourceStore);
			// Acquisition should target the precise missing leaf reported by decoding,
			// without dereferencing the incomplete lattice value a second time.
			ingressStore.blockedHash = missingBranch.getHash();

			NodeConfig config=NodeConfig.port(0);
			LatticePropagatorConfig groupConfig=LatticePropagatorConfig.create(Maps.of(
				LatticePropagatorConfig.INBOUND_SHUTDOWN_TIMEOUT,CVMLong.create(100)));
			LatticePropagator primary = new LatticePropagator(primaryStore,groupConfig);
			LatticePropagator ingress = new LatticePropagator(ingressStore,groupConfig);
			receiver = new TestNode<>(SetLattice.create(), primaryStore, config);
			receiver.addPropagator(primary);
			receiver.addPropagator(ingress);
			AKeyPair sourceKey=AKeyPair.generate();
			selectInboundPropagator(receiver,connection -> {
				connection.setTrustedKey(sourceKey.getAccountKey());
				return ingress;
			});
			receiver.launch();

			sourceManager = new LatticeConnectionManager(sourceStore);
			source = ConvexRemote.connect(address(receiver));
			sourceManager.addPeer(sourceKey.getAccountKey(), source);

			AVector<?> payload = Vectors.create(
				MessageTag.LATTICE_VALUE, null, Vectors.empty(), remoteValue);
			Message partial = Message.create(
				MessageType.LATTICE_VALUE, payload, payload.getEncoding());
			assertTrue(source.trySend(partial));
			assertTrue(ingressStore.acquisitionReadEntered.await(5, TimeUnit.SECONDS),
				"the inbound Acquiror should enter the controlled store operation");

			// The group warns that its acquisition did not stop in time
			try (ExpectedLogs logs=ExpectedLogs.onThreads(LatticePropagator.class.getName(),Thread.currentThread()).open()) {
				receiver.close();
			}
			assertEquals(NodeServer.LifecycleState.STOPPED,receiver.getLifecycleState(),
				"a failed policy-group drain must not strand the node lifecycle");
			assertTrue(receiver.getLocalValue().isEmpty(),
				"an acquisition cancelled during shutdown must never merge");
			assertNull(primaryStore.refForHash(missingBranch.getHash()),
				"cancelled acquisition must not expose data to the primary store");

			ingressStore.release();
			assertTrue(ingressStore.acquisitionReadFinished.await(5, TimeUnit.SECONDS));
			receiver.close();
		} finally {
			ingressStore.release();
			NodeServer<ASet<ACell>> openedReceiver=receiver;
			LatticeConnectionManager openedManager=sourceManager;
			ConvexRemote openedSource=source;
			assertAll("Close the receiver, the source and the stores",
				() -> { if (openedReceiver != null) openedReceiver.close(); },
				() -> { if (openedManager != null) openedManager.close(); },
				() -> { if (openedSource != null) openedSource.close(); },
				sourceStore::close,
				ingressStore::close,
				primaryStore::close);
		}
	}

	/**
	 * Closing a node must not interrupt an ingress worker inside a store write: an
	 * interrupt during Etch channel I/O closes the file channel for every user of
	 * the store (#776). The worker outlives the drain timeout and is left to finish.
	 */
	@Test
	public void testCloseDoesNotInterruptIngressStoreWrite() throws Exception {
		MemoryStore primaryStore = new MemoryStore();
		BlockingWriteStore ingressStore = new BlockingWriteStore("Lattice propagator ingress");
		NodeServer<ASet<ACell>> receiver = null;
		ConvexRemote source = null;
		try {
			LatticePropagatorConfig groupConfig=LatticePropagatorConfig.create(Maps.of(
				LatticePropagatorConfig.INBOUND_SHUTDOWN_TIMEOUT,CVMLong.create(100)));
			LatticePropagator primary = new LatticePropagator(primaryStore,groupConfig);
			LatticePropagator ingress = new LatticePropagator(ingressStore,groupConfig);
			receiver = new TestNode<>(SetLattice.create(), primaryStore, NodeConfig.port(0));
			receiver.addPropagator(primary);
			receiver.addPropagator(ingress);
			selectInboundPropagator(receiver,connection -> ingress);
			receiver.launch();

			// A complete, embedded value is accepted from an unverified connection and
			// persisted into the group's store by the ingress worker.
			source = ConvexRemote.connect(address(receiver));
			AVector<?> payload = Vectors.create(
				MessageTag.LATTICE_VALUE, null, Vectors.empty(), Sets.of(CVMLong.create(776)));
			assertTrue(source.trySend(Message.create(
				MessageType.LATTICE_VALUE, payload, payload.getEncoding())));
			assertTrue(ingressStore.entered.await(5, TimeUnit.SECONDS),
				"the ingress worker should enter the controlled store write");

			// The group warns that its ingress did not drain in time
			try (ExpectedLogs logs=ExpectedLogs.onThreads(LatticePropagator.class.getName(),Thread.currentThread()).open()) {
				receiver.close();
			}
			assertEquals(NodeServer.LifecycleState.STOPPED,receiver.getLifecycleState());

			ingressStore.release();
			assertTrue(ingressStore.finished.await(5, TimeUnit.SECONDS));
			assertFalse(ingressStore.wasInterrupted(), "node close must never interrupt store I/O");

			ingressStore.heldThread().join(5000);
			assertFalse(ingressStore.heldThread().isAlive(), "the ingress worker should finish its message");
		} finally {
			ingressStore.release();
			NodeServer<ASet<ACell>> openedReceiver=receiver;
			ConvexRemote openedSource=source;
			assertAll("Close the receiver, the source and the stores",
				() -> { if (openedReceiver != null) openedReceiver.close(); },
				() -> { if (openedSource != null) openedSource.close(); },
				ingressStore::close,
				primaryStore::close);
		}
	}

	// ===== #567: public URL validation =====

	/**
	 * The URL validator accepts public hosts (hostnames it does not resolve, and public IP
	 * literals) and rejects loopback / private / link-local / malformed URLs.
	 */
	@Test
	public void testPublicURLValidation() {
		// Acceptable: public hostname (never resolved) and a public IP literal
		assertNull(NodeConfig.validatePublicURL("tcp://peer.example.com:18888", false));
		assertNull(NodeConfig.validatePublicURL("tcp://93.184.216.34:18888", false));
		assertNull(NodeConfig.validatePublicURL("tcp://[2001:db8::1]:18888", false));
		// A public hostname that happens to boundary the 172.16/12 range on either side
		assertNull(NodeConfig.validatePublicURL("tcp://172.15.0.1:18888", false));
		assertNull(NodeConfig.validatePublicURL("tcp://172.32.0.1:18888", false));

		// Rejected: localhost and loopback
		assertNotNull(NodeConfig.validatePublicURL("tcp://localhost:18888", false));
		assertNotNull(NodeConfig.validatePublicURL("tcp://127.0.0.1:18888", false));
		assertNotNull(NodeConfig.validatePublicURL("tcp://[::1]:18888", false));
		// Rejected: loopback written as a whole number, a root-qualified name or an IPv4-mapped address
		assertNotNull(NodeConfig.validatePublicURL("tcp://2130706433:18888", false));
		assertNotNull(NodeConfig.validatePublicURL("tcp://localhost.:18888", false));
		assertNotNull(NodeConfig.validatePublicURL("tcp://[::ffff:127.0.0.1]:18888", false));
		assertNotNull(NodeConfig.validatePublicURL("tcp://127.1:18888", false));
		// Rejected: RFC1918 private ranges
		assertNotNull(NodeConfig.validatePublicURL("tcp://10.1.2.3:18888", false));
		assertNotNull(NodeConfig.validatePublicURL("tcp://172.20.0.1:18888", false));
		assertNotNull(NodeConfig.validatePublicURL("tcp://192.168.1.1:18888", false));
		// Rejected: link-local, wildcard, IPv6 ULA
		assertNotNull(NodeConfig.validatePublicURL("tcp://169.254.1.1:18888", false));
		assertNotNull(NodeConfig.validatePublicURL("tcp://0.0.0.0:18888", false));
		assertNotNull(NodeConfig.validatePublicURL("tcp://[fc00::1]:18888", false));
		// Rejected: missing scheme / host / port, malformed
		assertNotNull(NodeConfig.validatePublicURL("peer.example.com", false));
		assertNotNull(NodeConfig.validatePublicURL("tcp://peer.example.com", false));
		assertNotNull(NodeConfig.validatePublicURL("ht tp://bad host", false));
		assertNotNull(NodeConfig.validatePublicURL("", false));
		assertNotNull(NodeConfig.validatePublicURL(null, false));

		// allowPrivate override: private addresses become acceptable, malformed still rejected
		assertNull(NodeConfig.validatePublicURL("tcp://localhost:18888", true));
		assertNull(NodeConfig.validatePublicURL("tcp://192.168.1.1:18888", true));
		assertNotNull(NodeConfig.validatePublicURL("tcp://peer.example.com", true)); // still missing port
	}

	/**
	 * A host is resolved once to an address that may be dialled unasked: never a private
	 * one, whatever name or spelling leads to it.
	 */
	@Test
	public void testPublicAddressResolution() throws Exception {
		java.net.InetAddress open=java.net.InetAddress.getByAddress("peer.example",new byte[] {93,(byte)184,(byte)216,34});
		java.net.InetAddress loopback=java.net.InetAddress.getByAddress("peer.example",new byte[] {127,0,0,1});
		java.net.InetAddress lan=java.net.InetAddress.getByAddress("peer.example",new byte[] {(byte)192,(byte)168,1,1});

		// Literals, as the JDK reads them without a lookup
		for (String host:new String[] {"127.0.0.1","127.1","2130706433","10.0.0.5","172.20.0.1","192.168.1.1",
				"169.254.169.254","0.0.0.0","0","[::1]","[::ffff:127.0.0.1]","[fc00::1]","[fe80::1]"}) {
			assertThrows(java.io.IOException.class,() -> NodeConfig.publicAddress(host),host);
		}
		assertEquals("93.184.216.34",NodeConfig.publicAddress("93.184.216.34").getHostAddress());

		// A name is judged by where it leads, and keeps its name for TLS
		assertThrows(java.io.IOException.class,
			() -> NodeConfig.publicAddress("peer.example",host -> new java.net.InetAddress[] {loopback}));
		assertThrows(java.io.IOException.class,
			() -> NodeConfig.publicAddress("peer.example",host -> new java.net.InetAddress[] {lan,loopback}));
		java.net.InetAddress chosen=NodeConfig.publicAddress("peer.example",host -> new java.net.InetAddress[] {open});
		assertSame(open,chosen);
		assertEquals("peer.example",chosen.getHostName());

		// A name with public and private addresses is dialled only at a public one
		assertSame(open,NodeConfig.publicAddress("peer.example",host -> new java.net.InetAddress[] {loopback,open,lan}));

		// A name whose answer changes is looked up once, so the address checked is the address returned
		java.util.concurrent.atomic.AtomicInteger lookups=new java.util.concurrent.atomic.AtomicInteger();
		NodeConfig.Lookup changing=host -> new java.net.InetAddress[] {(lookups.getAndIncrement()==0)?open:loopback};
		assertSame(open,NodeConfig.publicAddress("peer.example",changing));
		assertEquals(1,lookups.get());
	}

	@Test
	public void testLatticeHostSyncPersistsBeforeLaunch() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
		maxNodeServer.getCursor().set(CVMLong.create(42));

		maxNodeServer.getHost().sync();

		assertEquals(CVMLong.create(42),store.getRootData());
	}

	@Test
	public void testPropagationGroupMayUseIndependentServingStore() {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,NodeConfig.port(-1));
		try (AStore otherStore=new MemoryStore()) {
			LatticePropagator publicView=new LatticePropagator(otherStore);
			maxNodeServer.addPropagator(publicView);
			assertSame(otherStore,publicView.getStore());
		}
	}

	/**
	 * Lifecycle state is explicit. Groups are added before launch or while running,
	 * each once, and a stopped node relaunches with the groups it kept.
	 */
	@Test
	public void testGroupsAreAddedBeforeLaunchOrWhileRunning() throws Exception {
		try (MemoryStore testStore=new MemoryStore();
				NodeServer<AInteger> node=new TestNode<>(MaxLattice.create(),testStore,NodeConfig.port(-1))) {
			LatticePropagator primary=new LatticePropagator(testStore,LatticePropagatorConfig.create());
			node.addPropagator(primary);
			assertEquals(NodeServer.LifecycleState.NEW,node.getLifecycleState());
			assertThrows(UnsupportedOperationException.class,node.getPropagators()::clear,
				"callers must not be able to reorder or remove attached propagators");

			node.launch();
			assertEquals(NodeServer.LifecycleState.RUNNING,node.getLifecycleState());
			node.addPropagator(new LatticePropagator(testStore));
			assertEquals(2,node.getPropagators().size());
			assertTrue(node.getPropagators().get(1).isRunning(),"a group added while running starts at once");
			assertThrows(IllegalArgumentException.class,() -> node.addPropagator(primary));

			node.close();
			assertEquals(NodeServer.LifecycleState.STOPPED,node.getLifecycleState());
			assertThrows(IllegalStateException.class,
				() -> node.addPropagator(new LatticePropagator(testStore)),
				"adding groups requires a new or running node");

			node.launch();
			assertEquals(NodeServer.LifecycleState.RUNNING,node.getLifecycleState(),
				"a stopped node may relaunch with its retained groups");
		}
	}

	// ===== #566: per-connection metrics & circuit-breaker =====

	/** Minimal AConnection test double: records close(), never actually sends. */
	static final class RecordingConnection extends AConnection {
		volatile boolean closed = false;
		final AtomicInteger sent = new AtomicInteger();
		@Override public boolean sendMessage(Message msg) { return true; }
		@Override public boolean trySendMessage(Message msg) { sent.incrementAndGet(); return true; }
		@Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress("192.0.2.1", 30000); }
		@Override public boolean isClosed() { return closed; }
		@Override public void close() { closed = true; }
		@Override public long getReceivedCount() { return 0; }
	}

	/**
	 * A trusted peer whose data requests the test answers, or refuses to send, and
	 * which collects the results returned to it by ID.
	 */
	static final class ScriptedPeer extends AConnection {
		final LinkedBlockingQueue<Message> requests = new LinkedBlockingQueue<>();
		final ConcurrentHashMap<ACell,CompletableFuture<Result>> results = new ConcurrentHashMap<>();
		volatile boolean refuseSends = false;
		volatile boolean closed = false;
		/** Thrown once, by the next attempt to return a result. */
		volatile Error onReply = null;

		ScriptedPeer() {
			this(AKeyPair.generate().getAccountKey());
		}

		ScriptedPeer(AccountKey key) {
			setTrustedKey(key);
		}

		@Override public boolean sendMessage(Message msg) {
			if (refuseSends) return false;
			requests.add(msg);
			return true;
		}

		@Override public boolean trySendMessage(Message msg) {
			if (msg.getType() == MessageType.RESULT) {
				Error replying = onReply;
				if (replying != null) {
					onReply = null;
					throw replying;
				}
				Result result = msg.toResult();
				result(result.getID()).complete(result);
			}
			return true;
		}

		CompletableFuture<Result> result(ACell id) {
			return results.computeIfAbsent(id, key -> new CompletableFuture<>());
		}

		Result awaitResult(long id) throws Exception {
			return result(CVMLong.create(id)).get(5, TimeUnit.SECONDS);
		}

		void answerNextRequest(Result reply) throws Exception {
			Message request = requests.poll(5, TimeUnit.SECONDS);
			assertNotNull(request, "the endpoint should request the missing data");
			Message response = Message.createResult(reply.withID(request.getRequestID())).withConnection(this);
			assertTrue(completeRequest(response));
		}

		@Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress("192.0.2.2", 30000); }
		@Override public boolean isClosed() { return closed; }
		@Override public void close() { closed = true; }
		@Override public long getReceivedCount() { return 0; }
	}

	/** Store gate used to make the DATA_REQUEST/acquire/merge transition deterministic. */
	static final class BlockingReadMemoryStore extends MemoryStore {
		final CountDownLatch requested = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		volatile Hash blockedHash;

		@Override
		public <T extends ACell> Ref<T> refForHash(Hash hash) {
			if (blockedHash != null && blockedHash.equals(hash)) {
				requested.countDown();
				boolean interrupted = false;
				while (true) {
					try {
						release.await();
						break;
					} catch (InterruptedException e) {
						interrupted = true;
					}
				}
				if (interrupted) Thread.currentThread().interrupt();
			}
			return super.refForHash(hash);
		}
	}

	/** Store gate for proving shutdown waits for the Acquiror's store access. */
	static final class BlockingAcquisitionMemoryStore extends MemoryStore {
		final CountDownLatch acquisitionReadEntered = new CountDownLatch(1);
		final CountDownLatch acquisitionReadFinished = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		volatile Hash blockedHash;

		@Override
		public <T extends ACell> Ref<T> refForHash(Hash hash) {
			if (blockedHash != null && blockedHash.equals(hash)
					&& "Acquiror".equals(Thread.currentThread().getName())) {
				acquisitionReadEntered.countDown();
				boolean interrupted = false;
				while (true) {
					try {
						release.await();
						break;
					} catch (InterruptedException e) {
						// Model a store call that can only stop at its own safe boundary.
						interrupted = true;
					}
				}
				if (interrupted) Thread.currentThread().interrupt();
				acquisitionReadFinished.countDown();
			}
			return super.refForHash(hash);
		}

		void release() {
			release.countDown();
		}
	}

	/** A failed publication checkpoint must roll back every node-owned service. */
	@Test
	public void testPublicationFailureAbortsLaunch() throws Exception {
		FailingMemoryStore testStore = new FailingMemoryStore();
		testStore.failOnRootWrite = 1; // generic initial root publication fails
		NodeConfig cfg = NodeConfig.create();
		NodeServer<Index<Keyword, ACell>> node = new TestNode<>(Lattice.ROOT, testStore, cfg);

		try {
			assertThrows(StoreException.class, node::launch);
			assertFalse(node.isRunning(), "a failed launch must not report a live node");
			assertEquals(NodeServer.LifecycleState.STOPPED, node.getLifecycleState(),
				"complete launch rollback must publish a retryable stopped state");
			testStore.failOnRootWrite = -1;
			node.launch();
			assertTrue(node.isRunning(), "the same NodeServer should be launchable after cleanup");
		} finally {
			testStore.failOnRootWrite = -1;
			assertAll("Close the node and its store",node::close,testStore::close);
		}
	}

	/** A dominated pull must re-publish the merged root, never the raw peer value. */
	@Test
	public void testPullCannotDemoteAuthoritativeRoot() throws Exception {
		maxNodeServer = new TestNode<>(MaxLattice.create(), store);
		try (AStore remoteStore = new MemoryStore();
				NodeServer<AInteger> remote = new TestNode<>(MaxLattice.create(), remoteStore)) {
			allowSingleGroupInbound(remote);
			propagator(maxNodeServer);
			maxNodeServer.launch();
			remote.launch();

			remote.getCursor().set(CVMLong.create(5));
			syncAndAwaitPropagator(remote);
			maxNodeServer.getCursor().set(CVMLong.create(10));
			syncAndAwaitPropagator(maxNodeServer);

			try (ConvexRemote peer = ConvexRemote.connect(address(remote))) {
				assertEquals(CVMLong.create(10),
					maxNodeServer.pull(propagator(maxNodeServer),peer).get(5, TimeUnit.SECONDS));
			}

			assertEquals(CVMLong.create(10), maxNodeServer.getLocalValue());
			assertEquals(CVMLong.create(10), propagator(maxNodeServer).getLastAnnouncedValue(),
				"the queryable root must remain the post-merge NodeServer root");
			assertEquals(CVMLong.create(10), store.getRootData(),
				"the persisted root must not be demoted to the raw pulled value");
		}
	}

	/** Message test double that simulates pathological recursion during payload decoding. */
	static final class StackOverflowMessage extends Message {
		StackOverflowMessage(AConnection connection) {
			super(MessageType.PING, null, null, connection);
		}

		@Override
		public <T extends ACell> T getPayload(AStore store) {
			throw new StackOverflowError("simulated recursive decoder failure");
		}
	}

	/**
	 * Message that models an interrupt-resistant merge or store call. Shutdown may
	 * interrupt the dispatcher, but real third-party or filesystem code is not obliged
	 * to return immediately, so the test controls when payload decoding may finish.
	 */
	static final class BlockingMessage extends Message {
		final CountDownLatch entered = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		final CountDownLatch decoded = new CountDownLatch(1);

		BlockingMessage() {
			// No request ID: delivered without a connection, it has nowhere to be answered
			super(MessageType.PING, Vectors.of(MessageTag.PING, null), null, null);
		}

		@Override
		public <T extends ACell> T getPayload(AStore store) {
			entered.countDown();
			boolean interrupted = false;
			while (true) {
				try {
					release.await();
					break;
				} catch (InterruptedException e) {
					// Deliberately model code that cannot honour interruption until its
					// underlying operation reaches a safe completion point.
					interrupted = true;
				}
			}
			if (interrupted) Thread.currentThread().interrupt();
			try {
				return super.getPayload(store);
			} catch (convex.core.exceptions.BadFormatException e) {
				throw new AssertionError(e);
			} finally {
				decoded.countDown();
			}
		}
	}

	private static Message latticeValue(ACell value, AConnection conn) {
		AVector<?> payload = Vectors.create(MessageTag.LATTICE_VALUE, null, Vectors.empty(), value);
		return Message.create(MessageType.LATTICE_VALUE, payload).withConnection(conn);
	}

	/** A LATTICE_VALUE with an ID whose one branch, a random blob, the receiver must acquire. */
	private static Message partialLatticeValue(long id, AConnection conn) {
		AVector<?> payload = Vectors.create(MessageTag.LATTICE_VALUE, CVMLong.create(id), Vectors.empty(),
			Sets.of(Blobs.createRandom(400)));
		return Message.create(MessageType.LATTICE_VALUE, null, payload.getEncoding()).withConnection(conn);
	}

	/** A recoverable Error in one message must not terminate the single inbound consumer. */
	@Test
	public void testInboundDispatcherSurvivesStackOverflow() throws Exception {
		RecordingConnection faulting = new RecordingConnection();
		try (NodeServer<AInteger> node = new TestNode<>(MaxLattice.create(), store)) {
			LatticePropagator propagator=propagator(node);
			node.launch();
			CompletableFuture<ACell> nextAnnounce = propagator.nextAnnounce();

			assertNull(propagator.deliverIncomingMessage(new StackOverflowMessage(faulting)));
			assertNull(propagator.deliverIncomingMessage(latticeValue(CVMLong.create(42), null)));

			assertEquals(CVMLong.create(42), nextAnnounce.get(10, TimeUnit.SECONDS));
			assertTrue(faulting.closed, "the connection responsible for the Error must be closed");
			assertTrue(node.isRunning(), "a recoverable message Error must not stop the node");
		}
	}

	/**
	 * A reply to this node's own request on a connection opened to it completes as it
	 * arrives, without waiting behind messages the group has yet to process.
	 */
	@Test
	public void testReplyCompletesWhileGroupIsBusy() throws Exception {
		BlockingMessage blocking = new BlockingMessage();
		ScriptedPeer peer = new ScriptedPeer();
		try (NodeServer<AInteger> node = new TestNode<>(MaxLattice.create(), store)) {
			LatticePropagator propagator=propagator(node);
			node.launch();
			try {
				assertNull(propagator.deliverIncomingMessage(blocking));
				assertTrue(blocking.entered.await(5, TimeUnit.SECONDS), "the group's processing thread is held");

				CompletableFuture<Message> reply = peer.request(Message.createPing(null), 5000);
				Message request = peer.requests.poll(5, TimeUnit.SECONDS);
				assertNotNull(request);
				Message response = Message.createResult(Result.create(request.getRequestID(), CVMLong.ONE)).withConnection(peer);
				assertNull(propagator.deliverIncomingMessage(response));
				assertTrue(reply.isDone(), "the reply must not wait for the group's processing thread");
			} finally {
				// Before the node closes, which would otherwise wait for the held thread
				blocking.release.countDown();
			}
		}
	}

	/**
	 * A value pushed over a route this node opened waits for room in the group's
	 * queue, as one over a connection opened to the node does, rather than being dropped.
	 */
	@Test
	public void testPushedValueWaitsForQueueSpace() throws Exception {
		AKeyPair aliceKey = AKeyPair.generate();
		AKeyPair bobKey = AKeyPair.generate();
		MaxLattice lattice = MaxLattice.create();
		BlockingMessage blocking = new BlockingMessage();
		try (MemoryStore aliceStore = new MemoryStore(); MemoryStore bobStore = new MemoryStore()) {
			LatticePropagator aliceGroup = new LatticePropagator(aliceStore, LatticePropagatorConfig.create(Maps.of(
				LatticePropagatorConfig.INBOUND_QUEUE_SIZE, CVMLong.ONE)));
			LatticePropagator bobGroup = new LatticePropagator(bobStore, LatticePropagatorConfig.create());
			aliceGroup.setTransportSigner(ChallengeSigner.create(aliceKey, Message.LATTICE_PEER_CHALLENGE_CONTEXT));
			bobGroup.setTransportSigner(ChallengeSigner.create(bobKey, Message.LATTICE_PEER_CHALLENGE_CONTEXT));
			try (var aliceHost = RelayHost.open(lattice, aliceStore);
					var bobHost = RelayHost.open(lattice, bobStore);
					var alice = new NodeServer<>(aliceHost, NodeConfig.port(-1));
					var bob = new NodeServer<>(bobHost, NodeConfig.localNetwork());
					var listener = new LatticeListener(NodeConfig.localNetwork())) {
				alice.addPropagator(aliceGroup);
				bob.addPropagator(bobGroup);
				listener.registerPropagator(bobGroup);
				listener.setSelector(connection -> bobGroup);
				alice.launch();
				bob.launch();
				listener.launch();
				Convex route = aliceGroup.getConnectionManager().connectPeer(bobKey.getAccountKey(),
					new InetSocketAddress("localhost", listener.getPort())).get(5, TimeUnit.SECONDS);

				Predicate<Message> retry;
				ScriptedPeer fromBob = new ScriptedPeer(bobKey.getAccountKey());
				AVector<?> payload = Vectors.create(MessageTag.LATTICE_VALUE, CVMLong.create(7), Vectors.empty(), CVMLong.create(7));
				Message pushed = Message.create(MessageType.LATTICE_VALUE, payload).withConnection(fromBob);
				try {
					// Hold Alice's processing thread, then fill her one-message queue
					assertNull(aliceGroup.deliverIncomingMessage(blocking));
					assertTrue(blocking.entered.await(5, TimeUnit.SECONDS));
					assertNull(aliceGroup.deliverIncomingMessage(latticeValue(CVMLong.ONE, null)));
					retry = aliceGroup.receiveFromManagedOutbound(route, pushed);
					assertNotNull(retry, "a full queue asks the route to wait rather than dropping the value");
				} finally {
					// Before the nodes close, which would otherwise wait for the held thread
					blocking.release.countDown();
				}
				assertTrue(retry.test(pushed));
				assertFalse(fromBob.awaitResult(7).isError(), "the pushed value is merged and answered");
			}
		}
	}

	/** A failed propagator drain must not prevent authoritative node shutdown. */
	@Test
	public void testCloseIsolatesInboundDrainTimeout() throws Exception {
		NodeConfig cfg = NodeConfig.create(Maps.of(
			NodeConfig.PORT, CVMLong.ZERO,
			NodeConfig.INBOUND_SHUTDOWN_TIMEOUT, CVMLong.create(100)));
		NodeServer<AInteger> node = new TestNode<>(MaxLattice.create(), store, cfg);
		BlockingMessage blocking = new BlockingMessage();

		try {
			LatticePropagator propagator=propagator(node);
			node.launch();
			assertNull(propagator.deliverIncomingMessage(blocking));
			assertTrue(blocking.entered.await(5, TimeUnit.SECONDS));

			// The group warns that its ingress did not drain in time
			try (ExpectedLogs logs=ExpectedLogs.onThreads(LatticePropagator.class.getName(),Thread.currentThread()).open()) {
				node.close();
			}
			assertFalse(node.isRunning());
			assertEquals(NodeServer.LifecycleState.STOPPED,node.getLifecycleState());
			assertThrows(IllegalStateException.class,
				() -> node.addPropagator(new LatticePropagator(store)),
				"configuration remains frozen after the first launch");
			assertThrows(IllegalStateException.class,
				() -> node.addPropagator(propagator));

			blocking.release.countDown();
			assertTrue(blocking.decoded.await(5, TimeUnit.SECONDS));
		} finally {
			blocking.release.countDown();
			node.close();
		}
	}

	/**
	 * #566: per-connection counters track accepts/rejects, and the circuit-breaker closes a
	 * connection after the configured number of consecutive bad messages (an accepted merge
	 * resets the streak).
	 */
	@Test
	public void testCircuitBreakerAndInboundStats() {
		NodeConfig hostConfig=NodeConfig.port(-1);
		LatticePropagatorConfig groupConfig=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_CONSECUTIVE_REJECTS,CVMLong.create(3)));
		maxNodeServer = new TestNode<>(MaxLattice.create(), store, hostConfig);
		maxNodeServer.addPropagator(new LatticePropagator(store,groupConfig));
		allowSingleGroupInbound(maxNodeServer);
		LatticePropagator endpoint=propagator(maxNodeServer);

		// Wrong type for MaxLattice<AInteger> — mergeIncoming rejects it
		ACell badValue = convex.core.data.Blob.wrap(new byte[8]);

		// A connection that sends two bad then one good message stays open; the accept resets the streak
		RecordingConnection tracked = new RecordingConnection();
		endpoint.handleIncomingMessage(latticeValue(badValue, tracked));            // reject 1
		endpoint.handleIncomingMessage(latticeValue(badValue, tracked));            // reject 2
		endpoint.handleIncomingMessage(latticeValue(CVMLong.create(42), tracked));  // accept

		LatticePropagator.InboundStats acceptedStats=endpoint.getInboundStats();
		assertEquals(3,acceptedStats.messagesReceived());
		assertEquals(2,acceptedStats.mergesRejected());
		assertEquals(1,acceptedStats.mergesAccepted());
		assertFalse(tracked.isClosed(), "Accept reset the streak, so the breaker must not trip");

		// A connection sending only bad messages trips the breaker at the limit
		RecordingConnection abusive = new RecordingConnection();
		endpoint.handleIncomingMessage(latticeValue(badValue, abusive)); // 1
		endpoint.handleIncomingMessage(latticeValue(badValue, abusive)); // 2
		assertFalse(abusive.isClosed(), "Below the threshold the connection stays open");
		endpoint.handleIncomingMessage(latticeValue(badValue, abusive)); // 3 == limit -> trip
		assertTrue(abusive.isClosed(), "Connection closed after reaching the consecutive-reject limit");

		// Aggregate stats reflect the surviving tracked connection (the abusive one was pruned on trip)
		LatticePropagator.InboundStats aggregate=endpoint.getInboundStats();
		assertTrue(aggregate.mergesAccepted()>=1);
		assertTrue(aggregate.mergesRejected()>=2);
	}

	/** Launches a MaxLattice node with one group, closing a route after two rejects. */
	private LatticePropagator launchTwoRejectGroup(AStore nodeStore,int acquisitions)
			throws IOException, InterruptedException {
		LatticePropagatorConfig groupConfig=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_CONSECUTIVE_REJECTS,CVMLong.create(2),
			LatticePropagatorConfig.INBOUND_QUEUE_SIZE,CVMLong.create(acquisitions)));
		maxNodeServer = new TestNode<>(MaxLattice.create(), nodeStore, NodeConfig.port(-1));
		maxNodeServer.addPropagator(new LatticePropagator(nodeStore,groupConfig));
		maxNodeServer.launch();
		return propagator(maxNodeServer);
	}

	/**
	 * A sender that is busy, or that this node cannot reach because its own send
	 * buffer is full, is not at fault: neither counts towards closing its route nor
	 * resets the count. One that answers for its missing data wrongly is.
	 */
	@Test
	public void testSenderLoadDoesNotCountAsReject() throws Exception {
		LatticePropagator endpoint=launchTwoRejectGroup(store,LatticePropagatorConfig.DEFAULT_INBOUND_QUEUE_SIZE);
		ScriptedPeer peer=new ScriptedPeer();
		endpoint.handleIncomingMessage(latticeValue(Blob.wrap(new byte[8]),peer)); // reject 1

		endpoint.handleIncomingMessage(partialLatticeValue(1,peer));
		peer.answerNextRequest(Result.error(ErrorCodes.LOAD,"Busy"));
		assertEquals(ErrorCodes.LOAD,peer.awaitResult(1).getErrorCode());
		assertFalse(peer.isClosed(),"a busy sender is not at fault");

		peer.refuseSends=true;
		endpoint.handleIncomingMessage(partialLatticeValue(2,peer));
		assertTrue(peer.awaitResult(2).isError());
		assertFalse(peer.isClosed(),"our full send buffer is not the sender's fault");
		peer.refuseSends=false;

		endpoint.handleIncomingMessage(partialLatticeValue(3,peer));
		peer.answerNextRequest(Result.error(ErrorCodes.MISSING,"Not held"));
		assertEquals(ErrorCodes.MISSING,peer.awaitResult(3).getErrorCode());
		assertTrue(peer.isClosed(),"a sender lacking the data it announced is at fault, for the second reject");
	}

	/** This node's own full acquisition pool neither counts against the sender nor resets the count. */
	@Test
	public void testOwnAcquisitionLoadDoesNotCountAsReject() throws Exception {
		LatticePropagator endpoint=launchTwoRejectGroup(store,1);
		ScriptedPeer peer=new ScriptedPeer();
		Blob badValue=Blob.wrap(new byte[8]);
		endpoint.handleIncomingMessage(latticeValue(badValue,peer)); // reject 1

		// Holds the only acquisition permit: its data request is never answered
		endpoint.handleIncomingMessage(partialLatticeValue(1,peer));
		endpoint.handleIncomingMessage(partialLatticeValue(2,peer));
		assertEquals(ErrorCodes.LOAD,peer.awaitResult(2).getErrorCode());
		assertFalse(peer.isClosed(),"this node's load is not the sender's fault");

		endpoint.handleIncomingMessage(latticeValue(badValue,peer)); // reject 2
		assertTrue(peer.isClosed(),"the refusal must not have reset the count");
	}

	/** An Etch store that fails to persist one chosen value, as a full disk would. */
	static final class PersistFailingStore extends EtchStore {
		volatile Hash failing;

		PersistFailingStore() throws IOException {
			super(Etch.createTempEtch("persist-failing"));
		}

		@Override
		public <T extends ACell> Ref<T> storeTopRef(Ref<T> ref, int status, Consumer<Ref<ACell>> noveltyHandler)
				throws IOException {
			Hash target = failing;
			if (target != null && target.equals(ref.getHash())) throw new IOException("Simulated store failure");
			return super.storeTopRef(ref, status, noveltyHandler);
		}
	}

	/** A failure in this node's own store neither counts against the sender nor resets the count. */
	@Test
	public void testOwnStoreFailureDoesNotCountAsReject() throws Exception {
		PersistFailingStore failingStore=new PersistFailingStore();
		try {
			LatticePropagator endpoint=launchTwoRejectGroup(failingStore,LatticePropagatorConfig.DEFAULT_INBOUND_QUEUE_SIZE);
			ScriptedPeer peer=new ScriptedPeer();
			Blob badValue=Blob.wrap(new byte[8]);
			endpoint.handleIncomingMessage(latticeValue(badValue,peer)); // reject 1

			Blob unstorable=Blobs.createRandom(400);
			failingStore.failing=unstorable.getHash();
			AVector<?> payload=Vectors.create(MessageTag.LATTICE_VALUE,CVMLong.create(1),Vectors.empty(),unstorable);
			endpoint.handleIncomingMessage(Message.create(MessageType.LATTICE_VALUE,payload).withConnection(peer));
			assertEquals(ErrorCodes.IO,peer.awaitResult(1).getErrorCode());
			assertFalse(peer.isClosed(),"this node's store failure is not the sender's fault");

			endpoint.handleIncomingMessage(latticeValue(badValue,peer)); // reject 2
			assertTrue(peer.isClosed(),"the failure must not have reset the count");
		} finally {
			NodeServer<AInteger> node=maxNodeServer;
			assertAll("Close the node and its store",
				() -> { if (node != null) node.close(); },
				failingStore::close);
		}
	}

	/**
	 * A vector that decodes, being correctly encoded cell by cell, but whose tree
	 * claims 256 elements while its last leaf holds 15: 547 bytes, so a branch.
	 */
	public static AVector<?> invalidVectorTree() throws BadFormatException {
		StringBuilder sb=new StringBuilder("808200");
		for (int i=0; i<16; i++) {
			int n=(i<15)?16:15;
			sb.append("80").append(String.format("%02x",n));
			for (int j=1; j<=n; j++) sb.append("11").append(String.format("%02x",j));
		}
		return new MemoryStore().decode(Blob.fromHex(sb.toString()));
	}

	@Test
	public void testPushPolicyInBothDirections() throws Exception {
		AKeyPair aliceKey=AKeyPair.generate();
		AKeyPair bobKey=AKeyPair.generate();
		try (var bobStore=new MemoryStore();
				var alice=new TestNode<>(MaxLattice.create(),store);
				var bob=new TestNode<>(MaxLattice.create(),bobStore,NodeConfig.port(-1))) {
			LatticePropagator a=propagator(alice);
			LatticePropagator b=propagator(bob);
			a.setTransportKeyPair(aliceKey);
			b.setTransportKeyPair(bobKey);
			a.setPolicy(bobKey.getAccountKey()::equals);
			b.setPolicy(LatticeGroupPolicy.READ_ONLY);
			CompletableFuture<AConnection> incoming=new CompletableFuture<>();
			selectInboundPropagator(alice,c -> { incoming.complete(c); return a; });
			alice.launch();
			bob.launch();
			Convex route=b.getConnectionManager().connectPeer(aliceKey.getAccountKey(),address(alice))
				.get(5,TimeUnit.SECONDS);
			Message push=latticeValue(CVMLong.ONE,null);
			// Bob has verified Alice. Alice has yet to verify Bob.
			assertEquals(ErrorCodes.TRUST,route.request(push).get(5,TimeUnit.SECONDS).getErrorCode());
			AConnection socket=incoming.get(5,TimeUnit.SECONDS);
			a.authenticateInboundRoute(socket,bobKey.getAccountKey());
			a.getConnectionManager().whenInboundConnectionUpgraded(bobKey.getAccountKey()).get(5,TimeUnit.SECONDS);
			assertFalse(route.request(push).get(5,TimeUnit.SECONDS).isError());
			assertEquals(CVMLong.ONE,alice.getLocalValue());

			// Alice pushes back over Bob's outbound route, before and after a policy change.
			Message refused=socket.request(push,5000).get(5,TimeUnit.SECONDS);
			assertEquals(ErrorCodes.TRUST,refused.<Result>getPayload(null).getErrorCode());
			assertEquals(CVMLong.ZERO,bob.getLocalValue());
			b.setPolicy(aliceKey.getAccountKey()::equals);
			Message accepted=socket.request(push,5000).get(5,TimeUnit.SECONDS);
			assertFalse(accepted.<Result>getPayload(null).isError());
			assertEquals(CVMLong.ONE,bob.getLocalValue());
		}
	}

	@Test
	public void testPushPolicyUsesProvenKey() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store);
		LatticePropagator group=unattachedPropagator(maxNodeServer);
		ScriptedPeer member=new ScriptedPeer();
		AString did=DID.forKey(member.getTrustedKey());
		group.setPolicy(LatticeGroupPolicy.DEFAULT.withPush(key -> DIDKeyAuthorizer.CONVEX.safeAuthorises(did,key)));
		maxNodeServer.addPropagator(group);
		maxNodeServer.launch();

		ScriptedPeer other=new ScriptedPeer();
		group.handleIncomingMessage(latticeValueAt(1,Vectors.empty(),other));
		assertEquals(ErrorCodes.TRUST,other.awaitResult(1).getErrorCode());
		ScriptedPeer unverified=new ScriptedPeer(null);
		group.handleIncomingMessage(latticeValueAt(2,Vectors.empty(),unverified));
		assertEquals(ErrorCodes.TRUST,unverified.awaitResult(2).getErrorCode());
		assertEquals(CVMLong.ZERO,maxNodeServer.getLocalValue());

		group.handleIncomingMessage(latticeValueAt(3,Vectors.empty(),member));
		assertFalse(member.awaitResult(3).isError());
		assertEquals(CVMLong.create(42),maxNodeServer.getLocalValue());
	}

	@Test
	public void testRefusedPushDoesNotAcquireOrPersist() throws Exception {
		LatticePropagator group=launchTwoRejectGroup(store,1);
		group.setPolicy(LatticeGroupPolicy.READ_ONLY);
		ScriptedPeer peer=new ScriptedPeer();
		Blob value=Blobs.createRandom(400);
		// The value itself is indirect. Reading the last slot would start acquisition.
		AVector<?> payload=Vectors.create(MessageTag.LATTICE_VALUE,CVMLong.ONE,Vectors.empty(),value);
		group.handleIncomingMessage(Message.create(MessageType.UNKNOWN,null,payload.getEncoding()).withConnection(peer));
		assertEquals(ErrorCodes.TRUST,peer.awaitResult(1).getErrorCode());
		assertTrue(peer.requests.isEmpty());

		// A complete optimistic push has no reply and must not populate the serving store.
		group.handleIncomingMessage(Message.create(MessageType.LATTICE_VALUE,
			Vectors.create(MessageTag.LATTICE_VALUE,Vectors.empty(),value)).withConnection(peer));
		assertEquals(1,peer.results.size());
		assertNull(store.refForHash(value.getHash()));
	}

	@Test
	public void testRefusedPushCannotAcquireDuringDecode() throws Exception {
		LatticePropagator group=launchTwoRejectGroup(store,1);
		group.setPolicy(LatticeGroupPolicy.READ_ONLY);
		ScriptedPeer peer=new ScriptedPeer();
		AtomicInteger attempts=new AtomicInteger();
		Message partial=new Message(MessageType.UNKNOWN,null,null,peer) {
			@Override public <T extends ACell> T getPayload(AStore target) {
				attempts.incrementAndGet();
				throw new MissingDataException(target,CVMLong.ONE.getHash());
			}
		};
		group.handleIncomingMessage(partial);
		assertEquals(1,attempts.get(),"no acquisition retry before the envelope is decoded");
		assertTrue(peer.requests.isEmpty());
	}

	@Test
	public void testPushRevokedDuringAcquisition() throws Exception {
		setNodeServer=new TestNode<>(SetLattice.create(),store);
		LatticePropagator group=propagator(setNodeServer);
		setNodeServer.launch();
		ScriptedPeer peer=new ScriptedPeer();
		Set<AccountKey> members=ConcurrentHashMap.newKeySet();
		members.add(peer.getTrustedKey());
		group.setPolicy(LatticeGroupPolicy.DEFAULT.withPush(key -> key!=null && members.contains(key)));
		Blob branch=Blobs.createRandom(400);
		ASet<ACell> value=Sets.of(branch);
		AVector<?> payload=Vectors.create(MessageTag.LATTICE_VALUE,CVMLong.ONE,Vectors.empty(),value);
		group.handleIncomingMessage(Message.create(MessageType.UNKNOWN,null,payload.getEncoding()).withConnection(peer));
		Message request=peer.requests.poll(5,TimeUnit.SECONDS);
		assertNotNull(request);
		members.clear();
		assertTrue(peer.completeRequest(Message.createResult(Result.value(Vectors.of(branch))
			.withID(request.getRequestID())).withConnection(peer)));
		assertEquals(ErrorCodes.TRUST,peer.awaitResult(1).getErrorCode());
		assertEquals(Sets.empty(),setNodeServer.getLocalValue());

		members.add(peer.getTrustedKey());
		group.handleIncomingMessage(latticeValue(value,peer));
		assertEquals(value,setNodeServer.getLocalValue());
	}

	@Test
	public void testPushPolicyFailureIsLocal() throws Exception {
		LatticePropagator group=launchTwoRejectGroup(store,1);
		ScriptedPeer peer=new ScriptedPeer();
		IllegalStateException failure=new IllegalStateException("local membership unavailable");
		group.setPolicy(key -> { throw failure; });
		for (int i=1;i<=2;i++) {
			group.handleIncomingMessage(latticeValueAt(i,Vectors.empty(),peer));
			assertEquals(ErrorCodes.EXCEPTION,peer.awaitResult(i).getErrorCode());
		}
		assertSame(failure,group.getStatus().lastFailure().cause());
		assertFalse(peer.isClosed());
		assertEquals(0,group.getInboundStats().mergesRejected());
		assertEquals(CVMLong.ZERO,maxNodeServer.getLocalValue());
		group.setPolicy(LatticeGroupPolicy.DEFAULT);
		group.handleIncomingMessage(latticeValueAt(3,Vectors.empty(),peer));
		assertFalse(peer.awaitResult(3).isError());
	}

	/** A complete value that fails the structure check is the sender's fault. */
	@Test
	public void testInvalidStructureCountsAsReject() throws Exception {
		LatticePropagator endpoint=launchTwoRejectGroup(store,LatticePropagatorConfig.DEFAULT_INBOUND_QUEUE_SIZE);
		ScriptedPeer peer=new ScriptedPeer();
		endpoint.handleIncomingMessage(latticeValue(Blob.wrap(new byte[8]),peer)); // reject 1

		AVector<?> payload=Vectors.create(MessageTag.LATTICE_VALUE,CVMLong.create(1),Vectors.empty(),invalidVectorTree());
		endpoint.handleIncomingMessage(Message.create(MessageType.LATTICE_VALUE,payload).withConnection(peer));
		assertEquals(ErrorCodes.FORMAT,peer.awaitResult(1).getErrorCode());
		assertTrue(peer.isClosed(),"an invalid structure is the sender's fault, for the second reject");
	}

	/** Data acquired from a trusted sender that fails the structure check is that sender's fault. */
	@Test
	public void testAcquiredInvalidStructureCountsAsReject() throws Exception {
		LatticePropagator endpoint=launchTwoRejectGroup(store,LatticePropagatorConfig.DEFAULT_INBOUND_QUEUE_SIZE);
		ScriptedPeer peer=new ScriptedPeer();
		endpoint.handleIncomingMessage(latticeValue(Blob.wrap(new byte[8]),peer)); // reject 1

		// Only the payload's own cell is sent: the tree is a branch the receiver must acquire
		AVector<?> tree=invalidVectorTree();
		AVector<?> payload=Vectors.create(MessageTag.LATTICE_VALUE,CVMLong.create(1),Vectors.empty(),tree);
		endpoint.handleIncomingMessage(Message.create(MessageType.LATTICE_VALUE,null,payload.getEncoding()).withConnection(peer));
		peer.answerNextRequest(Result.value(Vectors.of(tree)));
		assertEquals(ErrorCodes.FORMAT,peer.awaitResult(1).getErrorCode());
		assertTrue(peer.isClosed(),"an invalid structure is the sender's fault, for the second reject");
	}

	/**
	 * A vector leaf of fifteen small integers with an empty vector as its prefix, so
	 * correctly encoded but disagreeing with the count it claims.
	 *
	 * @param countVLQ Claimed count, VLQ-encoded, leaving 15 mod 16
	 */
	static AVector<?> pathClaiming(String countVLQ) throws BadFormatException {
		StringBuilder sb=new StringBuilder("80").append(countVLQ);
		for (int i=1; i<=15; i++) sb.append("11").append(String.format("%02x",i));
		sb.append("8000");
		return new MemoryStore().decode(Blob.fromHex(sb.toString()));
	}

	/** Sends a correlated LATTICE_VALUE of 42 at a path. */
	private static Message latticeValueAt(long id, AVector<?> path, AConnection conn) {
		AVector<?> payload=Vectors.create(MessageTag.LATTICE_VALUE,CVMLong.create(id),path,CVMLong.create(42));
		return Message.create(MessageType.LATTICE_VALUE,payload).withConnection(conn);
	}

	/** Sends a correlated LATTICE_QUERY for a path. */
	private static Message latticeQueryAt(long id, AVector<?> path, AConnection conn) {
		AVector<?> payload=Vectors.create(MessageTag.LATTICE_QUERY,CVMLong.create(id),path);
		return Message.create(MessageType.LATTICE_QUERY,payload).withConnection(conn);
	}

	/** A path claiming far more keys than its message holds is the sender's fault. */
	@Test
	public void testOverlongPathCountsAsReject() throws Exception {
		LatticePropagator endpoint=launchTwoRejectGroup(store,LatticePropagatorConfig.DEFAULT_INBOUND_QUEUE_SIZE);
		ScriptedPeer peer=new ScriptedPeer();
		endpoint.handleIncomingMessage(latticeValue(Blob.wrap(new byte[8]),peer)); // reject 1

		AVector<?> path=pathClaiming("87ffffff7f");
		assertEquals(Integer.MAX_VALUE,path.count());
		endpoint.handleIncomingMessage(latticeValueAt(1,path,peer));
		assertEquals(ErrorCodes.FORMAT,peer.awaitResult(1).getErrorCode());
		assertTrue(peer.isClosed(),"an overlong path is the sender's fault, for the second reject");
	}

	/** A well formed path longer than the group accepts is the sender's fault. */
	@Test
	public void testLongPathCountsAsReject() throws Exception {
		LatticePropagator endpoint=launchTwoRejectGroup(store,LatticePropagatorConfig.DEFAULT_INBOUND_QUEUE_SIZE);
		ScriptedPeer peer=new ScriptedPeer();
		endpoint.handleIncomingMessage(latticeValue(Blob.wrap(new byte[8]),peer)); // reject 1

		int limit=LatticePropagatorConfig.DEFAULT_MAX_PATH_LENGTH;
		endpoint.handleIncomingMessage(latticeValueAt(1,Vectors.repeat(CVMLong.ONE,limit+1),peer));
		assertEquals(ErrorCodes.FORMAT,peer.awaitResult(1).getErrorCode());
		assertTrue(peer.isClosed(),"a path over the limit is the sender's fault, for the second reject");
	}

	/** A short path whose structure is invalid is the sender's fault. */
	@Test
	public void testInvalidPathStructureCountsAsReject() throws Exception {
		LatticePropagator endpoint=launchTwoRejectGroup(store,LatticePropagatorConfig.DEFAULT_INBOUND_QUEUE_SIZE);
		ScriptedPeer peer=new ScriptedPeer();
		endpoint.handleIncomingMessage(latticeValue(Blob.wrap(new byte[8]),peer)); // reject 1

		AVector<?> path=pathClaiming("1f");
		assertEquals(31,path.count());
		endpoint.handleIncomingMessage(latticeValueAt(1,path,peer));
		assertEquals(ErrorCodes.FORMAT,peer.awaitResult(1).getErrorCode());
		assertTrue(peer.isClosed(),"an invalid path is the sender's fault, for the second reject");
	}

	/** A query for a path longer than the group accepts is refused. */
	@Test
	public void testLatticeQueryRejectsLongPath() throws Exception {
		LatticePropagator endpoint=launchTwoRejectGroup(store,LatticePropagatorConfig.DEFAULT_INBOUND_QUEUE_SIZE);
		ScriptedPeer peer=new ScriptedPeer();
		int limit=LatticePropagatorConfig.DEFAULT_MAX_PATH_LENGTH;
		endpoint.handleIncomingMessage(latticeQueryAt(1,Vectors.repeat(CVMLong.ONE,limit+1),peer));
		assertEquals(ErrorCodes.ARGUMENT,peer.awaitResult(1).getErrorCode());
		endpoint.handleIncomingMessage(latticeQueryAt(2,Vectors.repeat(CVMLong.ONE,limit),peer));
		assertFalse(peer.awaitResult(2).isError(),"a path at the limit is read");
	}

	/** An operator's path limit decides which paths a group accepts. */
	@Test
	public void testConfiguredPathLength() throws Exception {
		LatticePropagatorConfig groupConfig=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_PATH_LENGTH,CVMLong.create(2)));
		maxNodeServer = new TestNode<>(MaxLattice.create(), store, NodeConfig.port(-1));
		maxNodeServer.addPropagator(new LatticePropagator(store,groupConfig));
		maxNodeServer.launch();
		LatticePropagator endpoint=propagator(maxNodeServer);
		ScriptedPeer peer=new ScriptedPeer();

		endpoint.handleIncomingMessage(latticeQueryAt(1,Vectors.of(CVMLong.ONE,CVMLong.ONE,CVMLong.ONE),peer));
		assertEquals(ErrorCodes.ARGUMENT,peer.awaitResult(1).getErrorCode());
		endpoint.handleIncomingMessage(latticeQueryAt(2,Vectors.of(CVMLong.ONE,CVMLong.ONE),peer));
		assertFalse(peer.awaitResult(2).isError(),"a path at the configured limit is read");
	}

	/** A negative path limit is not a valid setting. */
	@Test
	public void testNegativePathLengthIsInvalid() {
		LatticePropagatorConfig groupConfig=LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_PATH_LENGTH,CVMLong.create(-1)));
		assertThrows(IllegalArgumentException.class,groupConfig::getMaxPathLength);
	}

	/**
	 * #566: closed connections drain from the stats map via the periodic sweep (so an idle
	 * node cleans up without inbound traffic), and removeConnection is the explicit single-sink
	 * teardown.
	 */
	@Test
	public void testConnectionStatsSweep() {
		maxNodeServer = new TestNode<>(MaxLattice.create(), store, NodeConfig.port(-1));
		LatticePropagator endpoint=propagator(maxNodeServer);

		RecordingConnection open = new RecordingConnection();
		RecordingConnection gone = new RecordingConnection();
		endpoint.handleIncomingMessage(latticeValue(CVMLong.create(1), open));
		endpoint.handleIncomingMessage(latticeValue(CVMLong.create(1), gone));
		assertEquals(2,endpoint.getInboundStats().connections());

		// A closed connection is pruned by the sweep; the open one survives
		gone.close();
		endpoint.sweepClosedInboundConnections();
		assertEquals(1,endpoint.getInboundStats().connections());

		// removeConnection is the explicit single-sink teardown
		endpoint.removeInboundConnection(open);
		assertEquals(0,endpoint.getInboundStats().connections());
	}

	// ===== Gossip relay tests =====
	//
	// These tests verify that incoming lattice values reach the propagator.
	// IMPORTANT: Neither test calls sync() directly. The incoming message path
	// (processLatticeValue) calls sync() internally after merging — that is
	// what we are testing. The control test uses cursor.set + sync to prove
	// the propagator infrastructure itself works.

	/**
	 * Regression test: incoming LATTICE_VALUE messages must reach the propagator.
	 *
	 * <p>When a peer sends a LATTICE_VALUE, processLatticeValue merges it into
	 * the cursor and calls sync() to notify propagators. Without that internal
	 * sync(), the merged value dead-ends in the cursor — never persisted, never
	 * relayed to other peers. Gossip would be one-hop only.
	 *
	 * <p>This test sends a LATTICE_VALUE via the network (the actual incoming
	 * message path) and verifies the propagator receives it. No explicit sync()
	 * call is made in the test — we rely on processLatticeValue doing it.
	 */
	@Test
	public void testIncomingMergeRelayedToPropagator() throws Exception {
		ALattice<AInteger> lattice = MaxLattice.create();
		AStore testStore = new MemoryStore();

		NodeServer<AInteger> node = new TestNode<>(lattice, testStore);

		try {
			allowSingleGroupInbound(node);
			node.launch();

			LatticePropagator propagator = propagator(node);
			assertNotNull(propagator, "Node should have a propagator after launch");

			// Launch seeds the store-backed announced view.
			assertEquals(CVMLong.ZERO, propagator.getLastAnnouncedValue(),
				"Propagator should publish the initial lattice value during launch");

			// Send a LATTICE_VALUE message via the network.
			// This exercises the full incoming path:
			//   network → processLatticeValue → mergeIncoming → sync (internal)
			// We do NOT call sync() here — processLatticeValue must do it.
			ConvexRemote convex = ConvexRemote.connect(address(node));
			try {
				// Capture the announce future BEFORE sending, so the announce
				// triggered by the incoming message cannot be missed
				CompletableFuture<ACell> announced = propagator.nextAnnounce();

				AVector<ACell> emptyPath = Vectors.empty();
				CVMLong mergeID = CVMLong.create(81);
				AVector<?> payload = Vectors.create(
					MessageTag.LATTICE_VALUE, mergeID, emptyPath, CVMLong.create(42));
				Message msg = Message.create(MessageType.LATTICE_VALUE, payload);
				Result result = convex.message(msg).get(10, TimeUnit.SECONDS);
				assertEquals(mergeID, result.getID());
				assertFalse(result.isError());
				assertNull(result.getValue());
				// The acknowledgement confirms the authoritative merge and node-store
				// publication. Propagation policy fan-out completes independently.
				assertEquals(CVMLong.create(42),announced.get(5,TimeUnit.SECONDS));
			} finally {
				convex.close();
			}

			// Cursor should have the merged value
			assertEquals(CVMLong.create(42), node.getLocalValue(),
				"Cursor should reflect the incoming LATTICE_VALUE");

			// The propagator must have been notified (by processLatticeValue's sync)
			assertNotNull(propagator.getLastAnnouncedValue(),
				"Propagator should be notified after incoming LATTICE_VALUE — " +
				"if null, incoming merges are not relayed (gossip is broken)");
		} finally {
			assertAll("Close the node and its store",node::close,testStore::close);
		}
	}

	/** Netty event loops must only enqueue; lattice merge and persistence run elsewhere. */
	@Test
	public void testIncomingMergeRunsOffNettyEventLoop() throws Exception {
		RecordingLattice lattice = new RecordingLattice();
		try (AStore testStore = new MemoryStore();
				NodeServer<AInteger> node = new TestNode<>(lattice, testStore)) {
			allowSingleGroupInbound(node);
			node.launch();
			CompletableFuture<ACell> announced = propagator(node).nextAnnounce();
			try (ConvexRemote convex = ConvexRemote.connect(address(node))) {
				AVector<?> payload = Vectors.create(
					MessageTag.LATTICE_VALUE, null, Vectors.empty(), CVMLong.create(42));
				convex.message(Message.create(MessageType.LATTICE_VALUE, payload));
				announced.get(10, TimeUnit.SECONDS);
			}
			assertTrue(lattice.mergeThreads.contains("Lattice propagator ingress"),
				"authoritative merge should run on the selected group's endpoint");
			assertTrue(lattice.mergeThreads.stream()
				.noneMatch(name -> name.startsWith("convex-netty")));
		}
	}

	@Test
	public void testPullPathDoesNotPullSibling() throws Exception {
		Keyword regionA=Keyword.create("region-a");
		Keyword regionB=Keyword.create("region-b");
		KeyedLattice lattice=KeyedLattice.create(
				regionA,MaxLattice.create(),regionB,MaxLattice.create());

		try (NodeServer<Index<Keyword,ACell>> source=new TestNode<>(lattice,new MemoryStore());
				NodeServer<Index<Keyword,ACell>> target=new TestNode<>(lattice,new MemoryStore())) {
			allowSingleGroupInbound(source);
			propagator(target);
			source.launch();
			target.launch();
			source.mergeAt(CVMLong.create(111),regionA);
			source.mergeAt(CVMLong.create(222),regionB);
			syncAndAwaitPropagator(source);

			try (ConvexRemote peer=ConvexRemote.connect(address(source))) {
				assertEquals(CVMLong.create(111),
						target.pullPath(peer,regionA).get(5,TimeUnit.SECONDS));
				assertFalse(target.getCursor().path(regionB).exists());
			}
		}
	}

	@Test
	public void testConcurrentPullPathsUseIndependentResults() throws Exception {
		Keyword regionA=Keyword.create("region-a");
		Keyword regionB=Keyword.create("region-b");
		KeyedLattice lattice=KeyedLattice.create(
				regionA,MaxLattice.create(),regionB,MaxLattice.create());

		try (NodeServer<Index<Keyword,ACell>> source=new TestNode<>(lattice,new MemoryStore());
				NodeServer<Index<Keyword,ACell>> target=new TestNode<>(lattice,new MemoryStore())) {
			allowSingleGroupInbound(source);
			propagator(target);
			source.launch();
			target.launch();
			source.mergeAt(CVMLong.create(111),regionA);
			source.mergeAt(CVMLong.create(222),regionB);
			syncAndAwaitPropagator(source);

			try (ConvexRemote peer=ConvexRemote.connect(address(source))) {
				CompletableFuture<ACell> a=target.pullPath(peer,regionA);
				CompletableFuture<ACell> b=target.pullPath(peer,regionB);
				assertEquals(CVMLong.create(111),a.get(5,TimeUnit.SECONDS));
				assertEquals(CVMLong.create(222),b.get(5,TimeUnit.SECONDS));
			}
		}
	}

	@Test
	public void testPullPathAcquiresIndirectValue() throws Exception {
		Keyword region=Keyword.create("region");
		KeyedLattice lattice=KeyedLattice.create(region,SetLattice.create());
		Blob branch=Blobs.createRandom(400);
		ASet<ACell> expected=Sets.of(branch);

		try (NodeServer<Index<Keyword,ACell>> source=new TestNode<>(lattice,new MemoryStore());
				NodeServer<Index<Keyword,ACell>> target=new TestNode<>(lattice,new MemoryStore())) {
			allowSingleGroupInbound(source);
			// Neither group accepts pushes. A public query and an explicit pull still work.
			propagator(source).setPolicy(LatticeGroupPolicy.READ_ONLY);
			propagator(target).setPolicy(LatticeGroupPolicy.READ_ONLY);
			source.launch();
			target.launch();
			source.mergeAt(expected,region);
			syncAndAwaitPropagator(source);

			try (ConvexRemote peer=ConvexRemote.connect(address(source))) {
				assertEquals(expected,target.pullPath(peer,region).get(5,TimeUnit.SECONDS));
				assertNotNull(target.getStore().refForHash(branch.getHash()));
			}
		}
	}

	/**
	 * Regression for Convex-Dev/convex#723: a pulled value holding an Index node
	 * beyond depth 64 with hashed children must decode on the requesting client
	 * before any of those children are in a store. Both message shapes are covered:
	 * an embedded node inline in the reply, and a non-embedded node sent as its own
	 * trailing cell.
	 */
	@Test
	public void testPullPathDecodesDeepIndex() throws Exception {
		Keyword region=Keyword.create("region");
		KeyedLattice lattice=KeyedLattice.create(region,SetLattice.create());
		ASet<ACell> expected=Sets.of(
				Vectors.of(deepIndex(2),CVMLong.ONE),
				Vectors.of(deepIndex(5),CVMLong.ONE));

		try (NodeServer<Index<Keyword,ACell>> source=new TestNode<>(lattice,new MemoryStore());
				NodeServer<Index<Keyword,ACell>> target=new TestNode<>(lattice,new MemoryStore())) {
			allowSingleGroupInbound(source);
			propagator(target);
			source.launch();
			target.launch();
			source.mergeAt(expected,region);
			syncAndAwaitPropagator(source);

			try (ConvexRemote peer=ConvexRemote.connect(address(source))) {
				assertEquals(expected,target.pullPath(peer,region).get(5,TimeUnit.SECONDS));
			}
		}
	}

	/** Entry-less node at depth 200 whose single-entry children all exceed the embedded limit. */
	private static Index<Blob,CVMLong> deepIndex(int children) {
		Index<Blob,CVMLong> index=Index.none();
		for (int i=0;i<children;i++) {
			byte[] bs=new byte[137];
			java.util.Arrays.fill(bs,0,100,(byte)0xAB);
			java.util.Arrays.fill(bs,100,137,(byte)(0x11*i));
			index=index.assoc(Blob.wrap(bs),CVMLong.create(i));
		}
		return index;
	}

	/**
	 * Group configuration with small message limits, so lattice query replies for a
	 * value of a few kilobytes exercise every size tier without large fixtures.
	 */
	private static LatticePropagatorConfig smallReplyLimits() {
		return LatticePropagatorConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_MESSAGE_SIZE,CVMLong.create(4096),
			LatticePropagatorConfig.MAX_DELTA_MESSAGE_SIZE,CVMLong.create(8192),
			LatticePropagatorConfig.MAX_DELTA_BROADCAST_SIZE,CVMLong.create(32768),
			LatticePropagatorConfig.MAX_TRUSTED_MESSAGE_SIZE,CVMLong.create(65536)));
	}

	/** A set of distinct 4 KB blobs: about 4 KB of branch encoding per element. */
	private static ASet<ACell> branchySet(int branches) {
		ASet<ACell> result=Sets.empty();
		for (int i=0;i<branches;i++) result=result.include(Blobs.createRandom(4000));
		return result;
	}

	/**
	 * Regression for Convex-Dev/convex#726: a lattice query reply is sized by trust and
	 * decided from cached memory sizes. An untrusted connection asking for a value
	 * larger than one message of the size this node accepts from it receives the root
	 * alone, and the puller completes the value through its acquire fallback rather
	 * than the node encoding a reply it would never send.
	 */
	@Test
	public void testPullPathLargeValueUntrustedAcquiresRest() throws Exception {
		Keyword region=Keyword.create("region");
		KeyedLattice lattice=KeyedLattice.create(region,SetLattice.create());
		ASet<ACell> expected=branchySet(6); // ~24 KB: beyond both single-message limits

		try (NodeServer<Index<Keyword,ACell>> source=new TestNode<>(lattice,new MemoryStore());
				NodeServer<Index<Keyword,ACell>> target=new TestNode<>(lattice,new MemoryStore())) {
			LatticePropagator sourcePropagator=new LatticePropagator(source.getStore(),smallReplyLimits());
			source.addPropagator(sourcePropagator);
			selectInboundPropagator(source,connection -> sourcePropagator);
			propagator(target);
			source.launch();
			target.launch();
			source.mergeAt(expected,region);
			syncAndAwaitPropagator(source);

			try (ConvexRemote peer=ConvexRemote.connect(address(source))) {
				assertEquals(expected,target.pullPath(peer,region).get(5,TimeUnit.SECONDS));
				for (ACell branch : expected) {
					assertNotNull(target.getStore().refForHash(branch.getHash()),"branch acquired into target store");
				}
			}
		}
	}

	/**
	 * A value too large for one reply whose top cell is embedded: the root-only reply
	 * carries a cell no store holds on its own, so the puller cannot acquire the value
	 * by its hash and acquires what is missing below it instead.
	 */
	@Test
	public void testPullPathLargeValueWithEmbeddedTopAcquiresItsBranches() throws Exception {
		Keyword region=Keyword.create("region");
		KeyedLattice lattice=KeyedLattice.create(region,SetLattice.create());
		ASet<ACell> inner=branchySet(6); // ~24 KB: beyond both single-message limits
		ASet<ACell> expected=Sets.of(inner);
		assertTrue(expected.isEmbedded(),"the top cell is embedded");

		try (NodeServer<Index<Keyword,ACell>> source=new TestNode<>(lattice,new MemoryStore());
				NodeServer<Index<Keyword,ACell>> target=new TestNode<>(lattice,new MemoryStore())) {
			LatticePropagator sourcePropagator=new LatticePropagator(source.getStore(),smallReplyLimits());
			source.addPropagator(sourcePropagator);
			selectInboundPropagator(source,connection -> sourcePropagator);
			propagator(target);
			source.launch();
			target.launch();
			source.mergeAt(expected,region);
			syncAndAwaitPropagator(source);

			try (ConvexRemote peer=ConvexRemote.connect(address(source))) {
				assertEquals(expected,target.pullPath(peer,region).get(5,TimeUnit.SECONDS));
				for (ACell branch : inner) {
					assertNotNull(target.getStore().refForHash(branch.getHash()),"branch acquired into target store");
				}
			}
		}
	}

	/**
	 * A trusted connection asking for a value beyond one message but within the delta
	 * budget receives DATA chunks ahead of the root, as a broadcast would, staged into
	 * the puller's store by its manager-owned peer client; a value beyond the budget
	 * falls back to the root alone and is acquired.
	 */
	@Test
	public void testPullPathLargeValueTrustedReceivesDelta() throws Exception {
		Keyword region=Keyword.create("region");
		KeyedLattice lattice=KeyedLattice.create(region,SetLattice.create());
		AKeyPair sourceKey=AKeyPair.generate();
		AKeyPair targetKey=AKeyPair.generate();

		try (NodeServer<Index<Keyword,ACell>> source=new TestNode<>(lattice,new MemoryStore());
				NodeServer<Index<Keyword,ACell>> target=new TestNode<>(lattice,new MemoryStore())) {
			LatticePropagator sourcePropagator=new LatticePropagator(source.getStore(),smallReplyLimits());
			sourcePropagator.setTransportKeyPair(sourceKey);
			source.addPropagator(sourcePropagator);
			// Test hook: every inbound connection to the source is treated as verified
			selectInboundPropagator(source,connection -> {
				connection.setTrustedKey(targetKey.getAccountKey());
				return sourcePropagator;
			});
			LatticePropagator targetPropagator=propagator(target);
			LatticeConnectionManager cm=targetPropagator.getConnectionManager();
			cm.setKeyPair(targetKey);
			source.launch();
			target.launch();

			ConvexRemote peer=ConvexRemote.connect(address(source));
			try {
				assertSame(peer,cm.addPeer(sourceKey.getAccountKey(),peer).get(5,TimeUnit.SECONDS));

				// Within the delta budget: chunks then root
				ASet<ACell> withinBudget=branchySet(6); // ~24 KB
				source.mergeAt(withinBudget,region);
				syncAndAwaitPropagator(source);
				assertEquals(withinBudget,target.pullPath(peer,region).get(5,TimeUnit.SECONDS));

				// Beyond the delta budget: root only, then acquired
				ASet<ACell> beyondBudget=withinBudget;
				for (ACell branch : branchySet(6)) beyondBudget=beyondBudget.include(branch); // ~48 KB
				source.mergeAt(beyondBudget,region);
				syncAndAwaitPropagator(source);
				assertEquals(beyondBudget,target.pullPath(peer,region).get(5,TimeUnit.SECONDS));
				for (ACell branch : beyondBudget) {
					assertNotNull(target.getStore().refForHash(branch.getHash()),"branch present in target store");
				}
			} finally {
				assertAll("Remove and close the peer",
					() -> cm.removePeer(sourceKey.getAccountKey()),
					peer::close);
			}
		}
	}

	@Test
	public void testPullPathAbsentAndRejectedValues() throws Exception {
		Keyword absent=Keyword.create("absent");
		Keyword rejected=Keyword.create("rejected");
		KeyedLattice sourceLattice=KeyedLattice.create(
				absent,MaxLattice.create(),rejected,SetLattice.create());
		KeyedLattice targetLattice=KeyedLattice.create(
				absent,MaxLattice.create(),rejected,MaxLattice.create());

		try (NodeServer<Index<Keyword,ACell>> source=new TestNode<>(sourceLattice,new MemoryStore());
				NodeServer<Index<Keyword,ACell>> target=new TestNode<>(targetLattice,new MemoryStore())) {
			allowSingleGroupInbound(source);
			propagator(target);
			source.launch();
			target.launch();
			target.mergeAt(CVMLong.create(7),rejected);
			target.getHost().sync();
			source.mergeAt(Sets.of(CVMLong.ONE),rejected);
			syncAndAwaitPropagator(source);

			try (ConvexRemote peer=ConvexRemote.connect(address(source))) {
				assertNull(target.pullPath(peer,absent).get(5,TimeUnit.SECONDS));
				assertEquals(CVMLong.create(7),
						target.pullPath(peer,rejected).get(5,TimeUnit.SECONDS));
			}
		}
	}

	@Test
	public void testPullNestedPath() throws Exception {
		Keyword outer=Keyword.create("outer");
		Keyword inner=Keyword.create("inner");
		KeyedLattice lattice=KeyedLattice.create(
				outer,KeyedLattice.create(inner,MaxLattice.create()));

		try (NodeServer<Index<Keyword,ACell>> source=new TestNode<>(lattice,new MemoryStore());
				NodeServer<Index<Keyword,ACell>> target=new TestNode<>(lattice,new MemoryStore())) {
			allowSingleGroupInbound(source);
			propagator(target);
			source.launch();
			target.launch();
			source.mergeAt(CVMLong.create(42),outer,inner);
			syncAndAwaitPropagator(source);

			try (ConvexRemote peer=ConvexRemote.connect(address(source))) {
				assertEquals(CVMLong.create(42),
						target.pullPath(peer,outer,inner).get(5,TimeUnit.SECONDS));
			}
		}
	}

	@Test
	public void testExplicitPushUsesOnlyAnnouncedView() throws Exception {
		var shared=Keyword.create("shared");
		var hidden=Keyword.create("hidden");
		var lattice=KeyedLattice.create(shared,MaxLattice.create(),hidden,MaxLattice.create());
		try (var targetStore=new MemoryStore();
				var source=new TestNode<>(lattice,store);
				var target=new TestNode<>(lattice,targetStore)) {
			var group=propagator(source);
			group.setPolicy(LatticeGroupPolicy.CLOSED);
			group.<Index<Keyword,ACell>>setPublicationFilter(root -> root.dissoc(hidden));
			allowSingleGroupInbound(target);
			source.launch();
			target.launch();
			source.mergeAt(CVMLong.create(42),hidden);
			source.mergeAt(CVMLong.ONE,shared);
			syncAndAwaitPropagator(source);
			target.mergeAt(CVMLong.create(7),hidden);
			try (var peer=ConvexRemote.connect(address(target))) {
				assertThrows(IllegalArgumentException.class,() -> target.push(group,peer));
				assertEquals(ErrorCodes.MISSING,group.pushPath(peer,hidden).get(5,TimeUnit.SECONDS).getErrorCode());
				propagator(target).setPolicy(LatticeGroupPolicy.READ_ONLY);
				assertEquals(ErrorCodes.TRUST,source.push(group,peer).get(5,TimeUnit.SECONDS).getErrorCode());
				propagator(target).setPolicy(LatticeGroupPolicy.DEFAULT);
				var result=group.push(peer).get(5,TimeUnit.SECONDS);
				assertFalse(result.isError(),result.toString());
				assertEquals(CVMLong.ONE,target.getCursor().get(shared));
				assertEquals(CVMLong.create(7),target.getCursor().get(hidden));
			}
		}
	}

	@Test
	public void testExplicitLargePathPushAcquiresFromGroup() throws Exception {
		// The request must carry the non-embedded path vector even in a partial push.
		var outer=Keyword.create("a".repeat(90));
		var inner=Keyword.create("b".repeat(90));
		assertFalse(Vectors.create(outer,inner).isEmbedded());
		var lattice=KeyedLattice.create(outer,KeyedLattice.create(inner,SetLattice.create()));
		var sourceKey=AKeyPair.generate();
		var targetKey=AKeyPair.generate();
		try (var targetStore=new MemoryStore(); var servingStore=new MemoryStore();
				var source=new TestNode<>(lattice,store);
				var target=new TestNode<>(lattice,targetStore)) {
			var group=new LatticePropagator(servingStore,smallReplyLimits());
			group.setTransportKeyPair(sourceKey);
			group.setPolicy(LatticeGroupPolicy.CLOSED);
			source.addPropagator(group);
			var receiver=propagator(target);
			receiver.setTransportKeyPair(targetKey);
			receiver.setPolicy(LatticeGroupPolicy.members(sourceKey.getAccountKey()::equals));
			allowSingleGroupInbound(target);
			source.launch();
			target.launch();
			var route=group.getConnectionManager().connectPeer(targetKey.getAccountKey(),address(target))
				.get(5,TimeUnit.SECONDS);
			receiver.getConnectionManager().whenInboundConnectionUpgraded(sourceKey.getAccountKey()).get(5,TimeUnit.SECONDS);
			var value=branchySet(6);
			source.mergeAt(value,outer,inner);
			syncAndAwaitPropagator(source);
			var before=target.getLocalValue();
			var denied=source.pushPath(group,route,outer,inner).get(5,TimeUnit.SECONDS);
			assertEquals(ErrorCodes.TRUST,denied.getErrorCode(),denied.toString());
			assertEquals(before,target.getLocalValue());
			group.setPolicy(LatticeGroupPolicy.CLOSED.withRead(targetKey.getAccountKey()::equals));
			var result=source.pushPath(group,route,outer,inner).get(5,TimeUnit.SECONDS);
			assertFalse(result.isError(),result.toString());
			assertEquals(value,target.getCursor().get(outer,inner));
		}
	}

	/** Explicit updates and catch-up use the same path, without a subscription or root broadcast. */
	@Test
	public void testRepeatedPathPushAndCatchUpPull() throws Exception {
		var outer=Keyword.create("outer");
		var wanted=Keyword.create("wanted");
		var sibling=Keyword.create("sibling");
		var lattice=KeyedLattice.create(outer,KeyedLattice.create(
			wanted,MaxLattice.create(),sibling,MaxLattice.create()));
		try (var sourceStore=new MemoryStore(); var targetStore=new MemoryStore();
				var source=new TestNode<>(lattice,sourceStore);
				var target=new TestNode<>(lattice,targetStore)) {
			allowSingleGroupInbound(source);
			allowSingleGroupInbound(target);
			source.launch();
			target.launch();
			source.mergeAt(CVMLong.create(99),outer,sibling);
			target.mergeAt(CVMLong.ONE,outer,sibling);

			// The sender selects one path from each publication on the same connection.
			try (var peer=ConvexRemote.connect(address(target))) {
				for (long i=2;i<=3;i++) {
					var value=CVMLong.create(i);
					source.mergeAt(value,outer,wanted);
					syncAndAwaitPropagator(source);
					var result=(i==2 ? LatticeTransfer.pushPath(peer,value,outer,wanted)
						: source.pushPath(propagator(source),peer,outer,wanted)).get(5,TimeUnit.SECONDS);
					assertFalse(result.isError(),result.toString());
					assertEquals(value,target.getCursor().get(outer,wanted));
					assertEquals(CVMLong.ONE,target.getCursor().get(outer,sibling));
				}
			}

			// The receiver missed an update. A new connection can recover the current value.
			var latest=CVMLong.create(4);
			source.mergeAt(latest,outer,wanted);
			syncAndAwaitPropagator(source);
			assertEquals(CVMLong.create(3),target.getCursor().get(outer,wanted));
			try (var peer=ConvexRemote.connect(address(source))) {
				assertEquals(latest,LatticeTransfer.pullPath(peer,targetStore,outer,wanted).get(5,TimeUnit.SECONDS));
				assertEquals(CVMLong.create(3),target.getCursor().get(outer,wanted),"an application pull does not merge");
				assertEquals(latest,target.pullPath(propagator(target),peer,outer,wanted).get(5,TimeUnit.SECONDS));
				assertEquals(CVMLong.ONE,target.getCursor().get(outer,sibling));
			}
		}
	}

	/** A pull from a peer that is not connected fails with a checked connection failure (#827). */
	@Test
	public void testPullFromDisconnectedPeerFailsChecked() throws Exception {
		ControlledVerificationConvex peer=new ControlledVerificationConvex();
		peer.close();
		try (NodeServer<AInteger> target=new TestNode<>(MaxLattice.create(),new MemoryStore())) {
			LatticePropagator group=propagator(target);
			target.launch();
			ExecutionException e=assertThrows(ExecutionException.class,
				() -> target.pullPath(group,peer).get(5,TimeUnit.SECONDS));
			assertTrue(e.getCause() instanceof PeerConnectionException,String.valueOf(e.getCause()));
		}
	}

	/** A pull answered with an error fails with that result, as a checked exception (#827). */
	@Test
	public void testPullAnsweredWithErrorFailsChecked() throws Exception {
		ControlledVerificationConvex peer=new ControlledVerificationConvex();
		peer.answer=Result.error(ErrorCodes.TIMEOUT,"No answer in time");
		try (NodeServer<AInteger> target=new TestNode<>(MaxLattice.create(),new MemoryStore())) {
			LatticePropagator group=propagator(target);
			target.launch();
			ExecutionException e=assertThrows(ExecutionException.class,
				() -> target.pullPath(group,peer).get(5,TimeUnit.SECONDS));
			assertTrue(e.getCause() instanceof ResultException,String.valueOf(e.getCause()));
			assertEquals(ErrorCodes.TIMEOUT,((ResultException)e.getCause()).getResult().getErrorCode());
		}
	}

	/** A pull answered with a value that fails the structure check fails checked, as a bad reply. */
	@Test
	public void testPullAnsweredWithInvalidStructureFailsChecked() throws Exception {
		ControlledVerificationConvex peer=new ControlledVerificationConvex();
		peer.answer=Result.value(invalidVectorTree());
		try (NodeServer<AInteger> target=new TestNode<>(MaxLattice.create(),new MemoryStore())) {
			LatticePropagator group=propagator(target);
			target.launch();
			ExecutionException e=assertThrows(ExecutionException.class,
				() -> target.pullPath(group,peer).get(5,TimeUnit.SECONDS));
			assertTrue(e.getCause() instanceof BadFormatException,String.valueOf(e.getCause()));
		}
	}

	@Test
	public void testLatticeQueryRejectsNonVectorPath() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store);
		allowSingleGroupInbound(maxNodeServer);
		maxNodeServer.launch();

		try (ConvexRemote peer=ConvexRemote.connect(address(maxNodeServer))) {
			AVector<?> payload=Vectors.create(
					MessageTag.LATTICE_QUERY,null,Keyword.create("not-a-vector"));
			Result result=peer.request(Message.create(MessageType.LATTICE_QUERY,payload))
					.get(5,TimeUnit.SECONDS);
			assertEquals(ErrorCodes.ARGUMENT,result.getErrorCode());
		}
	}

	@Test
	public void testLatticeQueryRequiresExplicitPathVector() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store);
		allowSingleGroupInbound(maxNodeServer);
		maxNodeServer.launch();

		try (ConvexRemote peer=ConvexRemote.connect(address(maxNodeServer))) {
			AVector<?> payload=Vectors.create(
				MessageTag.LATTICE_QUERY,CVMLong.create(84));
			Result result=peer.message(Message.create(MessageType.LATTICE_QUERY,payload))
				.get(5,TimeUnit.SECONDS);
			assertEquals(ErrorCodes.ARGUMENT,result.getErrorCode());
		}
	}

	@Test
	public void testLatticeValueRejectsNonVectorPath() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store);
		allowSingleGroupInbound(maxNodeServer);
		maxNodeServer.launch();

		try (ConvexRemote peer=ConvexRemote.connect(address(maxNodeServer))) {
			AVector<?> payload=Vectors.create(MessageTag.LATTICE_VALUE,
				CVMLong.create(85),Keyword.create("not-a-vector"),CVMLong.create(42));
			Result result=peer.message(Message.create(MessageType.LATTICE_VALUE,payload))
				.get(5,TimeUnit.SECONDS);
			assertTrue(result.isError());
			assertEquals(ErrorCodes.FORMAT,result.getErrorCode());
			assertEquals(CVMLong.ZERO,maxNodeServer.getLocalValue());
		}
	}

	@Test
	public void testOptimisticLatticeValuePush() throws Exception {
		maxNodeServer=new TestNode<>(MaxLattice.create(),store);
		allowSingleGroupInbound(maxNodeServer);
		maxNodeServer.launch();

		CompletableFuture<ACell> announced=propagator(maxNodeServer).nextAnnounce();
		try (ConvexRemote peer=ConvexRemote.connect(address(maxNodeServer))) {
			AVector<?> payload=Vectors.create(
				MessageTag.LATTICE_VALUE,Vectors.empty(),CVMLong.create(42));
			Message optimistic=Message.create(MessageType.LATTICE_VALUE,payload);
			assertNull(optimistic.getRequestID());
			assertTrue(peer.trySend(optimistic));
			assertEquals(CVMLong.create(42),announced.get(5,TimeUnit.SECONDS));
			assertEquals(CVMLong.create(42),maxNodeServer.getLocalValue());
		}
	}

	/** A correlated lattice update must fail promptly when its merge is rejected. */
	@Test
	public void testRejectedLatticeValueReturnsError() throws Exception {
		maxNodeServer = new TestNode<>(MaxLattice.create(), store);
		allowSingleGroupInbound(maxNodeServer);
		maxNodeServer.launch();

		try (ConvexRemote convex = ConvexRemote.connect(address(maxNodeServer))) {
			CVMLong mergeID = CVMLong.create(83);
			AVector<?> payload = Vectors.create(MessageTag.LATTICE_VALUE, mergeID,
				Vectors.empty(), Strings.create("not-an-integer"));
			Result result = convex.message(Message.create(MessageType.LATTICE_VALUE, payload))
				.get(5, TimeUnit.SECONDS);

			assertEquals(mergeID, result.getID());
			assertTrue(result.isError());
			assertEquals(CVMLong.ZERO, maxNodeServer.getLocalValue());
		}
	}

	/** A freshly launched node publishes its initial lattice value immediately. */
	@Test
	public void testLatticeQueryImmediatelyAfterLaunch() throws Exception {
		maxNodeServer = new TestNode<>(MaxLattice.create(), store);
		allowSingleGroupInbound(maxNodeServer);
		maxNodeServer.launch();

		try (ConvexRemote convex = ConvexRemote.connect(address(maxNodeServer))) {
			CVMLong queryId = CVMLong.create(3);
			AVector<?> payload = Vectors.create(MessageTag.LATTICE_QUERY, queryId, Vectors.empty());
			Result result = convex.message(Message.create(MessageType.LATTICE_QUERY, payload))
				.get(5, TimeUnit.SECONDS);

			assertFalse(result.isError());
			assertEquals(CVMLong.ZERO, result.getValue(),
				"initial lattice value should be queryable without an application sync");
		}
	}

	/** A valid replay is accepted but must not force another root write. */
	@Test
	public void testIncomingNoOpReplayDoesNotPersistAgain() throws Exception {
		CountingMemoryStore testStore = new CountingMemoryStore();
		try (NodeServer<AInteger> node = new TestNode<>(MaxLattice.create(), testStore)) {
			allowSingleGroupInbound(node);
			node.launch();
			int launchWrites = testStore.rootWrites.get();
			LatticePropagator propagator = propagator(node);
			try (ConvexRemote convex = ConvexRemote.connect(address(node))) {
				AVector<?> payload = Vectors.create(
					MessageTag.LATTICE_VALUE, CVMLong.create(82), Vectors.empty(), CVMLong.create(42));
				Message value = Message.create(MessageType.LATTICE_VALUE, payload);

				CompletableFuture<ACell> firstAnnounce = propagator.nextAnnounce();
				assertFalse(convex.message(value).get(10, TimeUnit.SECONDS).isError());
				firstAnnounce.get(10, TimeUnit.SECONDS);
				assertEquals(launchWrites + 1, testStore.rootWrites.get());

				CompletableFuture<ACell> replayAnnounce = propagator.nextAnnounce();
				assertFalse(convex.message(value).get(10, TimeUnit.SECONDS).isError());
				assertEquals(launchWrites + 1, testStore.rootWrites.get());
				assertFalse(replayAnnounce.isDone());
			}
		}
	}

	/** An inbound sync failure leaves memory advanced without imposing shutdown policy. */
	@Test
	public void testInboundPersistenceFailureLeavesPolicyToOperator() throws Exception {
		FailingMemoryStore testStore = new FailingMemoryStore();
		NodeServer<AInteger> node = new TestNode<>(MaxLattice.create(), testStore);
		try {
			LatticePropagator endpoint=propagator(node);
			node.launch();
			ACell durableBefore = testStore.getRootData();
			assertNotNull(durableBefore, "launch should establish the initial durable snapshot");
			testStore.failRootWrites = true;

			// The group warns that handling the message failed
			try (ExpectedLogs logs=ExpectedLogs.onThreads(LatticeProtocolEndpoint.class.getName(),Thread.currentThread()).open()) {
				endpoint.handleIncomingMessage(latticeValue(CVMLong.create(42), null));
			}

			assertEquals(CVMLong.create(42), node.getLocalValue(),
				"successful merge remains visible in memory");
			assertSame(durableBefore, testStore.getRootData(),
				"injected pre-write failure must not advance the persisted root");
			assertTrue(node.isRunning(), "durability recovery policy belongs to the operator");
		} finally {
			testStore.failRootWrites = false;
			assertAll("Close the node and its store",node::close,testStore::close);
		}
	}

	/**
	 * Control test: cursor.set + explicit sync() relays to the propagator.
	 *
	 * <p>Verifies that the propagation infrastructure works correctly when
	 * triggered via the local write path. This proves that any failure in
	 * {@link #testIncomingMergeRelayedToPropagator} would be due to a missing
	 * sync in the incoming message path, not a broken propagator.
	 */
	@Test
	public void testExplicitSyncRelaysToPropagator() throws Exception {
		ALattice<AInteger> lattice = MaxLattice.create();
		AStore testStore = new MemoryStore();

		NodeConfig cfg = NodeConfig.create(Maps.of(
			NodeConfig.PORT, CVMLong.create(-1)
		));
		NodeServer<AInteger> node = new TestNode<>(lattice, testStore, cfg);

		try {
			LatticePropagator propagator=propagator(node);
			node.launch();
			CompletableFuture<ACell> announced=propagator.nextAnnounce();

			// Local write path: set value directly on cursor, then sync explicitly.
			// This is how application code drives the node — sync() is the caller's
			// responsibility (unlike the incoming message path which syncs internally).
			// Node commit is synchronous; propagation-group materialisation is not.
			node.getCursor().set(CVMLong.create(42));
			node.getHost().sync();
			assertEquals(CVMLong.create(42),announced.get(5,TimeUnit.SECONDS));

			// Explicit sync should always work — this is the control
			assertNotNull(propagator.getLastAnnouncedValue(),
				"Propagator should have announced value after explicit sync");
			assertEquals(CVMLong.create(42), propagator.getLastAnnouncedValue(),
				"Propagator's announced value should match synced value");
		} finally {
			assertAll("Close the node and its store",node::close,testStore::close);
		}
	}

	// ===== LatticeConnectionManager tests =====

	/**
	 * Test identity-keyed peer connection: addPeer(AccountKey, Convex),
	 * getConnection, isConnected, removePeer.
	 */
	@Test
	public void testKeyedPeerConnection() throws Exception {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		propagator(maxNodeServer);
		maxNodeServer.launch();

		InetSocketAddress addr = address(maxNodeServer);
		ConvexRemote peer = ConvexRemote.connect(addr);

		LatticeConnectionManager cm = propagator(maxNodeServer).getConnectionManager();
		AccountKey peerKey = AKeyPair.generate().getAccountKey();

		try {
			// Add peer with identity
			cm.addPeer(peerKey, peer);
			assertTrue(cm.isConnected(peerKey), "Peer should be connected after addPeer");
			assertEquals(peer, cm.getConnection(peerKey), "getConnection should return the peer");
			assertEquals(1, cm.getConnectionCount(), "Should have 1 connection");

			// Verify the peer appears in getPeers()
			assertTrue(cm.getPeers().contains(peer), "getPeers should include the connection");

			// Verify the peer appears in getDesiredPeers()
			assertTrue(cm.getDesiredPeers().containsKey(peerKey),
				"Desired peers should include the peer");

			// Remove peer
			cm.removePeer(peerKey);
			assertFalse(cm.isConnected(peerKey), "Peer should not be connected after removePeer");
			assertNull(cm.getConnection(peerKey), "getConnection should return null after remove");
			assertEquals(0, cm.getConnectionCount(), "Should have 0 connections");
			assertFalse(cm.getDesiredPeers().containsKey(peerKey),
				"Desired peers should not include removed peer");
		} finally {
			peer.close();
		}
	}

	/**
	 * Outbound peer connections start at the public cap and receive the larger tier
	 * only when the live endpoint has proved the AccountKey used for its manager slot.
	 */
	@Test
	public void testVerifiedPeerReceivesTrustedMessageLimit() throws Exception {
		AKeyPair serverKey = AKeyPair.generate();
		AKeyPair clientKey = AKeyPair.generate();
		NodeConfig cfg = NodeConfig.create(Maps.of(
			NodeConfig.MAX_MESSAGE_SIZE, CVMLong.create(4096),
			NodeConfig.MAX_TRUSTED_MESSAGE_SIZE, CVMLong.create(8 * 1024 * 1024)));

		maxNodeServer = new TestNode<>(MaxLattice.create(), store, cfg);
		LatticePropagator serverPropagator=unattachedPropagator(maxNodeServer);
		serverPropagator.setTransportKeyPair(serverKey);
		maxNodeServer.addPropagator(serverPropagator);
		selectInboundPropagator(maxNodeServer,connection -> serverPropagator);
		maxNodeServer.launch();

		LatticeConnectionManager cm=serverPropagator.getConnectionManager();
		// Model a distinct outbound node connecting to this test server.
		cm.setKeyPair(clientKey);
		ConvexRemote verified = ConvexRemote.connect(address(maxNodeServer), 4096);
		try {
			assertEquals(4096, verified.getMaxInboundMessageLength());
			CompletableFuture<Convex> admitted = cm.addPeer(serverKey.getAccountKey(), verified);
			assertSame(verified, admitted.get(5, TimeUnit.SECONDS));
			assertTrue(cm.isConnected(serverKey.getAccountKey()));
			assertEquals(8 * 1024 * 1024, verified.getMaxInboundMessageLength(),
				"a connection verified for its manager slot should receive the trusted tier");
		} finally {
			assertAll("Remove and close the peer",
				() -> cm.removePeer(serverKey.getAccountKey()),
				verified::close);
		}
	}

	/** A bootstrap connection remains capability-free until its challenge resolves. */
	@Test
	public void testPeerChallengeLimboAndPromotion() throws Exception {
		try (LatticeConnectionManager cm = new LatticeConnectionManager(store)) {
			cm.setKeyPair(AKeyPair.generate());
			AccountKey peerKey = AKeyPair.generate().getAccountKey();
			ControlledVerificationConvex peer = new ControlledVerificationConvex();

			CompletableFuture<Convex> admission = cm.addPeer(peerKey, peer);
			assertTrue(cm.isVerificationPending(peerKey));
			assertEquals(1, cm.getPendingConnectionCount());
			assertFalse(cm.isConnected(peerKey));
			assertFalse(cm.getPeers().contains(peer));
			assertNull(peer.getStore(), "limbo must not grant reverse store access");

			peer.completeVerification(peerKey);
			assertSame(peer, admission.get(5, TimeUnit.SECONDS));
			assertFalse(cm.isVerificationPending(peerKey));
			assertEquals(0, cm.getPendingConnectionCount());
			assertSame(peer, cm.getConnection(peerKey));
			assertSame(store, peer.getStore(), "promotion should grant the configured store capability");
		}
	}

	/** A failed bootstrap challenge closes the socket without admitting it. */
	@Test
	public void testFailedPeerChallengeNeverEntersActiveSet() throws Exception {
		try (LatticeConnectionManager cm = new LatticeConnectionManager(store)) {
			cm.setKeyPair(AKeyPair.generate());
			AccountKey peerKey = AKeyPair.generate().getAccountKey();
			ControlledVerificationConvex peer = new ControlledVerificationConvex();

			CompletableFuture<Convex> admission = cm.addPeer(peerKey, peer);
			peer.failVerification();
			assertFalse(cm.isVerificationPending(peerKey));
			assertTrue(admission.isCompletedExceptionally());
			assertThrows(ExecutionException.class, () -> admission.get(5, TimeUnit.SECONDS));
			assertFalse(cm.isConnected(peerKey));
			assertFalse(cm.getPeers().contains(peer));
			assertNull(peer.getStore());
			assertFalse(peer.isConnected());
		}
	}

	/**
	 * An inbound socket becomes an outbound route only after authentication. The
	 * key needs no desired-peer entry: the application vouched for it.
	 */
	@Test
	public void testInboundRouteUpgradeRequiresAuthenticatedIdentity() throws Exception {
		try (LatticeConnectionManager cm = new LatticeConnectionManager(store)) {
			AccountKey peerKey = AKeyPair.generate().getAccountKey();
			RecordingConnection inbound = new RecordingConnection();

			assertThrows(SecurityException.class, () -> cm.upgradeInboundConnection(inbound),
				"operator-visible inbound access must not imply authenticated route trust");
			assertFalse(cm.hasUpgradedInboundConnection(peerKey));

			inbound.setTrustedKey(peerKey);
			CompletableFuture<AConnection> upgraded = cm.whenInboundConnectionUpgraded(peerKey);
			assertSame(inbound, cm.upgradeInboundConnection(inbound).get(5, TimeUnit.SECONDS));
			assertSame(inbound, upgraded.get(5, TimeUnit.SECONDS));
			assertTrue(cm.hasUpgradedInboundConnection(peerKey));
			assertFalse(cm.isConnected(peerKey),
				"the upgraded inbound route must remain distinct from outbound Convex clients");
			assertEquals(1, cm.getPropagationRouteCount());

			cm.broadcast(Message.createPing(1));
			assertEquals(1, inbound.sent.get());
			cm.removeUpgradedInboundConnection(inbound);
			assertFalse(cm.hasUpgradedInboundConnection(peerKey));
			assertEquals(0, cm.getPropagationRouteCount());
		}
	}

	/**
	 * Test that addPeer(AccountKey) adds a desired peer with no connection,
	 * and addPeer(AccountKey, InetSocketAddress) creates a desired peer with transport.
	 */
	@Test
	public void testDesiredPeerWithoutConnection() throws Exception {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store, NodeConfig.port(-1));
		propagator(maxNodeServer);
		maxNodeServer.launch();

		LatticeConnectionManager cm = propagator(maxNodeServer).getConnectionManager();
		AccountKey key1 = AKeyPair.generate().getAccountKey();
		AccountKey key2 = AKeyPair.generate().getAccountKey();

		// addPeer(AccountKey) — no transport, no connection
		cm.addPeer(key1);
		assertTrue(cm.getDesiredPeers().containsKey(key1), "key1 should be in desired peers");
		assertFalse(cm.isConnected(key1), "key1 should not be connected (no transport)");
		assertNull(cm.getDesiredPeers().get(key1).transports,
			"key1 should have null transports");

		// addPeer(AccountKey, InetSocketAddress) — has transport, no live connection yet
		InetSocketAddress fakeAddr = new InetSocketAddress("localhost", 19999);
		cm.addPeer(key2, fakeAddr);
		assertTrue(cm.getDesiredPeers().containsKey(key2), "key2 should be in desired peers");
		assertFalse(cm.isConnected(key2), "key2 should not be connected yet");
		assertNotNull(cm.getDesiredPeers().get(key2).transports,
			"key2 should have transport info");

		// Clean up
		cm.removePeer(key1);
		cm.removePeer(key2);
	}

	/** Discovered candidates are bounded; explicit intent is never refused for capacity. */
	@Test
	public void testDesiredPeerLimit() throws Exception {
		NodeConfig cfg=NodeConfig.create(Maps.of(
			LatticePropagatorConfig.MAX_DESIRED_PEERS,CVMLong.create(2),
			LatticePropagatorConfig.AMBIENT_PEERS,CVMLong.create(0)));
		maxNodeServer=new TestNode<>(MaxLattice.create(),store,cfg);
		propagator(maxNodeServer);
		maxNodeServer.launch();
		LatticeConnectionManager cm=propagator(maxNodeServer).getConnectionManager();
		assertEquals(2,cm.getMaxDesiredPeers());

		// Candidates must be dialable; with no ambient slots none is dialled
		AVector<AString> tcp=Vectors.of(Strings.create("tcp://localhost:1"));
		AccountKey first=AKeyPair.generate().getAccountKey();
		assertTrue(cm.updateDiscoveredPeer(first,tcp,1));
		assertTrue(cm.updateDiscoveredPeer(AKeyPair.generate().getAccountKey(),tcp,2));
		assertFalse(cm.updateDiscoveredPeer(AKeyPair.generate().getAccountKey(),tcp,3));
		assertEquals(2,cm.getDesiredPeers().size());

		// A full candidate pool does not stop explicit intent
		AccountKey named=AKeyPair.generate().getAccountKey();
		cm.addPeer(named);
		assertTrue(cm.getDesiredPeers().containsKey(named));
		assertFalse(cm.updateDiscoveredPeer(AKeyPair.generate().getAccountKey(),tcp,4));

		// Naming a candidate makes it explicit, which frees its candidate slot
		cm.addPeer(first);
		AccountKey later=AKeyPair.generate().getAccountKey();
		assertTrue(cm.updateDiscoveredPeer(later,tcp,5));
		assertFalse(cm.updateDiscoveredPeer(AKeyPair.generate().getAccountKey(),tcp,6));

		// Removing a candidate frees its slot; removing explicit intent does not add one
		cm.removePeer(later);
		cm.removePeer(named);
		assertTrue(cm.updateDiscoveredPeer(AKeyPair.generate().getAccountKey(),tcp,7));
		assertFalse(cm.updateDiscoveredPeer(AKeyPair.generate().getAccountKey(),tcp,8));
	}

	@Test
	public void testRejectedOwnedPeerConnectionIsClosed() {
		LatticeConnectionManager cm=new LatticeConnectionManager(store);
		cm.close();
		ControlledVerificationConvex rejected=new ControlledVerificationConvex();

		CompletableFuture<Convex> admission=cm.addPeer(
			AKeyPair.createSeeded(302).getAccountKey(),rejected);

		assertTrue(admission.isCompletedExceptionally());
		assertFalse(rejected.isConnected());
		assertEquals(1,rejected.closeCount);
	}

	@Test
	public void testClosedLatticeManagerRejectsLateConnection() {
		LatticeConnectionManager cm=new LatticeConnectionManager(store);
		cm.close();
		ControlledVerificationConvex rejected=new ControlledVerificationConvex();

		CompletableFuture<Convex> admission=cm.addPeer(
			AKeyPair.createSeeded(303).getAccountKey(),rejected);

		assertTrue(admission.isCompletedExceptionally());
		assertFalse(rejected.isConnected());
		assertEquals(1,rejected.closeCount);
	}

	/**
	 * Test that a dead connection is detected and pruned, and the desired
	 * peer entry survives for reconnection.
	 */
	@Test
	public void testDeadConnectionPruning() throws Exception {
		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		propagator(maxNodeServer);
		maxNodeServer.launch();

		InetSocketAddress addr = address(maxNodeServer);
		try (ConvexRemote peer = ConvexRemote.connect(addr)) {

			LatticeConnectionManager cm = propagator(maxNodeServer).getConnectionManager();
			AccountKey peerKey = AKeyPair.generate().getAccountKey();

			cm.addPeer(peerKey, peer);
			assertTrue(cm.isConnected(peerKey), "Should be connected initially");

			// Kill the connection
			peer.close();

			// isConnected should detect the dead connection and prune it
			assertFalse(cm.isConnected(peerKey), "Should detect dead connection");
			assertEquals(0, cm.getConnectionCount(), "Dead connection should be pruned");

			// Desired peer should still exist (for reconnection)
			assertTrue(cm.getDesiredPeers().containsKey(peerKey),
				"Desired peer should survive connection death");
		}
	}

	/**
	 * Test backoff calculation produces values in expected range.
	 */
	@Test
	public void testBackoffCalculation() {
		// First failure: should be in [500, 1000] ms (base=1000, half+jitter)
		for (int i = 0; i < 10; i++) {
			long backoff = LatticeConnectionManager.calculateBackoff(1);
			assertTrue(backoff >= 500 && backoff <= 1000,
				"First backoff should be in [500,1000], got " + backoff);
		}

		// Many failures: should cap at MAX_BACKOFF (30s)
		for (int i = 0; i < 10; i++) {
			long backoff = LatticeConnectionManager.calculateBackoff(20);
			assertTrue(backoff >= 15000 && backoff <= 30000,
				"Max backoff should be in [15000,30000], got " + backoff);
		}
	}

	/**
	 * Test transport resolution from DesiredPeer entries.
	 */
	@Test
	public void testTransportResolution() {
		AccountKey key = AKeyPair.generate().getAccountKey();

		// TCP URI resolves
		InetSocketAddress addr = new InetSocketAddress("localhost", 18888);
		LatticeConnectionManager.DesiredPeer dp = LatticeConnectionManager.DesiredPeer.create(key, addr);
		java.net.URI resolved = LatticeConnectionManager.resolveTransport(dp);
		assertNotNull(resolved, "TCP transport should resolve");
		assertEquals(18888, resolved.getPort());

		// Native listeners may return an IPv6 address: its URI needs brackets.
		InetSocketAddress ipv6=InetSocketAddress.createUnresolved("::1",18888);
		assertEquals(java.net.URI.create("tcp://[::1]:18888"),LatticeConnectionManager.resolveTransport(
			LatticeConnectionManager.DesiredPeer.create(key,ipv6)));
		java.net.URI tls=java.net.URI.create("tls://localhost:18889");
		assertEquals(tls,LatticeConnectionManager.resolveTransport(
			LatticeConnectionManager.DesiredPeer.create(key,tls)));

		// No transports → null
		LatticeConnectionManager.DesiredPeer empty = LatticeConnectionManager.DesiredPeer.create(key);
		assertNull(LatticeConnectionManager.resolveTransport(empty),
			"Null transports should return null");
	}

	// ===== Challenge/Response verification tests =====

	/**
	 * Test that verifyPeer succeeds when the selected propagation endpoint has a key
	 * and the challenge is addressed to the correct key.
	 */
	@Test
	public void testChallengeResponse() throws Exception {
		AKeyPair serverKP = AKeyPair.generate();
		AKeyPair clientKP = AKeyPair.generate();

		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		LatticePropagator serverPropagator=unattachedPropagator(maxNodeServer);
		serverPropagator.setTransportKeyPair(serverKP);
		maxNodeServer.addPropagator(serverPropagator);
		selectInboundPropagator(maxNodeServer,connection -> serverPropagator);
		maxNodeServer.launch();

		InetSocketAddress addr = address(maxNodeServer);
		ConvexRemote convex = Convex.connect(addr, null, clientKP);

		try {
			AccountKey result = convex.verifyPeer(
				serverKP.getAccountKey(),Message.LATTICE_PEER_CHALLENGE_CONTEXT)
				.get(5, TimeUnit.SECONDS);
			assertEquals(serverKP.getAccountKey(), result, "Should return server key");
			assertEquals(serverKP.getAccountKey(), convex.getVerifiedPeer());
		} finally {
			convex.close();
			assertNull(convex.getVerifiedPeer(), "Should be cleared on close");
		}
	}

	/**
	 * Test that verifyPeer with null expectedKey discovers the remote key.
	 */
	@Test
	public void testChallengeResponseDiscovery() throws Exception {
		AKeyPair serverKP = AKeyPair.generate();
		AKeyPair clientKP = AKeyPair.generate();

		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		LatticePropagator serverPropagator=unattachedPropagator(maxNodeServer);
		serverPropagator.setTransportKeyPair(serverKP);
		maxNodeServer.addPropagator(serverPropagator);
		selectInboundPropagator(maxNodeServer,connection -> serverPropagator);
		maxNodeServer.launch();

		InetSocketAddress addr = address(maxNodeServer);
		ConvexRemote convex = Convex.connect(addr, null, clientKP);

		try {
			// null expectedKey — accept whoever responds
			AccountKey result = convex.verifyPeer(
				null,Message.LATTICE_PEER_CHALLENGE_CONTEXT).get(5, TimeUnit.SECONDS);
			assertEquals(serverKP.getAccountKey(), result, "Should discover server key");
		} finally {
			convex.close();
		}
	}

	/**
	 * Test that verifyPeer fails when the expected key does not match
	 * the propagation endpoint's actual key.
	 */
	@Test
	public void testChallengeResponseWrongKey() throws Exception {
		AKeyPair serverKP = AKeyPair.generate();
		AKeyPair clientKP = AKeyPair.generate();
		AKeyPair wrongKP = AKeyPair.generate();

		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		LatticePropagator serverPropagator=unattachedPropagator(maxNodeServer);
		serverPropagator.setTransportKeyPair(serverKP);
		maxNodeServer.addPropagator(serverPropagator);
		selectInboundPropagator(maxNodeServer,connection -> serverPropagator);
		maxNodeServer.launch();

		InetSocketAddress addr = address(maxNodeServer);
		ConvexRemote convex = Convex.connect(addr, null, clientKP);

		try {
			AccountKey result = convex.verifyPeer(
				wrongKP.getAccountKey(),Message.LATTICE_PEER_CHALLENGE_CONTEXT)
				.get(5, TimeUnit.SECONDS);
			assertNull(result, "verifyPeer should fail for wrong server key");
			assertNull(convex.getVerifiedPeer());
		} finally {
			convex.close();
		}
	}

	/**
	 * Test that an application signing key is not implicitly used as the transport
	 * identity. Transport authentication must be configured explicitly.
	 */
	@Test
	public void testChallengeResponseNoTransportKey() throws Exception {
		AKeyPair applicationKP = AKeyPair.generate();
		AKeyPair clientKP = AKeyPair.generate();

		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store, null, LatticeContext.create(null, applicationKP));
		// Deliberately no setTransportKeyPair: lattice signing authority must not
		// leak into the connection-authentication role.
		allowSingleGroupInbound(maxNodeServer);
		maxNodeServer.launch();

		InetSocketAddress addr = address(maxNodeServer);
		ConvexRemote convex = Convex.connect(addr, null, clientKP);

		try {
			AccountKey result = convex.verifyPeer(
				AKeyPair.generate().getAccountKey(),Message.LATTICE_PEER_CHALLENGE_CONTEXT)
				.get(5, TimeUnit.SECONDS);
			assertNull(result, "verifyPeer should fail when server has no signing key");
		} finally {
			convex.close();
		}
	}

	/**
	 * The propagation endpoint signs only the lattice-route domain.
	 */
	@Test
	public void testChallengeResponseWithContext() throws Exception {
		AKeyPair serverKP = AKeyPair.generate();
		AKeyPair clientKP = AKeyPair.generate();
		ACell contextID = Strings.create("test-lattice-v1");

		ALattice<AInteger> lattice = MaxLattice.create();
		maxNodeServer = new TestNode<>(lattice, store);
		LatticePropagator serverPropagator=unattachedPropagator(maxNodeServer);
		serverPropagator.setTransportKeyPair(serverKP);
		maxNodeServer.addPropagator(serverPropagator);
		selectInboundPropagator(maxNodeServer,connection -> serverPropagator);
		maxNodeServer.launch();

		InetSocketAddress addr = address(maxNodeServer);
		ConvexRemote convex = Convex.connect(addr, null, clientKP);

		try {
			AccountKey result = convex.verifyPeer(
				serverKP.getAccountKey(), contextID).get(5, TimeUnit.SECONDS);
			assertNull(result, "endpoint must reject a different challenge context");
		} finally {
			convex.close();
		}
	}

	/** Deterministic connection whose identity challenge is completed by the test. */
	private static final class ControlledVerificationConvex extends Convex {
		private final CompletableFuture<AccountKey> verification = new CompletableFuture<>();
		private volatile boolean connected = true;
		private int closeCount;
		/** What every message is answered with */
		volatile Result answer = Result.SENT_MESSAGE;

		ControlledVerificationConvex() {
			super(null, null);
		}

		void completeVerification(AccountKey peerKey) {
			setVerifiedPeer(peerKey);
			verification.complete(peerKey);
		}

		void failVerification() {
			verification.completeExceptionally(new SecurityException("Challenge rejected"));
		}

		@Override
		public CompletableFuture<AccountKey> verifyPeer(AccountKey expectedKey) {
			return verification;
		}

		@Override
		public CompletableFuture<AccountKey> verifyPeer(AccountKey expectedKey, ACell contextID) {
			assertEquals(Message.LATTICE_PEER_CHALLENGE_CONTEXT,contextID);
			return verification;
		}

		@Override
		public boolean isConnected() {
			return connected;
		}

		@Override
		public CompletableFuture<Result> transact(SignedData<ATransaction> signedTransaction) {
			return CompletableFuture.completedFuture(Result.SENT_MESSAGE);
		}

		@Override
		public CompletableFuture<Result> messageRaw(Blob message) {
			return CompletableFuture.completedFuture(Result.SENT_MESSAGE);
		}

		@Override
		public CompletableFuture<Result> message(Message message) {
			return CompletableFuture.completedFuture(answer);
		}

		@Override
		public <T extends ACell> CompletableFuture<T> acquire(Hash hash, AStore targetStore) {
			return new CompletableFuture<>();
		}

		@Override
		public CompletableFuture<Result> requestStatus() {
			return CompletableFuture.completedFuture(Result.SENT_MESSAGE);
		}

		@Override
		protected CompletableFuture<Result> sendChallenge(SignedData<ACell> data) {
			return CompletableFuture.completedFuture(Result.SENT_MESSAGE);
		}

		@Override
		public CompletableFuture<Result> query(ACell query, Address address) {
			return CompletableFuture.completedFuture(Result.SENT_MESSAGE);
		}

		@Override
		public void close() {
			closeCount++;
			connected = false;
			verifiedPeer = null;
		}

		@Override
		public String toString() {
			return "Controlled verification connection";
		}

		@Override
		public InetSocketAddress getHostAddress() {
			return null;
		}

		@Override
		public void reconnect() {
			connected = true;
		}
	}
}
