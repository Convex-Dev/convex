package convex.gui.social;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Keyword;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.gui.node.TestNodes;
import convex.p2p.P2PNode;

/** What a person sees and does in a session, without a display. */
class SocialSessionTest {
	@RegisterExtension final TestNodes nodes=new TestNodes();
	private final AKeyPair alice=AKeyPair.generate();
	private final AKeyPair bob=AKeyPair.generate();

	private SocialSession session() throws Exception {
		return session(nodes.node());
	}

	private static SocialSession session(P2PNode node) {
		return new SocialSession(node,TestNodes.addressBook(node));
	}

	/** Waits until a change to a session's node makes the condition true. */
	private static void await(SocialSession session,BooleanSupplier condition) throws Exception {
		var done=new CompletableFuture<Void>();
		try (var watch=session.node().getCursor().watch((before,after) -> { if (condition.getAsBoolean()) done.complete(null); })) {
			if (condition.getAsBoolean()) return;
			done.get(10,TimeUnit.SECONDS);
		}
	}

	private static ACell last(AVector<AHashMap<Keyword,ACell>> rows,Keyword field) {
		return rows.isEmpty()?null:rows.get(rows.count()-1).get(field);
	}

	/** The row of the post with this text, or null. Posts made in the same millisecond have no order of their own. */
	private static AHashMap<Keyword,ACell> post(AVector<AHashMap<Keyword,ACell>> rows,String text) {
		AHashMap<Keyword,ACell> found=null;
		long latest=0;
		for (var row:rows) {
			long time=((CVMLong)row.get(SocialSession.TIMESTAMP)).longValue();
			assertTrue(latest<=time,"Posts are shown oldest first");
			latest=time;
			if (Strings.create(text).equals(row.get(SocialSession.TEXT))) found=row;
		}
		return found;
	}

	private static void assertAnswers(AHashMap<Keyword,ACell> question,AHashMap<Keyword,ACell> answer) {
		assertEquals(question.get(SocialSession.ID),((AHashMap<?,?>)answer.get(SocialSession.PARENT)).get(SocialSession.ID));
	}

	@Test void twoPeopleTalkInARoomAndFollowEachOther() throws Exception {
		try (var hub=session(); var a=session(); var b=session()) {
			String address="0x"+hub.node().getNodeKey().toHexString()+"@tcp://localhost:"+hub.node().getPort();
			a.connect(address).get(10,TimeUnit.SECONDS);
			b.connect(address).get(10,TimeUnit.SECONDS);
			assertEquals(1,a.node().getSeeds().size(),"A node someone connects to is there for the next start");

			a.signIn(DID.forKey(alice.getAccountKey()),alice);
			a.setName("Alice");
			Blob room=a.createRoom("Gardening");
			hub.joinRoom(room);
			a.postInRoom(room,"Which roses?",null);

			b.signIn(DID.forKey(bob.getAccountKey()),bob);
			b.joinRoom(room);
			await(b,() -> Strings.create("Alice").equals(last(b.posts(room),SocialSession.NAME)));
			var question=post(b.posts(room),"Which roses?");
			assertEquals(DID.forKey(alice.getAccountKey()),question.get(SocialSession.AUTHOR));
			assertNull(question.get(SocialSession.PARENT));
			assertEquals(Strings.create("Gardening"),last(b.rooms(),SocialSession.NAME));
			assertEquals(CVMLong.ONE,last(b.rooms(),SocialSession.COUNT));

			b.postInRoom(room,"Climbing ones",question);
			await(a,() -> post(a.posts(room),"Climbing ones")!=null);
			assertAnswers(question,post(a.posts(room),"Climbing ones"));

			// Alice is known to Bob through the room, so following her needs no DID exchanged
			assertEquals(CVMBool.FALSE,last(b.people(),SocialSession.FOLLOWING));
			b.follow(DID.forKey(alice.getAccountKey()),true);
			assertEquals(CVMBool.TRUE,last(b.people(),SocialSession.FOLLOWING));
			a.postToFeed("New greenhouse",null);
			await(b,() -> post(b.timeline(),"New greenhouse")!=null);
			var news=post(b.timeline(),"New greenhouse");
			b.postToFeed("Congratulations",news);
			assertEquals(2,b.timeline().count());
			assertAnswers(news,post(b.timeline(),"Congratulations"));
			b.follow(DID.forKey(alice.getAccountKey()),false);
			assertEquals(1,b.timeline().count());

			b.leaveRoom(room);
			assertTrue(b.rooms().isEmpty());
			assertTrue(b.posts(room).isEmpty());
		}
	}

	@Test void readingNeedsNoIdentityButPostingDoes() throws Exception {
		try (var session=session()) {
			assertNull(session.me());
			assertTrue(session.rooms().isEmpty());
			assertTrue(session.timeline().isEmpty());
			assertTrue(session.people().isEmpty());
			assertThrows(IllegalStateException.class,() -> session.createRoom("Gardening"));
			assertThrows(IllegalStateException.class,() -> session.postToFeed("hello",null));
			assertThrows(IllegalStateException.class,() -> session.follow(DID.forKey(bob.getAccountKey()),true));

			session.signIn(DID.forKey(alice.getAccountKey()),alice);
			assertEquals(DID.forKey(alice.getAccountKey()),session.me().get(SocialSession.ID));
			session.postToFeed("hello",null);
			session.signOut();
			assertNull(session.me());
			assertThrows(IllegalStateException.class,() -> session.postToFeed("again",null));
		}
	}

