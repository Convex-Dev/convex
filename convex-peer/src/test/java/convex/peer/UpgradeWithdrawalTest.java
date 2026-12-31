package convex.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.slf4j.event.Level;

import convex.api.Convex;
import convex.core.Result;
import convex.core.cpos.Belief;
import convex.core.cpos.Block;
import convex.core.cpos.Order;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.AccountStatus;
import convex.core.cvm.Address;
import convex.core.cvm.Keywords;
import convex.core.cvm.Migrations;
import convex.core.cvm.Peer;
import convex.core.cvm.State;
import convex.core.cvm.transactions.ATransaction;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.SignedData;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.MissingDataException;
import convex.core.exceptions.UpgradeError;
import convex.core.init.Init;
import convex.core.lang.Core;
import convex.core.store.MemoryStore;
import convex.testsupport.ExpectedLogs;

/**
 * Tests the peer-level response to a required upgrade this release cannot apply:
 * a full consensus freeze that leaves the server alive. See UPGRADE.md.
 *
 * These launch an isolated single-peer network (never the shared TestNetwork,
 * since halting the peer would break other tests). Methods run sequentially so
 * their live peer components do not contend with each other.
 */
@Execution(ExecutionMode.SAME_THREAD)
public class UpgradeWithdrawalTest {

	static final AKeyPair PEER_KP = AKeyPair.createSeeded(101);
	static final Address GENESIS = Address.create(Init.GENESIS_ADDRESS);

	/** Creates an isolated single peer on the given genesis State, with an in-memory store. */
	private static Server createIsolatedPeer(State genesis) throws Exception {
		HashMap<Keyword,Object> config=new HashMap<>();
		config.put(Keywords.KEYPAIR, PEER_KP);
		config.put(Keywords.STATE, genesis);
		config.put(Keywords.PORT, 0);
		config.put(Keywords.STORE, new MemoryStore());
		config.put(Keywords.AUTO_MANAGE, true);
		return Server.create(config);
	}

	/** Launches an isolated single peer on the plain genesis State, reading the wall clock. */
	private Server launchIsolatedPeer() throws Exception {
		Server s=createIsolatedPeer(GenesisStates.of(PEER_KP));
		launchIsolated(s);
		return s;
	}

	/**
	 * Creates an isolated single peer that reads the given clock from the outset, so no
	 * block or self-management decision ever sees the wall clock.
	 */
	private Server createIsolatedPeer(State genesis, LongSupplier clock) throws Exception {
		Server s=createIsolatedPeer(genesis);
		s.setTimeSource(clock);
		return s;
	}

	/**
	 * Launches a peer from createIsolatedPeer. Like launchLocalPeers it sets the peer's
	 * hostname, which the peer registers with its own transaction in its first block.
	 */
	private static void launchIsolated(Server s) throws Exception {
		s.launch();
		s.setHostname("localhost:"+s.getPort());
	}

	/**
	 * Expects the upgrade alerts a peer logs as it runs: its executor warns of an upgrade
	 * it cannot apply and halts at it, and its Belief propagator, preparing its own
	 * transactions, warns of withdrawing its stake. Opened before the peer launches, since
	 * its threads exist once it is created.
	 */
	private static ExpectedLogs upgradeAlerts(Server s) {
		return ExpectedLogs.onThreads(Server.upgradeLog.getName(),
			s.getCVMExecutor().thread,s.getBeliefPropagator().thread).open();
	}

	/** Closes a peer and waits for the threads that log its upgrade alerts to stop. */
	private static void stop(Server s) throws InterruptedException {
		s.close();
		s.getCVMExecutor().awaitStopped();
		s.getBeliefPropagator().awaitStopped();
	}

	/** Halts a peer's consensus from the test thread, which logs the halt as an error. */
	private static void halt(Server s, UpgradeError error) {
		ExpectedLogs logs=ExpectedLogs.onThreads(Server.upgradeLog.getName(),Thread.currentThread()).open();
		try (logs) {
			s.haltConsensus(error);
		}
		assertEquals(Level.ERROR,logs.records().get(0).level());
	}

