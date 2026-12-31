package convex.gui.identity;

import java.awt.Component;

import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

import convex.auth.did.DID;
import convex.auth.did.DIDKey;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.data.AccountKey;
import convex.gui.identity.IdentityChip.Form;
import convex.gui.keys.KeyRing;
import convex.gui.node.UserAddressBook;
import net.miginfocom.swing.MigLayout;

/**
 * Reads one identity the user enters, showing what it read as a chip. It takes a
 * base DID, or while a key is set as the host, the hosted part of an identity of
 * that key. Use on the EDT.
 */
@SuppressWarnings("serial")
public class IdentityField extends JPanel {

	private final UserAddressBook addressBook;
	private final DIDKeyAuthorizer binding;
	private final JTextField text=new JTextField(50);
	private final IdentityChip chip;
	private AccountKey host;
	private Identity identity;

	/**
	 * Creates an empty field
	 * @param keyRing Key ring holding the user's keys
	 * @param addressBook The user's address book
	 * @param binding Binding of the context the identity is for
	 */
	public IdentityField(KeyRing keyRing, UserAddressBook addressBook, DIDKeyAuthorizer binding) {
		this.addressBook=addressBook;
		this.binding=binding;
		this.chip=new IdentityChip(keyRing, Form.FULL);
		setLayout(new MigLayout("insets 0, wrap 1", "[grow, fill]"));
		add(text);
		add(chip);
		text.getDocument().addDocumentListener(new DocumentListener() {
			@Override public void insertUpdate(DocumentEvent e) { read(); }
			@Override public void removeUpdate(DocumentEvent e) { read(); }
			@Override public void changedUpdate(DocumentEvent e) { read(); }
		});
		read();
	}

	/**
	 * Sets the key whose hosted identities the field reads
	 * @param key Hosting key, or null to read a whole DID
	 */
	public void setHost(AccountKey key) {
		host=key;
		read();
	}

	/**
	 * Enters text as the user would
	 * @param entered Text to read
	 */
	public void setText(String entered) {
		text.setText(entered);
	}

	/**
	 * @return The identity entered, or null if the text is not one
	 */
	public Identity getIdentity() {
		return identity;
	}

	private void read() {
		String entered=text.getText().trim();
		identity=(host==null)?Identity.parse(entered):hosted(host, entered);
		if (identity!=null) {
			chip.setIdentity(identity, Names.of(addressBook.name(identity.did()), null), binding);
		} else if (!entered.isEmpty()) {
			chip.showNone((host==null)?"Not a DID":"Not an identity this key can host");
		} else {
			chip.showNone((host==null)?"Such as did:key:z6Mk...":"Such as g:scout");
		}
	}

	/** Reads the hosted part of an identity, with or without its leading colon, as an identity of exactly that key */
	private static Identity hosted(AccountKey host, String part) {
		Identity read=Identity.parse(DID.forKey(host)+(part.startsWith(":")?"":":")+part);
		return ((read!=null)&&host.equals(DIDKey.controllerKey(read.did())))?read:null;
	}

	/**
	 * Asks for an identity in a dialog, again until the field reads one or the user
	 * cancels
	 * @param parent Parent component for the dialog
	 * @param title Title of the dialog
	 * @param message What to enter
	 * @param field Field to read
	 * @return The identity entered, or null if cancelled
	 */
	public static Identity ask(Component parent, String title, String message, IdentityField field) {
		JPanel panel=new JPanel(new MigLayout("insets 0, wrap 1", "[grow, fill]"));
		panel.add(new JLabel(message));
		panel.add(field);
		return ask(parent, title, panel, field);
	}

	/** Asks with a panel that holds the field */
	static Identity ask(Component parent, String title, JPanel panel, IdentityField field) {
		while (JOptionPane.showConfirmDialog(parent, panel, title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)==JOptionPane.OK_OPTION) {
			if (field.getIdentity()!=null) return field.getIdentity();
		}
		return null;
	}
}
