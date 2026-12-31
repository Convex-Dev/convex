package convex.gui.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import javax.swing.JList;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDDocuments;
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

	@Test
	public void testUnresolvedAndDeactivated() {
		KeyRing keyRing=KeyRing.get();

		Identity unresolved=Identity.of(WEB_DID);
		assertEquals(Status.UNRESOLVED, unresolved.status(keyRing));
		assertTrue(unresolved.keys().isEmpty());
		assertNull(unresolved.problem());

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
		IdentityChip chip=new IdentityChip(keyRing);
		assertNull(chip.getIdentity());
		assertNull(chip.getStatus());

		AccountKey key=AKeyPair.generate().getAccountKey();
		Identity keyIdentity=Identity.forKey(key);
		chip.setIdentity(keyIdentity);
		assertSame(keyIdentity, chip.getIdentity());
		assertEquals(Status.WATCH_ONLY, chip.getStatus());
		// A key keeps the label it has elsewhere in the GUI
		assertTrue(chip.getLabelText().startsWith("0x"+key.toChecksumHex().substring(0,16)));
		assertTrue(chip.getToolTipText().contains(keyIdentity.did().toString()));

		// A short DID is shown whole, a long one keeps both ends
		chip.setIdentity(Identity.of(WEB_DID));
		assertEquals(WEB_DID.toString(), chip.getLabelText());
		assertEquals(Status.UNRESOLVED, chip.getStatus());

		String longDID="did:web:a-long-host-name.example.com:users:alice";
		String label=IdentityChip.shortLabel(Identity.of(Strings.create(longDID)));
		assertTrue(label.length()<longDID.length());
		assertTrue(label.startsWith("did:web:a-long"));
		assertTrue(label.endsWith("alice"));

		chip.showNone("none");
		assertNull(chip.getIdentity());
		assertNull(chip.getStatus());
		assertEquals("none", chip.getLabelText());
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
}