	/**
	 * Confirms a transaction in a block dated {@code time}. The peer publishes at most one
	 * block per minimum block time of its clock, so once a block exists at the current
	 * instant the transaction cannot be included until the clock moves. Queuing it before
	 * moving the clock puts it in the first block at {@code time}, together with anything
	 * the peer decides to transact itself at that time.
	 */
	private Result transactAt(Server s, Convex convex, AtomicLong clock, long time, String source) throws Exception {
		TransactionHandler handler=s.getTransactionHandler();
		CompletableFuture<SignedData<ATransaction>> queued=new CompletableFuture<>();
		handler.setRequestObserver(queued::complete);
		try {
			CompletableFuture<Result> result=convex.transact(source);
			// An intake error completes the result without queuing the transaction
			CompletableFuture.anyOf(queued,result).get(5,TimeUnit.SECONDS);
			clock.set(time);
			return result.get(5,TimeUnit.SECONDS);
		} finally {
			handler.setRequestObserver(null);
		}
	}

	@Test
	public void testLeavesAnotherViablePeer() {
		// #597 guard: the never-last-viable-peer check underpinning best-efforts withdrawal.
		AccountKey k1 = PEER_KP.getAccountKey();
		AccountKey k2 = AKeyPair.createSeeded(202).getAccountKey();

		// Single peer: withdrawing it would leave no viable peer
		State single = GenesisStates.of(List.of(k1));
		assertFalse(TransactionHandler.leavesAnotherViablePeer(single, k1));

		// Two peers: withdrawing either still leaves the other viable
		State two = GenesisStates.of(List.of(k1, k2));
		assertTrue(TransactionHandler.leavesAnotherViablePeer(two, k1));
		assertTrue(TransactionHandler.leavesAnotherViablePeer(two, k2));

		// An unrelated key (controls no peer) sees both peers as "other viable"
		assertTrue(TransactionHandler.leavesAnotherViablePeer(two, AKeyPair.createSeeded(303).getAccountKey()));
	}

	@Test
	public void testHaltConsensusFlag() throws Exception {
		// Not launched: the flag is the Server's own, set and read on this thread
		Server s = createIsolatedPeer(GenesisStates.of(PEER_KP));
		try {
			assertFalse(s.isConsensusHalted());
			assertNull(s.getConsensusHalt());

			halt(s, UpgradeError.missing(5));
			assertTrue(s.isConsensusHalted());
			assertEquals(5L, s.getConsensusHalt().getVersion());

			// Idempotent: the first halt is recorded, later halts do not overwrite it
			s.haltConsensus(UpgradeError.missing(9));
			assertEquals(5L, s.getConsensusHalt().getVersion());
		} finally {
			s.close();
		}
	}

