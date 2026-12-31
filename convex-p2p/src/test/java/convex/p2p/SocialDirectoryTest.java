package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.store.MemoryStore;
import convex.node.NodeConfig;
import convex.social.Social;

class SocialDirectoryTest {
	@Test void changesOnlySelectedAssociation() {
		var alice=AKeyPair.generate();
		var profile=Social.create(alice).user(alice.getAccountKey()).profile();
		var a=AKeyPair.generate().getAccountKey();
		var b=AKeyPair.generate().getAccountKey();
		assertFalse(SocialDirectory.isListed(profile,a));
		SocialDirectory.setListed(profile,a,false);
		assertFalse(profile.exists());
		SocialDirectory.setListed(profile,a,true);
		assertTrue(SocialDirectory.isListed(profile,a));
		assertNull(profile.name());
		profile.setName("Alice");
		SocialDirectory.setListed(profile,b,true);
		SocialDirectory.setListed(profile,a,false);
		assertTrue(SocialDirectory.isListed(profile,b));
		assertFalse(SocialDirectory.isListed(profile,a));
		assertEquals(Strings.create("Alice"),profile.name());
		var original=Maps.of(Keywords.NAME,"Alice");
		var metadata=SocialDirectory.metadata(Maps.of(Keywords.NAME,"Alice"),List.of(DID.forKey(a)));
		assertEquals(original,SocialDirectory.metadata(metadata,List.of()));
		assertThrows(IllegalArgumentException.class,() -> SocialDirectory.metadata(null,List.of(Strings.create("unknown"))));
		var tooMany=IntStream.rangeClosed(0,SocialDirectory.MAX_MEMBERS).mapToObj(i -> Strings.create(DID.forKey(a)+":u:"+i)).toList();
		assertThrows(IllegalArgumentException.class,() -> SocialDirectory.metadata(null,tooMany));
	}

	@Test void bothDirectionsReadConsentingSubjectsWithoutFollowingOrCopyingFeeds() throws Exception {
		var a=AKeyPair.generate();
		var b=AKeyPair.generate();
		var alice=DID.forKey(a.getAccountKey());
		var bob=DID.forKey(b.getAccountKey());
		var scout=Strings.create(bob+":u:b:g:scout");
		var hidden=Strings.create(bob+":u:b");
		try (var first=P2PService.open(new MemoryStore(),NodeConfig.localNetwork(),a);
				var second=P2PService.open(new MemoryStore(),NodeConfig.localNetwork(),b);
				var forward=SocialDirectory.open(first.node());
				var reverse=SocialDirectory.open(second.node())) {
			var left=first.node();
			var right=second.node();
			left.social(a).user(alice).profile().setName("Alice");
			var local=right.social(b).user(bob);
			local.profile().setName("Bob");
			local.follows().follow(hidden);
			right.social(hidden,b).user(hidden).profile().setName("Hidden");
			var agent=right.social(scout,b).user(scout);
			agent.profile().setName("Scout");
			agent.feed().post("Public news");
			agent.follows().follow(alice);
			SocialDirectory.setListed(agent.profile(),b.getAccountKey(),true);
			publish(left,"Left",List.of(),1);
			publish(right,"Right",List.of(scout,hidden),1);
			left.connect(b.getAccountKey(),right.getHostAddress()).get(10,TimeUnit.SECONDS);
			await(() -> forward.lookup(b.getAccountKey())!=null && !forward.lookup(b.getAccountKey()).members().isEmpty());
			var listing=forward.lookup(b.getAccountKey());
			assertEquals(Strings.create("Right"),listing.identity().name());
			assertEquals(new SocialDirectory.Entry(bob,Strings.create("Bob"),Set.of(hidden)),listing.node());
			assertEquals(List.of(new SocialDirectory.Entry(scout,Strings.create("Scout"),Set.of(alice))),listing.members());
			assertNull(left.social().user(scout).profile().name());
			assertEquals(0,left.social().user(scout).feed().count());
			assertNull(left.social().user(alice).follows().getActive());
			await(() -> reverse.lookup(a.getAccountKey())!=null && Strings.create("Alice").equals(reverse.lookup(a.getAccountKey()).node().name()));
			assertEquals(Strings.create("Left"),reverse.lookup(a.getAccountKey()).identity().name());
			publish(right,"Changed",List.of(),2);
			await(() -> Strings.create("Changed").equals(forward.lookup(b.getAccountKey()).identity().name()));
			assertTrue(forward.lookup(b.getAccountKey()).members().isEmpty());
		}
	}

	private static void publish(P2PNode node,String name,List<AString> members,long time) {
		var user=node.p2p();
		user.setIdentity(P2PLattice.createIdentity(Strings.create(name),Vectors.of(node.getNodeKey()),
			SocialDirectory.metadata(null,members),time));
		user.sync();
		node.getNodeServer().getHost().sync();
	}

	private static void await(BooleanSupplier ready) throws InterruptedException {
		long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
		while (!ready.getAsBoolean()) {
			if (System.nanoTime()>=deadline) fail("Timed out waiting for the peer's directory");
			Thread.sleep(20);
		}
	}
}
