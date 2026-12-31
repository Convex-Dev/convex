package convex.gui.components.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.EventQueue;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import convex.api.ConvexDirect;
import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.cvm.Address;
import convex.core.cvm.Migrations;
import convex.core.cvm.ops.Constant;
import convex.core.cvm.transactions.Invoke;
import convex.core.init.Init;
import convex.gui.identity.Identity.Status;
import convex.gui.identity.IdentityChip;
import convex.gui.keys.KeyRing;
import convex.gui.utils.Async;
import convex.gui.utils.Toolkit;

/**
 * Tests for the account chooser. Needs no display.
 */
public class AccountChooserPanelTest {

	/** A sequence number set from the menu is the one the next transaction uses */
	@Test
	public void testSetNextSequence() throws Exception {
		Toolkit.init();
		AKeyPair key=AKeyPair.generate();
		try (ConvexDirect client=ConvexDirect.create(key,
				Migrations.applyAll(Init.createState(List.of(key.getAccountKey()))));
				AccountChooserPanel chooser=CompletableFuture.supplyAsync(()->new AccountChooserPanel(client), Async.EDT).get()) {
			assertTrue(chooser.setNextSequence("42"));
			assertEquals(42, nextSequence(client));

			// An invalid entry leaves the sequence as it was: preparing reserved 42, so 43 is next
			assertFalse(chooser.setNextSequence("forty-two"));
			assertEquals(43, nextSequence(client));
		}
	}

	/** The bar shows the key the account holds, whether or not the user holds it too */
	@Test
	public void testShowsTheAccountsKey() throws Exception {
		Toolkit.init();
		AKeyPair key=AKeyPair.generate();
		HotWalletEntry entry=HotWalletEntry.create(key, "test");
		try (ConvexDirect client=ConvexDirect.create(key,
				Migrations.applyAll(Init.createState(List.of(key.getAccountKey()))));
				AccountChooserPanel chooser=CompletableFuture.supplyAsync(()->new AccountChooserPanel(client), Async.EDT).get()) {
			Address user=client.getAddress();
			IdentityChip chip=chooser.accountKey;
			choose(chooser, user);
			assertEquals(DID.forKey(key.getAccountKey()), chip.getIdentity().did());
			assertEquals(Status.WATCH_ONLY, chip.getStatus());
			assertNull(client.getKeyPair(), "the bar offers no key, so nothing may be signed with the last one");

			KeyRing.get().add(entry);
			choose(chooser, user);
			assertEquals(Status.CAN_SIGN, chip.getStatus());
			assertEquals(key, client.getKeyPair());

			// An actor has no key
			choose(chooser, Init.REGISTRY_ADDRESS);
			assertNull(chip.getIdentity());
			assertEquals("<account has no key>", chip.getIdentifierText());
			choose(chooser, Address.create(1234567));
			assertNull(chip.getIdentity());
			assertTrue(chip.getIdentifierText().contains("NOBODY"));

			// Choosing a key by hand changes who signs, not whose key the account holds
			choose(chooser, user);
			assertEquals(key, client.getKeyPair());
			EventQueue.invokeAndWait(()->chooser.keyCombo.setSelectedItem(null));
			assertNull(client.getKeyPair());
			chooser.updateAccount();
			settle();
			assertEquals(DID.forKey(key.getAccountKey()), chip.getIdentity().did());
		} finally {
			KeyRing.get().remove(entry);
		}
	}

	private static void choose(AccountChooserPanel chooser, Address address) throws Exception {
		EventQueue.invokeAndWait(()->chooser.updateAddress(address));
		settle();
	}

	/** Lets results reach the EDT: a direct client has answered by the time a query returns */
	private static void settle() throws Exception {
		EventQueue.invokeAndWait(()->{});
	}

	/** Prepares a transaction, returning the sequence number the client gave it */
	private static long nextSequence(ConvexDirect client) throws Exception {
		return client.prepareTransaction(Invoke.create(client.getAddress(), 0, Constant.of(1))).getValue().getSequence();
	}
}
