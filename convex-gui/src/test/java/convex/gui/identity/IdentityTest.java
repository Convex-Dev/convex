package convex.gui.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.EventQueue;

import javax.swing.CellRendererPane;
import javax.swing.JList;
import javax.swing.JPanel;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDDocuments;
import convex.auth.did.DIDKeyAuthorizer;
import convex.auth.did.DIDResolution;
import convex.auth.did.DIDResolver;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.util.Multikey;
import convex.core.crypto.wallet.AWalletEntry;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.gui.components.account.KeyPairCombo;
import convex.gui.identity.Identity.Status;
import convex.gui.identity.IdentityChip.Form;
import convex.gui.keys.KeyRing;

/**
 * Tests for identities and the chip that shows them. These need no display.
 */
public class IdentityTest {

	private static final AString WEB_DID=Strings.create("did:web:example.com");

	/** A resolution of a DID whose document accepts the given keys for authentication */
	private static DIDResolution resolved(AString did, AccountKey... keys) {
		AVector<ACell> methods=Vectors.empty();
		AVector<ACell> authentication=Vectors.empty();
		for (AccountKey key: keys) {
			AString encoded=Multikey.encodePublicKey(key);
			AString id=did.append("#").append(encoded);
			methods=methods.conj(Maps.of(
				DIDDocuments.ID,id,
				DIDDocuments.TYPE,Strings.create("Multikey"),
				DIDDocuments.CONTROLLER,did,
				DIDDocuments.PUBLIC_KEY_MULTIBASE,encoded));
			authentication=authentication.conj(id);
		}
		return DIDResolution.of(Maps.of(
			DIDDocuments.ID,did,
			DIDDocuments.VERIFICATION_METHOD,methods,
			DIDDocuments.AUTHENTICATION,authentication),null);
	}

	@Test
	public void testKeyIsAnIdentity() {
		AKeyPair kp=AKeyPair.generate();
		AccountKey key=kp.getAccountKey();
		Identity identity=Identity.forKey(key);

		assertEquals(DID.forKey(key), identity.did());
		assertEquals("key", identity.method());
		assertEquals(Vectors.of(key), identity.keys());
		assertEquals(key, identity.identiconData());
		assertNull(identity.problem());

		// What the user can do follows the key ring
		KeyRing keyRing=KeyRing.get();
		assertEquals(Status.WATCH_ONLY, identity.status(keyRing));
		assertNull(identity.signer(keyRing));

		HotWalletEntry we=HotWalletEntry.create(kp, "test");
		assertTrue(keyRing.add(we));
		try {
			assertEquals(Status.CAN_SIGN, identity.status(keyRing));
			assertSame(we, identity.signer(keyRing));

			we.lock("secret".toCharArray());
			assertEquals(Status.LOCKED, identity.status(keyRing));
			assertSame(we, identity.signer(keyRing));
		} finally {
			keyRing.remove(we);
		}
	}

	@Test
	public void testOtherMethodSignsWithItsDocumentKeys() {
		AKeyPair kp=AKeyPair.generate();
		AccountKey other=AKeyPair.generate().getAccountKey();
		Identity identity=new Identity(WEB_DID, resolved(WEB_DID, other, kp.getAccountKey()));

		assertEquals("web", identity.method());
		assertEquals(Vectors.of(other, kp.getAccountKey()), identity.keys());
		// Drawn from the DID, so the picture outlives a change of keys
		assertEquals(Identity.of(WEB_DID).identiconData(), identity.identiconData());
		assertNotEquals(other, identity.identiconData());

		KeyRing keyRing=KeyRing.get();
		assertEquals(Status.WATCH_ONLY, identity.status(keyRing));

		HotWalletEntry we=HotWalletEntry.create(kp, "test");
		assertTrue(keyRing.add(we));
		try {
			assertEquals(Status.CAN_SIGN, identity.status(keyRing));
			assertSame(we, identity.signer(keyRing));
		} finally {
			keyRing.remove(we);
		}
	}

	/** A key signs for the identities it hosts, which need no resolution */
	@Test
	public void testHostedIdentitySignsWithItsKey() {
		AKeyPair kp=AKeyPair.generate();
		Identity root=Identity.forKey(kp.getAccountKey());
		Identity hosted=Identity.of(root.did().append(":g:scout"));
		Identity other=Identity.of(root.did().append(":g:rover"));

		assertTrue(hosted.isBindingKnown());
		assertTrue(hosted.keys().isEmpty());
		// Each hosted identity has a picture of its own
		assertNotEquals(root.identiconData(), hosted.identiconData());
		assertNotEquals(other.identiconData(), hosted.identiconData());

		KeyRing keyRing=KeyRing.get();
		assertEquals(Status.WATCH_ONLY, hosted.status(keyRing));

		HotWalletEntry we=HotWalletEntry.create(kp, "test");
		assertTrue(keyRing.add(we));
		try {
			assertEquals(Status.CAN_SIGN, hosted.status(keyRing));
			assertSame(we, hosted.signer(keyRing));

			// A context that takes only direct keys refuses the hosted identity
			assertNull(hosted.signer(keyRing, DIDKeyAuthorizer.STRICT));
			assertEquals(Status.WATCH_ONLY, hosted.status(keyRing, DIDKeyAuthorizer.STRICT));
			assertSame(we, root.signer(keyRing, DIDKeyAuthorizer.STRICT));
		} finally {
			keyRing.remove(we);
		}
	}

