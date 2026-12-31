package convex.peer;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.event.Level;

import convex.api.Convex;
import convex.core.Result;
import convex.core.cpos.Block;
import convex.core.cpos.CPoSConstants;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Address;
import convex.core.cvm.Keywords;
import convex.core.cvm.Peer;
import convex.core.cvm.State;
import convex.core.cvm.transactions.Invoke;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AccountKey;
import convex.core.data.Cells;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.Keyword;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.BadSignatureException;
import convex.core.exceptions.ResultException;
import convex.core.init.Init;
import convex.core.store.MemoryStore;
import convex.testsupport.ExpectedLogs;

public class JoinNetworkTest {
	private static TestNetwork network;
	
	@BeforeAll
	public static void init() {
		network = TestNetwork.getInstance();
	}

	@Test
	public void testJoinNetwork() throws IOException, InterruptedException, ExecutionException, TimeoutException, BadSignatureException, ResultException, PeerException {
		AKeyPair kp=AKeyPair.generate();
		AccountKey peerKey=kp.getAccountKey();

		// We plan to stake twice the minimum amount
		long STAKE=CPoSConstants.MINIMUM_EFFECTIVE_STAKE*2;
		
		// A peer controller account with enough coins to stake, and a test user account
		Address controller=network.createAccount(kp.getAccountKey(),STAKE*2);
		Address user=network.createAccount(kp.getAccountKey(),STAKE);

		synchronized(network.SERVER) {
			try (Convex convex=Convex.connect(network.SERVER.getHostAddress(), controller, kp)) {
				Result cresult=convex.transactSync(Invoke.create(controller, 0, "(create-peer "+peerKey+" "+STAKE+")"));
				assertFalse(cresult.isError(),()->"Failed to create peer: "+cresult.toString());
			}

			HashMap<Keyword,Object> config=new HashMap<>();
			config.put(Keywords.KEYPAIR,kp);
			config.put(Keywords.CONTROLLER,controller);
			config.put(Keywords.SOURCE,network.SERVER.getHostAddress());
			config.put(Keywords.PORT,0);

			// Closed when the test ends: later tests on the shared network do not run with this peer
			try (MemoryStore store=new MemoryStore()) {
				config.put(Keywords.STORE,store);
				try (Server newServer=API.launchPeer(config)) {
					// make peer connections directly
					newServer.getConnectionManager().connectToPeer(network.SERVER.getHostAddress()).join();
					network.SERVER.getConnectionManager().connectToPeer(newServer.getHostAddress()).join();

					// TODO: should these be in consensus at this point since just synced
					// note: shouldn't matter which is the current store
					// assertEquals(newServer.getPeer().getConsensusState(),network.SERVER.getPeer().getConsensusState());

					try (Convex client=Convex.connect(newServer.getHostAddress(), user, kp)) {
						client.setNextSequence(1); // avoids a potential stale query

						// TODO: this failed for some people, why is it even here?
						// assertEquals(ErrorCodes.NOBODY,client.transactSync("*address*").getErrorCode());

						Result r=client.requestStatus().get(10000,TimeUnit.MILLISECONDS);
						assertFalse(r.isError());
					}
				}
			}
		}
	}

