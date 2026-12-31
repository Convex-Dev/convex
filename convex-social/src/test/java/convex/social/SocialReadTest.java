package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.ReadOnlyCursorException;

class SocialReadTest {
	@Test void absentReadsAndNoOpRemovalsDoNotPublish() {
		var key=AKeyPair.createSeeded(54);
		var social=Social.create(key);
		var user=social.user(key.getAccountKey());
		assertNull(user.follows().getActive());
		assertNull(user.profile().name());
		assertEquals(0,user.feed().count());
		user.follows().unfollow(key.getAccountKey());
		assertEquals(Maps.empty(),social.value());
	}

	@Test void snapshotsStayStableAndRelaysCannotEditSelections() {
		var key=AKeyPair.createSeeded(55);
		var social=Social.create(key);
		var did=DID.forKey(key.getAccountKey());
		social.user(did).profile().setName("A");
		var snapshot=social.snapshot();
		social.user(did).profile().setName("B");
		assertEquals(Strings.create("A"),snapshot.user(did).profile().name());
		var replica=Social.create(null,() -> CVMLong.ZERO);
		replica.merge(social.value());
		var user=replica.user(did);
		assertThrows(ReadOnlyCursorException.class,() -> user.profile().setName("C"));
		assertThrows(ReadOnlyCursorException.class,() -> user.follows().follow(did));
		assertThrows(ReadOnlyCursorException.class,() -> user.feed().events().clear());
		assertEquals(social.value(),replica.value());
	}
}
