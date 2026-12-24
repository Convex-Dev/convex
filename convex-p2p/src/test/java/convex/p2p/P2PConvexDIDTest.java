package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import convex.auth.did.DIDConvex;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.util.Multikey;
import convex.core.cvm.Context;
import convex.core.cvm.Migrations;
import convex.core.cvm.State;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Strings;
import convex.core.init.Init;
import convex.core.lang.RT;
import convex.core.lang.Reader;
import convex.core.store.MemoryStore;
import convex.net.PeerConnectionException;
import convex.net.PeerName;
import convex.node.NodeConfig;
import convex.social.Social;
import convex.social.SocialUser;

/** Transport authentication and signed application ownership have distinct subjects and keys. */
class P2PConvexDIDTest {
	private static final AString AUTHOR=Strings.create("did:convex:id.1");
	private static final PeerName HOST=new PeerName(URI.create("did:convex:id.2"),null);

	@Test
	void discoversNodeAndReplicatesSignedPostThroughComputedCNS() throws Exception {
		AKeyPair author=AKeyPair.generate();
		AKeyPair server=AKeyPair.generate();
		AKeyPair client=AKeyPair.generate();
		State genesis=Migrations.applyAll(Init.createTestState(List.of(author.getAccountKey())));
		Context ctx=Context.create(genesis,Init.GOVERNANCE_ADDRESS);
		ctx=eval(ctx,"(*registry*/create 'id nil *address* nil [@convex.did :ids])");
		ctx=eval(ctx,"(call @convex.did (create))");
		ctx=eval(ctx,"(call @id.1 (authorise #{"+Init.GENESIS_ADDRESS+"}))");
		ctx=eval(ctx,"(call @convex.did (create))");
		AtomicReference<State> state=new AtomicReference<>(ctx.getState());

		try (MemoryStore left=new MemoryStore(); MemoryStore right=new MemoryStore()) {
			P2PNode publisher=P2PNode.create(left,NodeConfig.localNetwork(),server,P2PLattice.NODE_ROOT,
				DIDKeyAuthorizer.forState(state.get(),List.of(AUTHOR))).serveAllInbound();
			try (var host=publisher.getNodeServer().getHost(); publisher) {
				SocialUser user=publisher.social(AUTHOR,author).user(AUTHOR).fork();
				Blob post=user.feed().post("Signed by a registry member");
				user.sync();
				publisher.launch();
				String document="""
					{"authentication":[{"id":"#node","type":"Multikey","controller":"did:convex:id.2",
					  "publicKeyMultibase":"%s"}],
					 "service":[{"id":"#lattice","type":"ConvexLatticeNode",
					  "serviceEndpoint":"tcp://127.0.0.1:%d"}]}
					""".formatted(Multikey.encodePublicKey(server.getAccountKey()),publisher.getPort());
				ctx=eval(ctx,"(call @id.2 (update "+RT.print(Strings.create(document))+"))");
				state.set(ctx.getState());

				P2PNode reader=P2PNode.create(right,NodeConfig.localNetwork(),client,P2PLattice.NODE_ROOT,
					DIDKeyAuthorizer.forState(state.get(),List.of(AUTHOR))).didResolver(DIDConvex.resolver(state::get));
				try (var readerHost=reader.getNodeServer().getHost(); reader) {
					Social social=reader.social(client);
					reader.pinSocial(AUTHOR);
					reader.launch();
					var connected=reader.connect(HOST).get(10,TimeUnit.SECONDS);
					assertEquals(server.getAccountKey(),connected.getVerifiedPeer());
					var received=reader.propagationGroup().whenAnnounced(v -> social.user(AUTHOR).feed().getPost(post)!=null);
					publisher.getApplication().sync();
					reader.getApplication().sync();
					received.get(10,TimeUnit.SECONDS);
					assertNotNull(social.user(AUTHOR).feed().getPost(post));

					// A new lookup uses the refreshed snapshot, even with a route already open.
					state.set(eval(ctx,"(call @id.2 (deactivate))").getState());
					var failure=assertThrows(ExecutionException.class,() -> reader.connect(HOST).get(10,TimeUnit.SECONDS));
					assertInstanceOf(PeerConnectionException.class,failure.getCause());
					assertTrue(failure.getCause().getMessage().contains("deactivated"));
				}
			}
		}
	}

	private static Context eval(Context ctx,String form) {
		Context result=ctx.eval(Reader.read(form));
		assertFalse(result.isExceptional(),() -> form+" failed: "+result.getValue());
		return result;
	}
}
