package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;

class ProfileTest {
	private final AKeyPair alice=AKeyPair.createSeeded(941);
	private final AtomicLong time=new AtomicLong(10);

	private Social author() {
		return Social.create((owner,value) -> alice.signData(value),() -> CVMLong.create(time.get()));
	}

	@Test void theNewestNameWinsInEitherMergeOrder() {
		var laptop=author();
		var phone=author();
		var key=alice.getAccountKey();
		assertNull(laptop.user(key).profile().name());
		assertEquals(Maps.empty(),laptop.value());
		laptop.user(key).profile().setName("Alice");
		time.set(20);
		phone.user(key).profile().setName("Alice B");
		var older=laptop.value();
		laptop.merge(phone.value());
		phone.merge(older);
		assertEquals(Strings.create("Alice B"),laptop.user(key).profile().name());
		assertEquals(Strings.create("Alice B"),phone.user(key).profile().name());
	}

	@Test void renamingKeepsOtherFieldsAndSiblingState() {
		var social=author();
		var bio=Keyword.intern("bio");
		var user=social.user(alice.getAccountKey());
		var post=user.feed().post("hello");
		user.profile().put(bio,Strings.create("Gardener"));
		user.profile().setName("Alice");
		assertEquals(Strings.create("Gardener"),user.profile().value().get(bio));
		var header=(convex.core.data.SignedData<?>)user.value().get(SocialLattice.KEY_PROFILE);
		assertEquals(CVMLong.create(11),convex.core.lang.RT.getIn(header.getValue(),SocialEvent.TS));
		assertNotNull(user.feed().getPost(post));
	}

	@Test void unusableNamesAreRefusedLocallyAndIgnoredWhenReceived() {
		var social=author();
		var user=social.user(alice.getAccountKey());
		String longest="n".repeat(Profile.MAX_NAME_BYTES);
		assertThrows(IllegalArgumentException.class,() -> user.profile().setName(" "));
		assertThrows(IllegalArgumentException.class,() -> user.profile().setName(longest+"n"));
		assertEquals(Maps.empty(),social.value());
		user.profile().setName(longest);
		assertEquals(Strings.create(longest),user.profile().name());
		for (ACell profile:new ACell[] {CVMLong.ONE,Maps.empty(),Maps.of(Keywords.NAME,CVMLong.ONE),
				Maps.of(Keywords.NAME,Strings.create(longest+"n"))}) {
			var remote=author();
			var header=((convex.core.data.SignedData<?>)user.value().get(SocialLattice.KEY_PROFILE)).getValue();
			var fields=convex.core.lang.RT.ensureHashMap(header);
			remote.mergeAt(alice.signData(fields.assoc(SocialLattice.KEY_PROFILE,profile)),
				DID.forKey(alice.getAccountKey()),SocialLattice.KEY_PROFILE);
			assertNull(remote.user(alice.getAccountKey()).profile().name());
		}
	}
}