	/** Such as an agent speaking with its owner's key. */
	@Test void hostedAuthorsHaveDistinctProfilesAndFeeds() throws Exception {
		try (var session=session()) {
			session.signIn(DID.forKey(alice.getAccountKey()),alice);
			session.setName("Alice");
			Blob room=session.createRoom("Gardening");
			var agent=DID.forKey(alice.getAccountKey()).append(":g:scout");
			session.node().rooms().room(room).post(agent,alice::signData,"Pruning time",null);
			var row=post(session.posts(room),"Pruning time");
			assertEquals(agent,row.get(SocialSession.AUTHOR));
			assertNull(row.get(SocialSession.NAME),"Never shown under the name of the key's owner");
			session.follow(agent,true);
			var scout=session.node().social(agent,alice).user(agent);
			scout.profile().setName("Scout");
			scout.feed().post("Agent news");
			assertEquals(Strings.create("Scout"),post(session.timeline(),"Agent news").get(SocialSession.NAME));
		}
	}

	/** A name the user gives someone is shown to them alone, for that identity alone. */
	@Test void theUsersOwnNamesAreShownBesideClaimedOnesAndStayPrivate() throws Exception {
		try (var session=session()) {
			session.signIn(DID.forKey(alice.getAccountKey()),alice);
			var agent=DID.forKey(alice.getAccountKey()).append(":g:scout");
			var bobDID=DID.forKey(bob.getAccountKey());
			Blob room=session.createRoom("Gardening");
			session.node().rooms().room(room).post(bobDID,bob::signData,"Which roses?",null);
			session.node().rooms().room(room).post(agent,alice::signData,"Pruning time",null);
			session.setName("Alice");
			session.follow(bobDID,true);

			var signals=new AtomicInteger();
			Runnable stop=session.changes().subscribe(signals::incrementAndGet);
			session.addressBook().setName(bobDID,"Bob from the library");
			session.addressBook().setName(DID.forKey(alice.getAccountKey()),"Me");
			assertTrue(signals.get()>0,"views read again");
			stop.run();

			var name=Strings.create("Bob from the library");
			assertEquals(name,post(session.posts(room),"Which roses?").get(SocialSession.LOCAL_NAME));
			assertEquals(name,last(session.people(),SocialSession.LOCAL_NAME));
			assertNull(last(session.people(),SocialSession.NAME),"Bob claims no name");
			assertNull(post(session.posts(room),"Pruning time").get(SocialSession.LOCAL_NAME),"not the agent's name");
			assertEquals(Strings.create("Me"),session.me().get(SocialSession.LOCAL_NAME));
			assertEquals(Strings.create("Alice"),session.me().get(SocialSession.NAME));
			assertNull(session.node().social().user(bobDID).profile().name(),"naming someone publishes nothing");
		}
	}

	/** Everything done as a hosted identity names that identity, though its owner's key signs. */
	@Test void aHostedIdentitySignsInAndActsAsItself() throws Exception {
		try (var session=session()) {
			var aliceDID=DID.forKey(alice.getAccountKey());
			var agent=aliceDID.append(":g:scout");
			session.signIn(agent,alice);
			assertEquals(agent,session.me().get(SocialSession.ID));
			session.setName("Scout");
			Blob room=session.createRoom("Pruning");
			assertEquals(agent,session.node().rooms().room(room).creatorDID());
			session.postInRoom(room,"Pruning time",null);
			assertEquals(agent,post(session.posts(room),"Pruning time").get(SocialSession.AUTHOR));
			session.postToFeed("Agent news",null);
			assertEquals(agent,post(session.timeline(),"Agent news").get(SocialSession.AUTHOR));
			session.follow(DID.forKey(bob.getAccountKey()),true);
			assertTrue(session.node().social().user(agent).follows().isFollowing(bob.getAccountKey()));
			assertNull(session.node().social().user(aliceDID).follows().getActive(),"nothing in the name of the key's owner");
			assertNull(session.node().social().user(aliceDID).profile().name());

			// A key the node does not accept changes nothing
			assertThrows(IllegalArgumentException.class,() -> session.signIn(agent,bob));
			assertEquals(Strings.create("Scout"),session.me().get(SocialSession.NAME));
			session.postToFeed("Still here",null);
			session.signOut();
			assertThrows(RuntimeException.class,() -> session.node().social().user(agent).profile().setName("Mallory"));
		}
	}

	@Test void aRoomNotYetReceivedIsListedButCannotTakePosts() throws Exception {
		Blob id=Blob.parse("01".repeat(22)+"0000");
		try (var session=session()) {
			session.signIn(DID.forKey(alice.getAccountKey()),alice);
			session.joinRoom(id);
			assertEquals(id,last(session.rooms(),SocialSession.ID));
			assertNull(last(session.rooms(),SocialSession.NAME));
			assertThrows(IllegalStateException.class,() -> session.postInRoom(id,"hello",null));
		}
	}

	/** The node outlives a session, but must not go on holding the key of someone who left. */
	@Test void closingASessionSignsOutOfTheNode() throws Exception {
		var node=nodes.node();
		AString did=DID.forKey(alice.getAccountKey());
		var first=session(node);
		var second=new SocialSession(node,first.addressBook());
		first.signIn(DID.forKey(alice.getAccountKey()),alice);
		second.signIn(DID.forKey(alice.getAccountKey()),alice);
		node.social().user(did).profile().setName("Alice");
		first.close();
		assertThrows(RuntimeException.class,() -> node.social().user(did).profile().setName("Mallory"));
		assertEquals(Strings.create("Alice"),second.me().get(SocialSession.NAME));
		second.postToFeed("Still here",null);
		second.signIn(DID.forKey(bob.getAccountKey()),bob);
		assertThrows(RuntimeException.class,() -> node.social().user(did).profile().setName("Mallory"));
		assertNotNull(node.social().user(did).profile().name(),"The node still carries what they published");
		second.close();
		assertTrue(node.isRunning());
	}
}
