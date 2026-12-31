package convex.gui.identity;

import javax.swing.Icon;
import javax.swing.JLabel;
import javax.swing.JPanel;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.AccountKey;
import convex.core.data.Blobs;
import convex.core.data.Strings;
import convex.gui.components.Identicon;
import convex.gui.identity.Identity.Status;
import convex.gui.keys.KeyRing;
import convex.gui.utils.SymbolIcon;
import convex.gui.utils.Toolkit;
import net.miginfocom.swing.MigLayout;

/**
 * Shows one identity on a line: its identicon, a short label and what the user
 * can do with it. The same component wherever an identity appears, including
 * as a list or combo box cell.
 */
@SuppressWarnings("serial")
public class IdentityChip extends JPanel {

	/** Longest label shown in full; a longer DID has its middle left out */
	private static final int MAX_LABEL=32;

	private static final int ICON_SIZE=21;

	private final KeyRing keyRing;
	private final JLabel label=new JLabel();
	private final JLabel statusLabel=new JLabel();

	private Identity identity;
	private Status status;

	/**
	 * Creates a chip showing no identity
	 * @param keyRing Key ring that decides what the user can do with an identity
	 */
	public IdentityChip(KeyRing keyRing) {
		this.keyRing=keyRing;
		setLayout(new MigLayout("insets 0, gap 6, aligny center"));
		setOpaque(false);
		label.setFont(Toolkit.MONO_FONT);
		add(label);
		add(statusLabel);
		showNone("");
	}

	/** Creates a chip for the user's own key ring, showing no identity */
	public IdentityChip() {
		this(KeyRing.get());
	}

	/**
	 * Shows an identity, with its status as it is now
	 * @param identity Identity to show
	 */
	public void setIdentity(Identity identity) {
		this.identity=identity;
		this.status=identity.status(keyRing);
		label.setText(shortLabel(identity));
		label.setIcon(Identicon.createIcon(identity.identiconData(), ICON_SIZE));
		statusLabel.setIcon(statusIcon(status));
		setToolTipText(identity.did()+" ("+describe(identity, status)+")");
	}

	/**
	 * Shows that there is no identity
	 * @param text Text to show in place of an identity
	 */
	public void showNone(String text) {
		this.identity=null;
		this.status=null;
		label.setText(text);
		label.setIcon(Identicon.createIcon(Blobs.empty(), ICON_SIZE));
		statusLabel.setIcon(null);
		setToolTipText(null);
	}

	/**
	 * @return The identity shown, or null if none
	 */
	public Identity getIdentity() {
		return identity;
	}

	/**
	 * @return Status of the identity when it was last set, or null if none is shown
	 */
	public Status getStatus() {
		return status;
	}

	/**
	 * @return The label text shown
	 */
	public String getLabelText() {
		return label.getText();
	}

	/**
	 * Gets the short label for an identity: for a {@code did:key} the start of
	 * its public key, as keys are shown elsewhere, and otherwise the DID, with
	 * the middle left out if it is long.
	 * @param identity Identity to label
	 * @return Label text
	 */
	public static String shortLabel(Identity identity) {
		AccountKey key=DID.keyFromDID(identity.did());
		if (key!=null) return "0x"+key.toChecksumHex().substring(0,16)+"...";
		String did=identity.did().toString();
		if (did.length()<=MAX_LABEL) return did;
		int tail=8;
		return did.substring(0, MAX_LABEL-tail-3)+"..."+did.substring(did.length()-tail);
	}

	/**
	 * Describes what the user can do with an identity
	 * @param identity Identity described
	 * @param status Status of the identity
	 * @return Description for a tooltip
	 */
	public static String describe(Identity identity, Status status) {
		switch (status) {
			case CAN_SIGN: return "you can sign as this identity";
			case LOCKED: return "your key for this identity is locked";
			case WATCH_ONLY: return "you hold no key for this identity";
			case DEACTIVATED: return "deactivated";
			default: {
				String problem=identity.problem();
				return (problem==null)?"not resolved":"not resolved: "+problem;
			}
		}
	}

	private static Icon statusIcon(Status status) {
		int size=Toolkit.SMALL_ICON_SIZE;
		switch (status) {
			case CAN_SIGN: return SymbolIcon.get(0xe898, size, Toolkit.WARNING_COLOUR.getRGB());
			case LOCKED: return SymbolIcon.get(0xe897, size);
			case WATCH_ONLY: return SymbolIcon.get(0xe8f4, size);
			case DEACTIVATED: return SymbolIcon.get(0xe5c9, size, Toolkit.WARNING_COLOUR.getRGB());
			default: return SymbolIcon.get(0xe887, size);
		}
	}

	/** Shows a chip in each status, for looking at the component on its own */
	public static void main(String... args) {
		Toolkit.init();
		KeyRing keyRing=KeyRing.get();
		AKeyPair open=AKeyPair.generate();
		AKeyPair locked=AKeyPair.generate();
		keyRing.add(HotWalletEntry.create(open, "Unlocked demo key"));
		HotWalletEntry lockedEntry=HotWalletEntry.create(locked, "Locked demo key");
		lockedEntry.lock("demo".toCharArray());
		keyRing.add(lockedEntry);

		JPanel p=new JPanel(new MigLayout("insets 20, wrap 1"));
		Identity[] identities={
			Identity.forKey(open.getAccountKey()),
			Identity.forKey(locked.getAccountKey()),
			Identity.forKey(AKeyPair.generate().getAccountKey()),
			Identity.of(Strings.create("did:web:example.com")),
			Identity.of(Strings.create("did:convex:user.alice")),
			Identity.of(Strings.create("did:web:a-long-host-name.example.com:users:alice")),
		};
		for (Identity identity: identities) {
			IdentityChip chip=new IdentityChip(keyRing);
			chip.setIdentity(identity);
			p.add(chip);
		}
		Toolkit.showMainFrame(p);
	}
}
