package convex.gui.node;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.lattice.cursor.Root;
import convex.p2p.AddressBook;

/** The user's address book: always there, open while the desktop's node runs. */
class UserAddressBookTest {
	private static final AString ALICE=DID.forKey(AKeyPair.createSeeded(9301).getAccountKey());
	private static final AString HOSTED=ALICE.append(":g:scout");

	@Test void itIsEmptyAndClosedUntilTheNodeRuns() throws Exception {
		try (var app=new AppNode(TestNodes::service)) {
			var book=app.addressBook();
			var signals=new AtomicInteger();
			Runnable stop=book.changes().subscribe(signals::incrementAndGet);
			assertFalse(book.isOpen());
			assertNull(book.name(ALICE));
			assertEquals(Set.of(),book.identities());
			assertFalse(book.isSaved(ALICE));
			assertThrows(IllegalStateException.class,() -> book.setName(ALICE,"Alice"));
			assertThrows(IllegalStateException.class,() -> book.save(ALICE));
			assertThrows(IllegalStateException.class,() -> book.remove(ALICE));

			app.start().get(10,TimeUnit.SECONDS);
			assertTrue(book.isOpen());
			int opened=signals.get();
			assertTrue(opened>0,"a view opened earlier hears that names are available");
			book.setName(ALICE,"Alice");
			assertEquals(Strings.create("Alice"),book.name(ALICE));
			int named=signals.get();
			assertTrue(named>opened);
			stop.run();
			book.setName(ALICE,"Alice B");
			assertEquals(named,signals.get());
		}
	}

	@Test void savingNamingAndRemovingAreSeparate() {
		var book=TestNodes.addressBook();
		book.setName(ALICE," ");
		assertFalse(book.isSaved(ALICE),"clearing no name saves nothing");

		book.save(ALICE);
		assertTrue(book.isSaved(ALICE));
		assertNull(book.name(ALICE));
		assertFalse(book.isSaved(HOSTED));

		book.setName(ALICE,"Alice");
		book.save(ALICE);
		assertEquals(Strings.create("Alice"),book.name(ALICE),"saving again keeps what is recorded");
		book.setName(ALICE,"");
		assertNull(book.name(ALICE));
		assertTrue(book.isSaved(ALICE),"clearing the name does not remove the identity");

		book.setName(HOSTED,"Scout");
		assertTrue(book.isSaved(HOSTED),"naming saves");
		book.remove(HOSTED);
		assertFalse(book.isSaved(HOSTED));
		assertNull(book.name(HOSTED));
		assertEquals(Set.of(ALICE),book.identities());
	}

	@Test void aNameBelongsToOneIdentityAndClearingItKeepsOtherData() {
		var stored=AddressBook.bind(new Root<ACell>());
		var saves=new AtomicInteger();
		var book=new UserAddressBook();
		book.open(stored,saves::incrementAndGet);

		book.setName(ALICE,"  Alice ");
		assertEquals(Strings.create("Alice"),book.name(ALICE));
		assertNull(book.name(HOSTED),"an identity a key hosts does not take the key's name");
		book.setName(HOSTED,"Scout");
		assertEquals(Set.of(ALICE,HOSTED),book.identities());

		AString note=Strings.create("note");
		stored.update(HOSTED,data -> data.assoc(note,Strings.create("Met at the library")));
		book.setName(HOSTED," ");
		assertNull(book.name(HOSTED));
		assertEquals(Maps.of(note,Strings.create("Met at the library")),stored.get(HOSTED));
		assertEquals(3,saves.get());
	}
}