	/** A context's binding can accept a key for an identity the desktop has not resolved */
	@Test
	public void testContextBinding() {
		AKeyPair kp=AKeyPair.generate();
		Identity identity=Identity.of(WEB_DID);
		DIDKeyAuthorizer context=(did,key)->WEB_DID.equals(did)&&kp.getAccountKey().equals(key);

		KeyRing keyRing=KeyRing.get();
		HotWalletEntry we=HotWalletEntry.create(kp, "test");
		assertTrue(keyRing.add(we));
		try {
			assertEquals(Status.UNRESOLVED, identity.status(keyRing));
			assertEquals(Status.CAN_SIGN, identity.status(keyRing, context));
			assertSame(we, identity.signer(keyRing, context));
		} finally {
			keyRing.remove(we);
		}
	}

	@Test
	public void testUnresolvedAndDeactivated() {
		KeyRing keyRing=KeyRing.get();

		Identity unresolved=Identity.of(WEB_DID);
		assertEquals(Status.UNRESOLVED, unresolved.status(keyRing));
		assertTrue(unresolved.keys().isEmpty());
		assertNull(unresolved.problem());
		assertFalse(unresolved.isBindingKnown());

		Identity failed=new Identity(WEB_DID, DIDResolution.error(DIDResolution.NOT_FOUND, "No document"));
		assertEquals(Status.UNRESOLVED, failed.status(keyRing));
		assertTrue(failed.keys().isEmpty());
		assertNotNull(failed.problem());

		Identity deactivated=new Identity(WEB_DID, DIDResolution.deactivated(null));
		assertEquals(Status.DEACTIVATED, deactivated.status(keyRing));
		assertTrue(deactivated.keys().isEmpty());
	}

	@Test
	public void testResolve() throws Exception {
		AccountKey key=AKeyPair.generate().getAccountKey();
		Identity unresolved=Identity.of(DID.forKey(key));
		assertTrue(unresolved.keys().isEmpty());

		Identity resolved=unresolved.resolve(DIDResolver.KEY).get();
		assertEquals(unresolved.did(), resolved.did());
		assertEquals(Vectors.of(key), resolved.keys());
	}

	@Test
	public void testParse() {
		assertEquals(Identity.of(WEB_DID), Identity.parse("  did:web:example.com\n"));
		// An equivalent spelling is the same identity
		assertEquals(Identity.of(WEB_DID), Identity.parse("did:web:example%2Ecom"));

		assertNull(Identity.parse(null));
		assertNull(Identity.parse(""));
		assertNull(Identity.parse("example.com"));
		assertNull(Identity.parse("did:web:"));
		assertNull(Identity.parse("did:WEB:example.com"));
		// DID URLs are not identities
		assertNull(Identity.parse("did:web:example.com/path"));
		assertNull(Identity.parse("did:web:example.com?query"));
		assertNull(Identity.parse("did:web:example.com#key-1"));

		assertThrows(IllegalArgumentException.class, ()->Identity.of(Strings.create("did:web:example.com#key-1")));
		assertThrows(IllegalArgumentException.class, ()->Identity.of(null));
	}

	@Test
	public void testChip() {
		KeyRing keyRing=KeyRing.get();
		IdentityChip chip=new IdentityChip(keyRing, Form.FULL);
		assertNull(chip.getIdentity());
		assertNull(chip.getStatus());
		assertTrue(chip.showsStatus());

		AccountKey key=AKeyPair.generate().getAccountKey();
		Identity keyIdentity=Identity.forKey(key);
		chip.setIdentity(keyIdentity);
		assertSame(keyIdentity, chip.getIdentity());
		assertEquals(Status.WATCH_ONLY, chip.getStatus());
		// A key with no name keeps the label it has elsewhere in the GUI
		assertNull(chip.getNameText());
		assertTrue(chip.getIdentifierText().startsWith("0x"+key.toChecksumHex().substring(0,16)));
		assertTrue(chip.getToolTipText().contains(keyIdentity.did().toString()));

		chip.setIdentity(Identity.of(WEB_DID));
		assertEquals(WEB_DID.toString(), chip.getIdentifierText());
		assertEquals(Status.UNRESOLVED, chip.getStatus());

		chip.showNone("none");
		assertNull(chip.getIdentity());
		assertNull(chip.getStatus());
		assertNull(chip.getNameText());
		assertEquals("none", chip.getIdentifierText());

		assertFalse(new IdentityChip(keyRing, Form.COMPACT).showsStatus());
	}