	@Test
	public void testJoinReplaysInsteadOfAdoptingRemoteState() throws Exception {
		AKeyPair sourceKeyPair=AKeyPair.createSeeded(987654321);
		// Shared: the soak test runs this test thousands of times in one JVM
		State genesis=GenesisStates.of(sourceKeyPair);
		Peer correct=Peer.create(sourceKeyPair,genesis);
		Block block=Block.of(correct.getTimestamp(),sourceKeyPair.signData(
				Invoke.create(Init.GENESIS_ADDRESS,1,"*address*")));
		correct=correct.proposeBlock(block)
				.mergeBeliefs().mergeBeliefs().mergeBeliefs().mergeBeliefs()
				.updateState();
		assertEquals(1,correct.getStatePosition());

		Server source=null;
		Server destination=null;
		MemoryStore sourceStore=new MemoryStore();
		MemoryStore destinationStore=new MemoryStore();
		try {
			State corruptState=correct.getConsensusState().withTimestamp(
					correct.getConsensusState().getTimestamp().longValue()+1);
			AMap<Keyword,ACell> corruptData=correct.toData().assoc(Keywords.STATE,corruptState);
			Peer advertised=Peer.fromData(sourceKeyPair,corruptData);

			// Seed a store with the advertised peer data and restore from it, rather than
			// injecting into a running server. Setting the CVMExecutor's peer is not enough:
			// the BeliefPropagator keeps its own pre-injection Belief and feeds it back through
			// queueUpdate, and that Order carries no blocks (finality 0), so the executor
			// correctly truncates the state back to 0 and the source then advertises 0.
			// Restoring at launch initialises every component from the same peer data.
			AMap<ACell,ACell> rootData=Maps.empty().assoc(sourceKeyPair.getAccountKey(),corruptData);
			// Persisted: a memory store's root holds only what is set, and a restore reads it from the store
			rootData=Cells.persist(rootData,sourceStore);
			sourceStore.setRootData(rootData);
			sourceStore.storeTopRef(advertised.getGenesisState().getRef(),Ref.PERSISTED,null);
			sourceStore.storeTopRef(advertised.getBelief().getRef(),Ref.PERSISTED,null);
			Cells.persist(corruptState,sourceStore);

			HashMap<Keyword,Object> sourceConfig=new HashMap<>();
			sourceConfig.put(Keywords.KEYPAIR,sourceKeyPair);
			sourceConfig.put(Keywords.STATE,genesis);
			sourceConfig.put(Keywords.STORE,sourceStore);
			sourceConfig.put(Keywords.RESTORE,true);
			sourceConfig.put(Keywords.PORT,0);
			source=API.launchPeer(sourceConfig);
			try (Convex sourceClient=Convex.connect(source.getHostAddress())) {
				Result statusResult=sourceClient.requestStatus().get(10,TimeUnit.SECONDS);
				assertFalse(statusResult.isError(),()->"Source status failed: "+statusResult);
				AMap<Keyword,ACell> status=API.ensureStatusMap(statusResult.getValue());
				assertNotNull(status,"Source returned an invalid status payload");
				assertEquals(CVMLong.create(correct.getStatePosition()),status.get(Keywords.STATE_POSITION));
			}

			AKeyPair destinationKeyPair=AKeyPair.createSeeded(987654322);
			HashMap<Keyword,Object> destinationConfig=new HashMap<>();
			destinationConfig.put(Keywords.KEYPAIR,destinationKeyPair);
			destinationConfig.put(Keywords.STORE,destinationStore);
			destinationConfig.put(Keywords.PORT,0);
			destinationConfig.put(Keywords.SOURCE,source.getHostAddress());
			// Joining warns on this thread that its replay differs from the state advertised
			ExpectedLogs logs=ExpectedLogs.onThreads(Server.class.getName(),Thread.currentThread()).open();
			try (logs) {
				destination=API.launchPeer(destinationConfig);
			}
			assertEquals(List.of(Level.WARN),logs.records().stream().map(ExpectedLogs.Entry::level).toList(),
				"the divergence warning, and nothing else");

			// Wait on the real signal rather than reading the live peer: the executor thread
			// advances state asynchronously once launched, and a peer whose finality point is
			// behind its state truncates on update, so an immediate read can observe either an
			// earlier position or a momentary rollback. Assert against the snapshot returned
			// here, so the checks below all describe the same observation.
			Peer joined=destination.awaitStatePosition(correct.getStatePosition())
					.get(10,TimeUnit.SECONDS);

			assertEquals(correct.getStatePosition(),joined.getStatePosition());
			assertEquals(correct.getConsensusState().getHash(),
					joined.getConsensusState().getHash());
			assertNotEquals(advertised.getConsensusState().getHash(),
					joined.getConsensusState().getHash());
		} finally {
			Server destinationPeer=destination;
			Server sourcePeer=source;
			assertAll("Close the peers and their stores",
				() -> { if (destinationPeer!=null) destinationPeer.close(); },
				() -> { if (sourcePeer!=null) sourcePeer.close(); },
				destinationStore::close,
				sourceStore::close);
		}
	}

}