	@Test
	public void testSelfFreezeAtBoundaryDeterministic() throws Exception {
		// End-to-end: a live peer freezes ITSELF when consensus crosses the activation
		// of an upgrade this release cannot apply. Driven deterministically by an
		// injected clock — no wall-clock waiting. The genesis is the fully upgraded
		// state (all migrations applied, at MAX_VERSION) with one further upgrade
		// pending in the future; that version (MAX_VERSION+1) has no migration in this
		// release, so crossing it must freeze.
		long supported = Migrations.MAX_VERSION;
		long unsupported = supported + 1;
		State upgraded = Migrations.applyAll(GenesisStates.of(PEER_KP));
		long t0 = upgraded.getTimestamp().longValue();
		long activation = t0 + 100_000;
		State genesis = upgraded.withProtocolGlobals(supported,
				upgraded.getUpgradeVector().conj(CVMLong.create(activation)));

		// The peer reads this clock from launch. Start comfortably before the
		// activation so the peer operates normally.
		AtomicLong clock = new AtomicLong(t0 + 1000);
		Server s = createIsolatedPeer(genesis, clock::get);
		ExpectedLogs alerts = upgradeAlerts(s);
		// The peer stops before the scope closes
		try (alerts; AutoCloseable stopping = () -> stop(s)) {
			launchIsolated(s);
			try (Convex convex = Convex.connect(s, GENESIS, PEER_KP)) {
				// Early detection: the peer already knows an unsupported upgrade is
				// scheduled, well before the activation and before it withdraws.
				Migrations.UpgradeWarning warn = s.getUpgradeWarning();
				assertEquals(unsupported, warn.version);
				assertEquals(activation, warn.activation);

				// The peer's first block registers its hostname at the start instant
				s.awaitStatePosition(1).get(20, TimeUnit.SECONDS);

				// Normal operation before the boundary: a transaction confirms, version unchanged
				Result r=transactAt(s, convex, clock, t0 + 2000, "(def a 1)");
				assertFalse(r.isError(), () -> "pre-boundary transaction failed: " + r);
				assertEquals(supported, s.getPeer().getConsensusState().getProtocolVersion());
				assertFalse(s.isConsensusHalted());

				// Advance the clock past the activation. The next block is timestamped at
				// or beyond the activation, so applying it fires the (missing) upgrade
				// first — deterministically, from the controlled timestamp.
				clock.set(activation + 1);
				convex.transact("(def b 2)"); // fire-and-forget: this block never commits

				// Wait on the real halt signal (guaranteed to occur)
				UpgradeError halt = s.awaitConsensusHalt().get(20, TimeUnit.SECONDS);
				assertEquals(unsupported, halt.getVersion());
				assertTrue(s.isConsensusHalted());

				// The peer stayed at the supported version and never applied the boundary
				assertEquals(supported, s.getPeer().getConsensusState().getProtocolVersion());

				// Still alive for queries against the frozen state; b was never defined
				assertFalse(convex.querySync("a").isError());
				assertTrue(convex.querySync("b").isError());
			}
		}
		assertHaltLogged(alerts);
	}

	/** Checks the operator was told of the halt, as an error. */
	private static void assertHaltLogged(ExpectedLogs alerts) {
		assertTrue(alerts.records().stream().anyMatch(e -> e.level()==Level.ERROR), alerts.records()::toString);
	}

	@Test
	public void testLastPeerDoesNotWithdraw() throws Exception {
		// #597: a single peer is the last viable peer, so the never-last-peer guard must
		// prevent auto-withdrawal even in the pre-activation window with AUTO_MANAGE on.
		// The peer keeps its stake (no self-destruction) and still freezes at the boundary.
		// This drives the full withdrawal code path deterministically (single peer confirms
		// alone); the guard's positive branch is covered by testLeavesAnotherViablePeer.
		long supported = Migrations.MAX_VERSION;
		long unsupported = supported + 1;
		AccountKey myKey = PEER_KP.getAccountKey();
		State upgraded = Migrations.applyAll(GenesisStates.of(PEER_KP));
		long t0 = upgraded.getTimestamp().longValue();
		long activation = t0 + 60L*60*1000; // 60 min ahead, so the 5-10 min pre-window fits
		State genesis = upgraded.withProtocolGlobals(supported, upgraded.getUpgradeVector().conj(CVMLong.create(activation)));

		AtomicLong clock = new AtomicLong(t0 + 1000);
		Server s = createIsolatedPeer(genesis, clock::get);
		ExpectedLogs alerts = upgradeAlerts(s);
		// The peer stops before the scope closes
		try (alerts; AutoCloseable stopping = () -> stop(s)) {
			launchIsolated(s);
			long stake0 = s.getPeer().getConsensusState().getPeer(myKey).getPeerStake();
			assertTrue(stake0 > 0);

			try (Convex convex = Convex.connect(s, GENESIS, PEER_KP)) {
				// The peer's first block registers its hostname at the start instant
				s.awaitStatePosition(1).get(20, TimeUnit.SECONDS);

				// Confirm a transaction deep in the withdrawal window (past any randomised instant,
				// before the boundary). The peer decides whether to withdraw before filling the
				// block, so any withdrawal would be in the same block as this transaction.
				Result r=transactAt(s, convex, clock, activation - 60*1000, "(def a 1)");
				assertFalse(r.isError(), () -> "in-window transaction failed: " + r);

				// The last viable peer did NOT withdraw: still fully staked (a withdrawal would
				// zero the stake; peer rewards may only increase it), and still operating.
				assertTrue(s.getPeer().getConsensusState().getPeer(myKey).getPeerStake() >= stake0,
						"last viable peer must not have withdrawn its stake");
				assertFalse(s.isConsensusHalted());

				// It still freezes at the boundary
				clock.set(activation + 1);
				convex.transact("(def b 2)");
				UpgradeError halt = s.awaitConsensusHalt().get(20, TimeUnit.SECONDS);
				assertEquals(unsupported, halt.getVersion());
			}
		}
		assertHaltLogged(alerts);
	}

