package convex.gui.keys;

import java.util.function.Consumer;

import javax.swing.JComponent;

import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.AWalletEntry;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.gui.components.ActionButton;
import convex.gui.components.Toast;

/**
 * The action that makes a key for a user who needs one to act: it adds the key to
 * the key ring and offers to save it. The same wherever the user can act.
 */
public final class NewKey {
	private NewKey() {}

	/**
	 * Creates a button that makes a key
	 * @param source Description of the source, recorded on the key ring entry
	 * @param made Told of the new entry on the EDT, once the user has saved it or not
	 * @return Button to show beside a choice of identities
	 */
	public static ActionButton button(String source, Consumer<AWalletEntry> made) {
		return ActionButton.build("New Key", 0xe145, e->{
			JComponent parent=(JComponent)e.getSource();
			AWalletEntry entry=HotWalletEntry.create(AKeyPair.generate(), source);
			KeyRing.get().add(entry);
			if (!KeyRingPanel.saveKey(parent, entry)) {
				Toast.display(parent, "This key is not saved: you lose it, and its identity, when Convex Desktop closes", Toast.FAIL);
			}
			made.accept(entry);
		}, "Create a new identity and save its key");
	}
}
