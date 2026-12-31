package convex.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.ErrorCodes;
import convex.core.Result;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.ASet;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blobs;
import convex.core.data.Hash;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.message.ChallengeSigner;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.message.MessageType;
import convex.core.store.MemoryStore;
import convex.lattice.LatticeComponent;
import convex.lattice.LatticeHost;
import convex.lattice.generic.SetLattice;
import convex.net.IncomingHandler;

/**
 * What a group answers to a node that has dialled in and is still being challenged for
 * the key it claims. A dialling node sends its first requests once its own challenge is
 * answered, whether or not it has proved its key by then.
 */
class ChallengedConnectionTest {

	private final AKeyPair servedKey=AKeyPair.createSeeded(720);
	private final AKeyPair memberKey=AKeyPair.createSeeded(721);

	private MemoryStore store;
	private LatticeNode<ASet<CVMLong>> served;
	private LatticePropagator group;
	private LatticeComponent<ASet<CVMLong>> app;

	@BeforeEach void launch() throws Exception {
		store=new MemoryStore();
		var host=LatticeHost.<ASet<CVMLong>>create(Sets.of(7),store);
		app=host.addApplication(new LatticeComponent<>(SetLattice.<CVMLong>create(),host.cursor()));
		served=new LatticeNode<>(host,NodeConfig.port(-1)).launch();
		served.setIdentity(DID.forKey(servedKey.getAccountKey()),servedKey);
		group=served.createPropagator();
		group.setPolicy(LatticeGroupPolicy.members(memberKey.getAccountKey()::equals));
	}

	@AfterEach void close() throws Exception {
		served.close();
		store.close();
	}

	/** A node that dials in, driven one message at a time. */
	private final class Dialler {
		final NodeServerTest.ScriptedPeer connection=new NodeServerTest.ScriptedPeer(null);
		final IncomingHandler handler=group.accept(connection);
		final ChallengeSigner signer;
		final CompletableFuture<Result> pushed=new CompletableFuture<>();
		final CompletableFuture<Result> read=new CompletableFuture<>();
		private final AtomicLong nextID=new AtomicLong();

		Dialler(AKeyPair key) {
			signer=ChallengeSigner.create(key,Message.LATTICE_PEER_CHALLENGE_CONTEXT);
		}

		/** Sends a request, whose second element is its ID. */
		CompletableFuture<Result> request(MessageType type,ACell... payload) {
			CVMLong id=CVMLong.create(nextID.getAndIncrement());
			payload[1]=id;
			assertNull(handler.handle(Message.create(type,Vectors.create(payload)).withConnection(connection)),"taken at once");
			return connection.result(id);
		}

		/** Challenges the served node by name, then pushes and reads as soon as it is answered. */
		CompletableFuture<Result> dial() {
			var answered=request(MessageType.CHALLENGE,MessageTag.CHALLENGE,null,
				signer.challenge(Hash.EMPTY_HASH,servedKey.getAccountKey()));
			answered.thenRun(() -> {
				request(MessageType.LATTICE_VALUE,MessageTag.LATTICE_VALUE,null,Vectors.empty(),Sets.of(1))
					.thenAccept(pushed::complete);
				request(MessageType.LATTICE_QUERY,MessageTag.LATTICE_QUERY,null,Vectors.empty())
					.thenAccept(read::complete);
			});
			return answered;
		}

		Message challengedBack() throws Exception {
			Message challenge=connection.requests.poll(5,TimeUnit.SECONDS);
			assertNotNull(challenge,"the claimant is challenged back");
			return challenge;
		}

		/** Answers the challenge back with a key. */
		void prove(Message challenge,ChallengeSigner with) throws Exception {
			AVector<ACell> payload=challenge.getPayload();
			@SuppressWarnings("unchecked")
			Result answer=with.answer((SignedData<ACell>)payload.get(2));
			assertNull(handler.handle(Message.createResult(answer.withID(challenge.getRequestID())).withConnection(connection)));
		}
	}

	/** Returns once the group has dealt with everything sent before this call. */
	private void settle() throws Exception {
		await(new Dialler(AKeyPair.createSeeded(722)).request(MessageType.PING,MessageTag.PING,null));
	}

