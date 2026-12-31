package convex.gui.social;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Keyword;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.store.MemoryStore;
import convex.node.NodeConfig;
import convex.p2p.P2PService;

/** What a person sees and does in a session, without a display. */
class SocialSessionTest {
	private final AKeyPair alice=AKeyPair.generate();
	private final AKeyPair bob=AKeyPair.generate();

	static SocialSession session() throws Exception {
		return new SocialSession(P2PService.open(new MemoryStore(),NodeConfig.localNetwork(),AKeyPair.generate()));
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

			a.signIn(alice);
			a.setName("Alice");
			Blob room=a.createRoom("Gardening");
			hub.joinRoom(room);
			a.postInRoom(room,"Which roses?",null);

			b.signIn(bob);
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

			session.signIn(alice);
			assertEquals(DID.forKey(alice.getAccountKey()),session.me().get(SocialSession.ID));
			session.postToFeed("hello",null);
			session.signIn(null);
			assertNull(session.me());
			assertThrows(IllegalStateException.class,() -> session.postToFeed("again",null));
		}
	}

	/** Such as an agent speaking with its owner's key. */
	@Test void hostedAuthorsHaveDistinctProfilesAndFeeds() throws Exception {
		try (var session=session()) {
			session.signIn(alice);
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

	@Test void aRoomNotYetReceivedIsListedButCannotTakePosts() throws Exception {
		Blob id=Blob.parse("01".repeat(22)+"0000");
		try (var session=session()) {
			session.signIn(alice);
			session.joinRoom(id);
			assertEquals(id,last(session.rooms(),SocialSession.ID));
			assertNull(last(session.rooms(),SocialSession.NAME));
			assertThrows(IllegalStateException.class,() -> session.postInRoom(id,"hello",null));
		}
	}

	/** The node keeps its key and rooms in its folder. (NEVER: Windows can hold a closed store's mapping until GC.) */
	@Test void aFolderKeepsTheNodeBetweenRuns(@TempDir(cleanup=CleanupMode.NEVER) File temp) throws Exception {
		File folder=new File(temp,"social");
		Blob room;
		ACell key;
		try (var session=SocialSession.open(folder)) {
			key=session.node().getNodeKey();
			assertNull(session.node().getHostAddress(),"Connects to others only, unless its settings say otherwise");
			session.signIn(alice);
			room=session.createRoom("Gardening");
			assertThrows(IOException.class,() -> SocialSession.open(folder));
		}
		try (var session=SocialSession.open(folder)) {
			assertEquals(key,session.node().getNodeKey());
			assertEquals(room,last(session.rooms(),SocialSession.ID));
			assertEquals(Strings.create("Gardening"),last(session.rooms(),SocialSession.NAME));
		}
	}
}