	/** Whose name a chip shows, and that another party's name never stands alone */
	@Test
	public void testChipNames() {
		IdentityChip chip=new IdentityChip(KeyRing.get(), Form.COMPACT);
		Identity identity=Identity.forKey(AKeyPair.generate().getAccountKey());
		String identifier=Names.shortIdentifier(identity.did());

		// The user's own name is shown as given
		chip.setIdentity(identity, Names.of("Alice from the library", "Alice"));
		assertEquals("Alice from the library", chip.getNameText());
		assertFalse(chip.isNameClaimed());
		assertNull(chip.getIdentifierText());

		// A claimed name is set apart, and always beside the identifier
		chip.setIdentity(identity, Names.of(null, "Alice"));
		assertEquals("Alice", chip.getNameText());
		assertTrue(chip.isNameClaimed());
		assertEquals(identifier, chip.getIdentifierText());

		chip.setIdentity(identity, Names.NONE);
		assertNull(chip.getNameText());
		assertEquals(identifier, chip.getIdentifierText());
	}

	@Test
	public void testNamesAreCleaned() {
		assertSame(Names.NONE, Names.of(null, null));
		assertSame(Names.NONE, Names.of("  ", "\u200B\u202E"));
		assertEquals("Alice", Names.clean(Strings.create(" Alice\n")));

		// Characters that reorder or hide text cannot survive in a name
		String disguised=Names.clean("Al\u202Eeci\u200B");
		assertTrue(disguised.chars().noneMatch(c->Character.getType(c)==Character.FORMAT));

		// A long name is cut, so the identifier beside it stays in view
		String cut=Names.clean("x".repeat(200));
		assertEquals(Names.MAX_NAME, cut.codePointCount(0, cut.length()));
	}

	@Test
	public void testShortIdentifier() {
		AccountKey key=AKeyPair.generate().getAccountKey();
		AString did=DID.forKey(key);
		String hex=key.toChecksumHex();

		assertTrue(Names.shortIdentifier(did).startsWith("0x"+hex.substring(0,16)));

		// A hosted identity shows the key that hosts it and the whole hosted part
		String hosted=Names.shortIdentifier(did.append(":g:scout"));
		assertTrue(hosted.startsWith("0x"+hex.substring(0,8)));
		assertTrue(hosted.endsWith(":g:scout"));
		assertNotEquals(hosted, Names.shortIdentifier(did.append(":g:rover")));

		// A short DID is shown whole, a long one keeps both ends
		assertEquals(WEB_DID.toString(), Names.shortIdentifier(WEB_DID));
		String longDID="did:web:a-long-host-name.example.com:users:alice";
		String label=Names.shortIdentifier(Strings.create(longDID));
		assertTrue(label.length()<longDID.length());
		assertTrue(label.startsWith("did:web:a-long"));
		assertTrue(label.endsWith("alice"));
	}

	/** The key pair combo shows each key as its identity */
	@Test
	public void testKeyPairComboShowsIdentities() {
		AKeyPair kp=AKeyPair.generate();
		AWalletEntry we=HotWalletEntry.create(kp, "test");
		try (KeyPairCombo combo=KeyPairCombo.create(kp)) {
			JList<AWalletEntry> list=new JList<>();

			IdentityChip chip=(IdentityChip)combo.getRenderer().getListCellRendererComponent(list, we, 0, false, false);
			assertEquals(DID.forKey(kp.getAccountKey()), chip.getIdentity().did());

			chip=(IdentityChip)combo.getRenderer().getListCellRendererComponent(list, null, 1, true, false);
			assertNull(chip.getIdentity());
		}
	}

	/** A chip in a window says what the user can do now, without its view setting it again. */
	@Test
	public void testChipFollowsKeyRing() throws Exception {
		KeyRing ring=KeyRing.get();
		HotWalletEntry entry=HotWalletEntry.create(AKeyPair.generate(), "test");
		IdentityChip chip=new IdentityChip(ring, Form.FULL);
		JPanel window=new JPanel();
		window.add(chip);
		EventQueue.invokeAndWait(()->{
			chip.setIdentity(Identity.forKey(entry.getPublicKey()), Names.of("Work", null));
			window.addNotify();
		});
		try {
			assertEquals(Status.WATCH_ONLY, statusNow(chip));
			ring.add(entry);
			assertEquals(Status.CAN_SIGN, statusNow(chip));
			ring.lock(entry, "secret".toCharArray());
			assertEquals(Status.LOCKED, statusNow(chip));
			assertEquals("Work", chip.getNameText());

			// Not while out of the window, and up to date on its return
			EventQueue.invokeAndWait(window::removeNotify);
			ring.unlock(entry, "secret".toCharArray());
			assertEquals(Status.LOCKED, statusNow(chip));
			EventQueue.invokeAndWait(window::addNotify);
			assertEquals(Status.CAN_SIGN, statusNow(chip));

			// A renderer is set for each cell instead
			EventQueue.invokeAndWait(()->{
				CellRendererPane pane=new CellRendererPane();
				pane.add(chip);
				pane.addNotify();
			});
			ring.remove(entry);
			assertEquals(Status.CAN_SIGN, statusNow(chip));
		} finally {
			ring.remove(entry);
		}
	}

	/** Status shown once every key ring change so far has reached the EDT */
	private static Status statusNow(IdentityChip chip) throws Exception {
		Status[] status=new Status[1];
		EventQueue.invokeAndWait(()->status[0]=chip.getStatus());
		return status[0];
	}
}
