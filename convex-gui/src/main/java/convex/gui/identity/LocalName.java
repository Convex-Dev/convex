package convex.gui.identity;

import java.awt.Component;
import java.awt.event.ActionEvent;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import javax.swing.JOptionPane;

import convex.core.data.AString;
import convex.gui.components.ActionButton;
import convex.gui.node.UserAddressBook;
import convex.gui.utils.Async;

/**
 * The action that names an identity for the user alone, or clears the name. The same
 * wherever an identity is shown.
 */
public final class LocalName {
	private LocalName() {}

	/**
	 * Creates a button that asks for the user's own name for an identity
	 * @param book Address book that keeps the name
	 * @param did Supplies the DID to name when the button is used, or null for none
	 * @return Button to show beside the identity
	 */
	public static ActionButton button(UserAddressBook book, Supplier<AString> did) {
		return ActionButton.build(0xe892, e->{
			AString subject=did.get();
			if (subject!=null) edit(e, book, subject);
		}, "Name... (a name only you see)");
	}

	private static void edit(ActionEvent e, UserAddressBook book, AString did) {
		Async.whileBusy(e, Async.background(()->book.name(did)).thenComposeAsync(current->{
			String name=ask((Component)e.getSource(), did, current);
			if (name==null) return CompletableFuture.completedFuture(null);
			return Async.background(()->{
				book.setName(did, name);
				return null;
			});
		}, Async.EDT));
	}

	/** Asks for a name, returning null if cancelled and blank text for no name */
	private static String ask(Component near, AString did, AString current) {
		String message="Your own name for "+Names.shortIdentifier(did)+", which only you see. Leave it empty for none:";
		return (String)JOptionPane.showInputDialog(near, message, "Name", JOptionPane.QUESTION_MESSAGE, null, null, current);
	}
}