	private static Result await(CompletableFuture<Result> result) throws Exception {
		return result.get(5,TimeUnit.SECONDS);
	}

	/** Answers this node's challenge only once everything already sent has been dealt with. */
	private void proveLate(Dialler dialler,ChallengeSigner with) throws Exception {
		Message challenge=dialler.challengedBack();
		settle();
		dialler.prove(challenge,with);
	}

	@Test void aMembersFirstRequestsAreJudgedByTheKeyItProves() throws Exception {
		var member=new Dialler(memberKey);
		member.dial();
		proveLate(member,member.signer);

		assertFalse(await(member.pushed).isError());
		assertTrue(app.value().contains(CVMLong.ONE));
		ASet<CVMLong> value=await(member.read).getValue();
		assertTrue(value.contains(CVMLong.create(7)));
	}

	/** Where a node with no proved key is served, it is answered without waiting for its proof. */
	@Test void aPublicGroupDoesNotWaitForTheProof() throws Exception {
		group.setPolicy(LatticeGroupPolicy.PUBLIC);
		var member=new Dialler(memberKey);
		member.dial();

		assertFalse(await(member.pushed).isError());
		assertFalse(await(member.read).isError());
		assertFalse(member.connection.isTrusted());
	}

	/** A node that proves a key the group refuses still learns whom it reached. */
	@Test void aStrangerIsAnsweredAndThenRefused() throws Exception {
		group.setPolicy(group.getPolicy().withAuthentication(key -> true));
		var stranger=new Dialler(AKeyPair.createSeeded(723));
		var proved=new ArrayList<AccountKey>();
		group.setInboundAuthenticationListener((connection,key) -> {
			if (connection==stranger.connection) proved.add(key);
		});
		var answered=stranger.dial();
		proveLate(stranger,stranger.signer);

		assertFalse(await(answered).isError());
		assertEquals(List.of(stranger.signer.getAccountKey()),proved,"reported by the time it is answered");
		assertEquals(ErrorCodes.TRUST,await(stranger.pushed).getErrorCode());
		assertEquals(ErrorCodes.TRUST,await(stranger.read).getErrorCode());
	}

	/** So does one that fails to prove the key it claims. */
	@Test void aFailedProofIsAnsweredAndThenRefused() throws Exception {
		var claimant=new Dialler(memberKey);
		var answered=claimant.dial();
		group.setInboundAuthenticationListener((connection,key) -> fail("Nothing was proved"));
		proveLate(claimant,ChallengeSigner.create(AKeyPair.createSeeded(723),Message.LATTICE_PEER_CHALLENGE_CONTEXT));

		assertFalse(await(answered).isError());
		assertEquals(ErrorCodes.TRUST,await(claimant.pushed).getErrorCode());
		assertFalse(app.value().contains(CVMLong.ONE));
	}

	/** Cells sent ahead of a push are kept only from a node that may push. */
	@Test void aNodeThatMayNotPushStoresNothing() throws Exception {
		group.setPolicy(group.getPolicy().withPush(key -> false));
		var reader=new Dialler(memberKey);
		reader.dial();
		reader.prove(reader.challengedBack(),reader.signer);
		assertFalse(await(reader.read).isError());

		ACell cell=Blobs.createRandom(400);
		var data=Message.create(MessageType.DATA,Vectors.create(MessageTag.DATA,cell)).withConnection(reader.connection);
		assertNull(reader.handler.handle(data));
		settle();
		assertNull(store.refForHash(cell.getHash()));
		group.setPolicy(LatticeGroupPolicy.members(memberKey.getAccountKey()::equals));
		assertNull(reader.handler.handle(data));
		settle();
		assertNotNull(store.refForHash(cell.getHash()));
	}

	/** Only the challenge that earned a challenge back waits for it, so a sender cannot pile up answers. */
	@Test void aRepeatedChallengeIsAnsweredAtOnce() throws Exception {
		var member=new Dialler(memberKey);
		var first=member.dial();
		Message challenge=member.challengedBack();
		await(member.request(MessageType.CHALLENGE,MessageTag.CHALLENGE,null,
			member.signer.challenge(Hash.EMPTY_HASH,servedKey.getAccountKey())));
		assertFalse(first.isDone());
		member.prove(challenge,member.signer);
		assertFalse(await(first).isError());
	}
}
