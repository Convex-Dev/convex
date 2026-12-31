package convex.gui.identity;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.EventQueue;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

import javax.swing.JComboBox;
import javax.swing.JList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.gui.identity.Identity.Status;
import convex.gui.keys.KeyRing;
import convex.gui.node.TestNodes;
import convex.gui.node.UserAddressBook;
import convex.gui.utils.UpdateSignal;

/** Whom the picker offers, and that only the user's choice is reported as one. */
class IdentityPickerTest {
	private final KeyRing keyRing=KeyRing.get();
	private final HotWalletEntry alice=HotWalletEntry.create(AKeyPair.generate(),"test");
	private final AString aliceDID=DID.forKey(alice.getPublicKey());
	private final AString scout=aliceDID.append(":g:scout");
	private final AString stranger=DID.forKey(AKeyPair.generate().getAccountKey());
	private final UserAddressBook addressBook=TestNodes.addressBook();
	/** What identities claim to be called, in the context picked for */
	private final Map<AString,AString> claimed=new HashMap<>();
	private final UpdateSignal claimsChanged=new UpdateSignal();
	private final ClaimedNames claims=new ClaimedNames(claimed::get,claimsChanged);

	@BeforeEach void addKey() { keyRing.add(alice); }
	@AfterEach void removeKey() { keyRing.remove(alice); }

	private static <T> T edt(Callable<T> work) throws Exception {
		var task=new FutureTask<>(work);
		EventQueue.invokeLater(task);
		return task.get();
	}

	/** The DIDs offered in a context, with the user's names for them */
	private AVector<AVector<ACell>> identities(DIDKeyAuthorizer binding) {
		return IdentityPicker.identities(keyRing,addressBook,binding,claims);
	}

	private static AVector<ACell> row(AString did,String name) {
		return row(did,name,null);
	}

	private static AVector<ACell> row(AString did,String name,String claimed) {
		return Vectors.of(did,name==null?null:Strings.create(name),claimed==null?null:Strings.create(claimed),CVMBool.FALSE);
	}

	@Test void offersTheUsersKeysAndTheIdentitiesTheyAreAcceptedFor() {
		assertTrue(identities(DIDKeyAuthorizer.CONVEX).contains(row(aliceDID,null)));

		addressBook.setName(scout,"Scout");
		addressBook.setName(stranger,"Someone else");
		addressBook.setName(aliceDID,"Me");
		var offered=identities(DIDKeyAuthorizer.CONVEX);
		assertTrue(offered.contains(row(aliceDID,"Me")));
		assertTrue(offered.contains(row(scout,"Scout")));
		assertFalse(offered.contains(row(stranger,"Someone else")),"a contact, not one of the user's identities");
		assertEquals(offered.count(),offered.stream().map(r -> r.get(0)).distinct().count(),"each once");

		// Locking a key changes the row, so that the picker paints it again
		alice.lock("secret".toCharArray());
		assertTrue(identities(DIDKeyAuthorizer.CONVEX).contains(row(scout,"Scout").assoc(3,CVMBool.TRUE)));
		assertTrue(alice.tryUnlock("secret".toCharArray()));

		// As the context would answer
		assertFalse(identities(DIDKeyAuthorizer.STRICT).contains(row(scout,"Scout")));
		assertTrue(identities(DIDKeyAuthorizer.STRICT).contains(row(aliceDID,"Me")));

		// Nothing recorded that they were the user's
		keyRing.remove(alice);
		offered=identities(DIDKeyAuthorizer.CONVEX);
		assertFalse(offered.contains(row(aliceDID,"Me")));
		assertFalse(offered.contains(row(scout,"Scout")));
	}

	/** Who is acting reads the same as anywhere else the context shows them. */
	@Test void showsTheNamesTheUserAndTheContextKnow() throws Exception {
		claimed.put(aliceDID,Strings.create("Alice"));
		assertTrue(identities(DIDKeyAuthorizer.CONVEX).contains(row(aliceDID,null,"Alice")));
		edt(() -> {
			var picker=new IdentityPicker(keyRing,addressBook,DIDKeyAuthorizer.CONVEX,claims,identity -> {});
			@SuppressWarnings("unchecked")
			var combo=(JComboBox<AVector<ACell>>)picker.getComponent(0);
			picker.render(identities(DIDKeyAuthorizer.CONVEX));
			picker.select(aliceDID);
			var chip=(IdentityChip)combo.getRenderer().getListCellRendererComponent(
				new JList<>(),(AVector<ACell>)combo.getSelectedItem(),-1,false,false);
			assertEquals("Alice",chip.getNameText());
			assertTrue(chip.isNameClaimed());

			// Still named once the key has gone, while the owner goes on acting as them
			keyRing.remove(alice);
			picker.render(identities(DIDKeyAuthorizer.CONVEX));
			assertEquals(row(aliceDID,null,"Alice"),combo.getSelectedItem());
			picker.close();
			return null;
		});
	}

	@Test void reportsWhatTheUserChoosesAndNothingElse() throws Exception {
		addressBook.setName(scout,"Scout");
		List<AString> chosen=new ArrayList<>();
		edt(() -> {
			var picker=new IdentityPicker(keyRing,addressBook,DIDKeyAuthorizer.CONVEX,claims,
				identity -> chosen.add(identity==null?null:identity.did()));
			@SuppressWarnings("unchecked")
			var combo=(JComboBox<AVector<ACell>>)picker.getComponent(0);
			picker.render(identities(DIDKeyAuthorizer.CONVEX));
			assertNull(picker.getSelected());
			assertEquals(List.of(),chosen);

			combo.setSelectedItem(row(scout,"Scout"));
			assertEquals(List.of(scout),chosen);
			assertEquals(scout,picker.getSelected());

			// A new name shows, and neither it nor losing the key is a choice
			addressBook.setName(scout,"Agent");
			picker.render(identities(DIDKeyAuthorizer.CONVEX));
			assertEquals(row(scout,"Agent"),combo.getSelectedItem());
			keyRing.remove(alice);
			picker.render(identities(DIDKeyAuthorizer.CONVEX));
			assertEquals(scout,picker.getSelected());
			assertEquals(List.of(scout),chosen);

			picker.select(aliceDID);
			assertEquals(aliceDID,picker.getSelected());
			assertEquals(List.of(scout),chosen,"the owner's selection is not the user's choice");
			combo.setSelectedIndex(combo.getItemCount()-1);
			assertNull(picker.getSelected());
			assertEquals(2,chosen.size());
			assertNull(chosen.get(1));
			picker.close();
			return null;
		});
	}

	/** A key locked or unlocked after the list was made shows as it is now. */
	@Test void showsEachAsAFullChipWithItsCurrentStatus() throws Exception {
		edt(() -> {
			var picker=new IdentityPicker(keyRing,addressBook,DIDKeyAuthorizer.CONVEX,claims,identity -> {});
			@SuppressWarnings("unchecked")
			var combo=(JComboBox<AVector<ACell>>)picker.getComponent(0);
			var list=new JList<AVector<ACell>>();
			Callable<IdentityChip> render=() -> (IdentityChip)combo.getRenderer()
				.getListCellRendererComponent(list,row(scout,"Scout"),0,false,false);
			assertTrue(render.call().showsStatus());
			assertEquals("Scout",render.call().getNameText());
			assertEquals(Status.CAN_SIGN,render.call().getStatus());
			alice.lock("secret".toCharArray());
			assertEquals(Status.LOCKED,render.call().getStatus());
			picker.close();
			return null;
		});
	}
}
