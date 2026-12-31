package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;

class SocialLatticeTest {
	private final AKeyPair venue=AKeyPair.createSeeded(820);
	private final AString direct=DID.forKey(venue.getAccountKey());
	private final AString owner=direct.append(":u:alice");
	private final Social publisher=Social.create(venue);
	private final SocialUser user=publisher.user(owner);
	private final Social relay=Social.create(null,() -> CVMLong.ZERO);

	@Test void everyDeliveryDepthRequiresTheExactOwnerAndSection() {
		user.profile().setName("Alice");
		user.feed().post("Alice");
		user.follows().follow(direct);
		var other=owner.append(":g:scout");
		var state=user.value();
		for (var did:new AString[]{other,direct}) {
			relay.merge(Maps.of(did,state));
			relay.mergeAt(state,did);
			for (var kind:Declaration.KINDS) {
				var signed=state.get(kind.key);
				relay.mergeAt(signed,did,kind.key);
				relay.user(did).mergeAt(signed,kind.key);
			}
		}
		relay.mergeAt(user.feed().value(),owner,SocialLattice.KEY_PROFILE);
		relay.mergeAt(user.feed().events().value(),owner,SocialLattice.KEY_FEED,Keyword.intern("events"));
		assertTrue(relay.value().isEmpty());
		relay.mergeAt(user.feed().value(),owner,SocialLattice.KEY_FEED);
		assertSame(user.feed().value(),relay.user(owner).feed().value());
		assertNull(relay.user(owner).profile().name());
		relay.user(owner).mergeAt(state.get(SocialLattice.KEY_PROFILE),SocialLattice.KEY_PROFILE);
		assertEquals(Strings.create("Alice"),relay.user(owner).profile().name());
		relay.mergeAt(state,owner);
		assertEquals(publisher.value(),relay.value());
	}

	@Test void strictBindingAndCanonicalOwnerValidation() {
		user.feed().post("hosted");
		publisher.user(direct).feed().post("direct");
		var strict=Social.create(DIDKeyAuthorizer.STRICT,null,() -> CVMLong.ZERO);
		strict.merge(publisher.value());
		assertFalse(strict.user(owner).exists());
		assertEquals(1,strict.user(direct).feed().count());
		for (var did:new AString[]{direct.append(":"),direct.append("#id"),Strings.create("did:key:bad"),Strings.create("alice")}) {
			assertThrows(IllegalArgumentException.class,() -> publisher.user(did));
			assertNull(Social.SOCIAL_LATTICE.path(did));
		}
	}

	@Test void invalidSectionsCannotBlockValidSiblingsOrCreateGhostOwners() {
		user.feed().post("real");
		user.profile().setName("Alice");
		var attacker=AKeyPair.createSeeded(334);
		var feed=user.feed().value().getValue();
		var malformed=Index.<Keyword,ACell>of(SocialLattice.KEY_FEED,attacker.signData(feed),
			SocialLattice.KEY_FOLLOWING,venue.signData(Index.none()));
		relay.merge(Maps.of(owner,malformed,direct,venue.signData(user.value()),CVMLong.ONE,user.value()));
		assertTrue(relay.value().isEmpty());
		relay.mergeAt(malformed.assoc(SocialLattice.KEY_PROFILE,user.value().get(SocialLattice.KEY_PROFILE)),owner);
		assertEquals(1,relay.user(owner).value().count());
		assertFalse(relay.user(owner).feed().exists());
		assertEquals(Strings.create("Alice"),relay.user(owner).profile().name());
	}

	@Test void invalidNestedEventOrEdgeRejectsItsWholeDeclaration() {
		user.feed().post("hello");
		user.follows().follow(direct);
		var feed=user.feed().value().getValue();
		var following=(SignedData<?>)user.value().get(SocialLattice.KEY_FOLLOWING);
		var edges=(convex.core.data.AHashMap<?,?>)following.getValue();
		var badIndex=Index.of(convex.core.data.Blob.EMPTY,venue.signData(feed));
		relay.mergeAt(venue.signData(feed.assoc(Keyword.intern("events"),badIndex)),owner,SocialLattice.KEY_FEED);
		for (var bad:new ACell[]{Maps.of(owner,CVMLong.ONE),Maps.of(owner.append("#fragment"),Maps.empty()),Maps.of(owner,null)}) {
			relay.mergeAt(venue.signData(edges.assoc(SocialLattice.KEY_FOLLOWS,bad)),owner,SocialLattice.KEY_FOLLOWING);
		}
		relay.mergeAt(venue.signData(feed.assoc(SocialEvent.TS,CVMLong.create(-1))),owner,SocialLattice.KEY_FEED);
		relay.mergeAt(venue.signData(feed.dissoc(Keywords.OWNER)),owner,SocialLattice.KEY_FEED);
		assertTrue(relay.value().isEmpty());
	}
}