	@Test
	public void testHaltedPeerFreezesButServesQueries() throws Exception {
		Server s = launchIsolatedPeer();
		// The client closes before the finally closes the peer
		try (Convex convex = Convex.connect(s, GENESIS, PEER_KP)) {
			// Consensus works before the halt
			Result r = convex.transactSync("(def a 1)");
			assertFalse(r.isError(), () -> "Setup transaction failed: " + r);

			// Freeze consensus exactly as the executor would on an unsupported upgrade
			halt(s, UpgradeError.missing(2));
			assertTrue(s.isConsensusHalted());

			// Server stays alive: queries still resolve against the frozen state
			Result q = convex.querySync("a");
			assertFalse(q.isError());
			assertEquals(CVMLong.create(1), q.getValue());

			// Consensus is frozen: a transaction submitted after the halt is taken in,
			// but no round of the Belief propagator proposes it. Run one round here, on
			// a queued Belief so that it does not wait: it leaves the transaction queued.
			TransactionHandler handler = s.getTransactionHandler();
			CompletableFuture<SignedData<ATransaction>> queued = new CompletableFuture<>();
			handler.setRequestObserver(queued::complete);
			CompletableFuture<Result> f = convex.transact("(def b 2)");
			SignedData<ATransaction> tx = queued.get(5, TimeUnit.SECONDS);
			// Not started: this test thread runs it
			BeliefPropagator round = new BeliefPropagator(s);
			round.belief = s.getBelief();
			assertTrue(round.queueBelief(s.getBelief()));
			round.loop();
			assertTrue(handler.transactionQueue.contains(tx), "the transaction is not proposed");
			assertFalse(f.isDone());

			// State did not advance: b was never defined
			Result q2 = convex.querySync("b");
			assertTrue(q2.isError());
		} finally {
			s.close();
		}
	}

	/**
	 * An upgrade that finds data missing from the peer's store withdraws the peer like
	 * any other failed upgrade, and is not retried.
	 */
	@Test
	public void testMissingDataAtUpgradeWithdraws() throws Exception {
		Server s = launchIsolatedPeer();
		ExpectedLogs alerts = upgradeAlerts(s);
		// The peer stops before the scope closes
		try (alerts; AutoCloseable stopping = () -> stop(s); MemoryStore hollowStore = new MemoryStore()) {
			// Stop Belief updates, so the executor computes only the Belief given here
			BeliefPropagator propagator = s.getBeliefPropagator();
			propagator.close();
			propagator.awaitStopped();

			// v1 is due, but the core account's environment it upgrades is not held
			State genesis = GenesisStates.of(PEER_KP);
			long activation = genesis.getTimestamp().longValue() + 1000;
			AccountStatus core = genesis.getAccount(Core.CORE_ADDRESS);
			AccountStatus hollowCore = hollowStore.decode(core.getEncoding());
			State pending = genesis.withProtocolGlobals(0, Vectors.of(CVMLong.create(activation)))
					.putAccount(Core.CORE_ADDRESS, hollowCore);
			s.getCVMExecutor().setPeer(Peer.create(PEER_KP, pending));

			SignedData<Block> block = PEER_KP.signData(Block.of(activation));
			Order order = Order.create().append(block).withConsensusPoints(new long[] {1,1,1,1}).withTimestamp(1);
			s.getCVMExecutor().queueUpdate(Belief.create(PEER_KP.signData(order)));

			UpgradeError halt = s.awaitConsensusHalt().get(10, TimeUnit.SECONDS);
			assertEquals(1L, halt.getVersion());
			assertInstanceOf(MissingDataException.class, halt.getCause());
		}
		assertHaltLogged(alerts);
	}
}
