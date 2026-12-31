package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.AString;
import convex.core.data.Keyword;
import convex.core.data.Strings;
import convex.lattice.MergeConflictException;

class SocialForkSyncTest {
	private final AKeyPair key=AKeyPair.createSeeded(298);
	private final AString owner=DID.forKey(key.getAccountKey());
	private final AString agent=owner.append(":g:scout");
	private final Social social=Social.create(key);
	private final SocialUser user=social.user(owner);

	@Test void independentOwnersAndSectionsSurvivePublication() {
		var fork=social.fork();
		var batch=fork.user(owner).fork();
		batch.profile().setName("Alice");
		var id=batch.feed().post("news");
		fork.user(owner).follows().follow(agent);
		batch.sync();
		assertFalse(user.exists());
		social.user(agent).profile().setName("Scout");
		fork.sync();
		assertEquals(Strings.create("Alice"),user.profile().name());
		assertEquals(Strings.create("Scout"),social.user(agent).profile().name());
		assertNotNull(user.feed().getPost(id));
		assertEquals(Set.of(agent),user.follows().getActive());
	}

	@Test void unsignedDraftsCombineDisjointEditsBeforeSigning() {
		user.follows().follow(owner);
		var follows=user.follows().fork();
		follows.follow(agent);
		user.follows().unfollow(owner);
		follows.sync();
		assertEquals(Set.of(agent),user.follows().getActive());
		user.profile().setName("Before");
		var profile=user.profile().fork();
		profile.put(Keyword.intern("bio"),Strings.create("Hello"));
		user.profile().setName("After");
		profile.sync();
		assertEquals(Strings.create("After"),user.profile().name());
		assertEquals(Strings.create("Hello"),user.profile().get(Keyword.intern("bio")));
	}

	@Test void divergentFieldEditsConflictWithoutPublishing() {
		user.profile().setName("Before");
		var profile=user.profile().fork();
		profile.setName("Draft");
		user.profile().setName("After");
		assertThrows(MergeConflictException.class,profile::sync);
		assertEquals(Strings.create("After"),user.profile().name());
	}
}
