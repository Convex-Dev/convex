package convex.gui.identity;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.EventQueue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.AString;
import convex.gui.keys.KeyRing;
import convex.gui.node.TestNodes;
import convex.gui.node.UserAddressBook;

/** What the identity field reads, by DID and as the hosted part of one of the user's keys. */
class IdentityFieldTest {
	private final KeyRing keyRing=KeyRing.get();
	private final HotWalletEntry alice=HotWalletEntry.create(AKeyPair.generate(),"test");
	private final AString aliceDID=DID.forKey(alice.getPublicKey());
	private final AString scout=aliceDID.append(":g:scout");
	private final UserAddressBook addressBook=TestNodes.addressBook();

	@BeforeEach void addKey() { keyRing.add(alice); }
	@AfterEach void removeKey() { keyRing.remove(alice); }

	private static AString read(IdentityField field,String text) {
		field.setText(text);
		return field.getIdentity()==null?null:field.getIdentity().did();
	}

	@Test void readsAWholeDID() throws Exception {
		EventQueue.invokeAndWait(() -> {
			var field=new IdentityField(keyRing,addressBook,DIDKeyAuthorizer.CONVEX);
			assertNull(field.getIdentity());
			assertEquals(aliceDID,read(field," "+aliceDID+" "));
			assertEquals(scout,read(field,scout.toString()));
			assertNull(read(field,"g:scout"));
			assertNull(read(field,aliceDID+"/path"),"a DID URL names a resource of an identity");
			assertNull(read(field,""));
		});
	}

	@Test void aHostedIdentityNeedsNoDID() throws Exception {
		EventQueue.invokeAndWait(() -> {
			try (var entry=new AddIdentity.Entry(keyRing,addressBook,DIDKeyAuthorizer.CONVEX)) {
				var field=entry.field;
				entry.host.setSelectedItem(alice);
				assertEquals(scout,read(field,"g:scout"));
				assertEquals(scout,read(field,":g:scout"),"as the chip shows it");
				for (String bad:new String[] {"",":","g::scout","g:","g:scout/path","g scout","did:web:example.com/x"}) {
					assertNull(read(field,bad),bad);
				}

				// The same text read as a DID once no key hosts it
				field.setText("g:scout");
				entry.host.setSelectedItem(null);
				assertNull(field.getIdentity());
			}
		});
	}
}
