package convex.gui.identity;

import java.awt.Component;
import java.awt.event.ActionEvent;

import javax.swing.JLabel;
import javax.swing.JPanel;

import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.wallet.AWalletEntry;
import convex.gui.components.ActionButton;
import convex.gui.components.account.KeyPairCombo;
import convex.gui.components.account.KeyPairCombo.KeyPairModel;
import convex.gui.keys.KeyRing;
import convex.gui.node.UserAddressBook;
import convex.gui.utils.Async;
import net.miginfocom.swing.MigLayout;

/**
 * The action that saves an identity in the user's address book: one that a key of
 * theirs hosts, or anyone's by its DID. Saving neither names nor follows it.
 */
public final class AddIdentity {
	private AddIdentity() {}

	/**
	 * Creates a button that asks for an identity and saves it
	 * @param keyRing Key ring holding the user's keys
	 * @param addressBook Address book that keeps the identity
	 * @param binding Binding of the context the identity is for
	 * @return Button to show beside a choice of identities
	 */
	public static ActionButton button(KeyRing keyRing, UserAddressBook addressBook, DIDKeyAuthorizer binding) {
		return ActionButton.build("Add identity...", 0xe7fe, e->ask(e, keyRing, addressBook, binding),
			"Save an identity that one of your keys hosts, or anyone's by its DID");
	}

	private static void ask(ActionEvent e, KeyRing keyRing, UserAddressBook addressBook, DIDKeyAuthorizer binding) {
		try (Entry entry=new Entry(keyRing, addressBook, binding)) {
			Identity identity=IdentityField.ask((Component)e.getSource(), "Add identity", entry, entry.field);
			if (identity==null) return;
			Async.whileBusy(e, Async.background(()->{
				addressBook.save(identity.did());
				return null;
			}));
		}
	}

	/** Reads an identity hosted by the key chosen, or a whole DID if none is */
	@SuppressWarnings("serial")
	static final class Entry extends JPanel implements AutoCloseable {
		final KeyPairCombo host;
		final IdentityField field;

		Entry(KeyRing keyRing, UserAddressBook addressBook, DIDKeyAuthorizer binding) {
			super(new MigLayout("insets 0, wrap 2", "[][grow, fill]"));
			host=new KeyPairCombo(new KeyPairModel(keyRing.listModel()));
			host.setNoneText("<none of my keys: enter its DID>");
			field=new IdentityField(keyRing, addressBook, binding);
			host.addItemListener(change->{
				AWalletEntry key=host.getWalletEntry();
				field.setHost((key==null)?null:key.getPublicKey());
			});
			add(new JLabel("Hosted by"));
			add(host);
			add(new JLabel("Identity"), "top");
			add(field);
		}

		/** Stops following the key ring */
		@Override public void close() {
			host.close();
		}
	}
}
