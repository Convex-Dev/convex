package convex.gui.identity;

import java.awt.Font;

import javax.swing.CellRendererPane;
import javax.swing.Icon;
import javax.swing.JLabel;
import javax.swing.JPanel;

import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.Blobs;
import convex.core.data.Strings;
import convex.gui.components.Identicon;
import convex.gui.identity.Identity.Status;
import convex.gui.keys.KeyRing;
import convex.gui.utils.SymbolIcon;
import convex.gui.utils.Toolkit;
import convex.gui.utils.UpdateTrigger;
import net.miginfocom.swing.MigLayout;

/**
 * Shows one identity on a line: its identicon, its name or short identifier,
 * and what the user can do with it. The same component wherever an identity
 * appears, including as a list or combo box cell.
 *
 * <p>The label is the local name if there is one. Otherwise it is the claimed
 * name, in italics as another party's claim, followed by the short identifier;
 * or the short identifier alone. A claimed name is never shown without the
 * identifier.
 *
 * <p>While it is part of a window, a chip follows the key ring, so its status stays
 * current. As a cell renderer it is set for each cell, and the list or combo box
 * follows the key ring instead.
 */
@SuppressWarnings("serial")
public class IdentityChip extends JPanel {

	/** How much a chip shows */
	public enum Form {
		/** For pickers and lists: with what the user can do with the identity */
		FULL,
		/** For an identity shown many times, such as the author of each post: smaller, without the status */
		COMPACT
	}

	private final KeyRing keyRing;
	private final Form form;
	private final int iconSize;
	private final JLabel nameLabel=new JLabel();
	private final JLabel identifierLabel=new JLabel();
	private final JLabel statusLabel=new JLabel();

	private Identity identity;
	private Names names;
	private DIDKeyAuthorizer binding;
	private Status status;
	/** Stops following the key ring, or null while not following it */
	private Runnable unfollow;

	/**
	 * Creates a chip showing no identity
	 * @param keyRing Key ring that decides what the user can do with an identity
	 * @param form How much the chip shows
	 */
	public IdentityChip(KeyRing keyRing, Form form) {
		this.keyRing=keyRing;
		this.form=form;
		this.iconSize=(form==Form.FULL)?21:Toolkit.IDENTICON_SIZE;
		setLayout(new MigLayout("insets 0, gap 6, aligny center, hidemode 3"));
		setOpaque(false);
		identifierLabel.setFont(Toolkit.MONO_FONT);
		add(nameLabel);
		add(identifierLabel);
		add(statusLabel);
		statusLabel.setVisible(form==Form.FULL);
		showNone("");
	}

	/** Creates a full chip for the user's own key ring, showing no identity */
	public IdentityChip() {
		this(KeyRing.get(), Form.FULL);
	}

	/**
	 * Shows an identity as used in a context, such as a node, with the names known
	 * for it and its status there
	 * @param identity Identity to show
	 * @param names Names known for that exact identity
	 * @param binding Binding of the context
	 */
	public void setIdentity(Identity identity, Names names, DIDKeyAuthorizer binding) {
		this.identity=identity;
		this.names=names;
		this.binding=binding;
		this.status=identity.status(keyRing, binding);
		String identifier=Names.shortIdentifier(identity.did());
		Icon identicon=Identicon.createIcon(identity.identiconData(), iconSize);

		if (names.local()!=null) {
			show(names.local(), Font.PLAIN, null, identicon);
		} else if (names.claimed()!=null) {
			show(names.claimed(), Font.ITALIC, identifier, identicon);
		} else {
			show(null, Font.PLAIN, identifier, identicon);
		}
		statusLabel.setIcon(statusIcon(status));
		setToolTipText(identity.did()+" ("+describe(identity, status)+")");
	}

	/**
	 * Shows an identity outside any context, with the names known for it and its
	 * status
	 * @param identity Identity to show
	 * @param names Names known for that exact identity
	 */
	public void setIdentity(Identity identity, Names names) {
		setIdentity(identity, names, identity.binding());
	}

	/**
	 * Shows an identity outside any context for which no names are known
	 * @param identity Identity to show
	 */
	public void setIdentity(Identity identity) {
		setIdentity(identity, Names.NONE);
	}

	/**
	 * Shows that there is no identity
	 * @param text Text to show in place of an identity
	 */
	public void showNone(String text) {
		this.identity=null;
		this.status=null;
		show(null, Font.PLAIN, text, Identicon.createIcon(Blobs.empty(), iconSize));
		statusLabel.setIcon(null);
		setToolTipText(null);
	}

	@Override
	public void addNotify() {
		super.addNotify();
		if ((unfollow!=null)||(getParent() instanceof CellRendererPane)) return;
		unfollow=UpdateTrigger.changes(keyRing.listModel()).subscribe(this::refresh);
		refresh(); // for changes since the identity was set
	}

	@Override
	public void removeNotify() {
		if (unfollow!=null) unfollow.run();
		unfollow=null;
		super.removeNotify();
	}

	private void refresh() {
		if (identity!=null) setIdentity(identity, names, binding);
	}

	/** Lays out the name and identifier, either of which may be absent, with the identicon on the first shown */
	private void show(String name, int nameStyle, String identifier, Icon identicon) {
		nameLabel.setVisible(name!=null);
		nameLabel.setText(name);
		Font font=nameLabel.getFont();
		if (font!=null) nameLabel.setFont(font.deriveFont(nameStyle));
		nameLabel.setIcon((name!=null)?identicon:null);

		identifierLabel.setVisible(identifier!=null);
		identifierLabel.setText(identifier);
		identifierLabel.setIcon((name==null)?identicon:null);
	}

	/**
	 * @return The identity shown, or null if none
	 */
	public Identity getIdentity() {
		return identity;
	}

	/**
	 * @return Status shown for the identity, or null if none is shown
	 */
	public Status getStatus() {
		return status;
	}

	/**
	 * @return The name shown, or null if the chip shows no name
	 */
	public String getNameText() {
		return nameLabel.isVisible()?nameLabel.getText():null;
	}

	/**
	 * @return The identifier shown, or null if the chip shows a local name alone
	 */
	public String getIdentifierText() {
		return identifierLabel.isVisible()?identifierLabel.getText():null;
	}

	/**
	 * @return true if the name shown is set apart as another party's claim
	 */
	public boolean isNameClaimed() {
		Font font=nameLabel.getFont();
		return nameLabel.isVisible()&&(font!=null)&&font.isItalic();
	}

	/**
	 * @return true if the chip shows what the user can do with the identity
	 */
	public boolean showsStatus() {
		return form==Form.FULL;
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

	/** Shows chips in each status, form and naming, for looking at the component on its own */
	public static void main(String... args) {
		Toolkit.init();
		KeyRing keyRing=KeyRing.get();
		AKeyPair open=AKeyPair.generate();
		AKeyPair locked=AKeyPair.generate();
		keyRing.add(HotWalletEntry.create(open, "Unlocked demo key"));
		HotWalletEntry lockedEntry=HotWalletEntry.create(locked, "Locked demo key");
		lockedEntry.lock("demo".toCharArray());
		keyRing.add(lockedEntry);

		Identity mine=Identity.forKey(open.getAccountKey());
		Identity stranger=Identity.forKey(AKeyPair.generate().getAccountKey());
		Identity hosted=Identity.of(mine.did().append(":g:scout"));
		Object[][] rows={
			{mine, Names.NONE},
			{mine, Names.of("Work key", null)},
			{Identity.forKey(locked.getAccountKey()), Names.NONE},
			{hosted, Names.NONE},
			{stranger, Names.NONE},
			{stranger, Names.of(null, "Alice")},
			{stranger, Names.of("Alice from the library", "Alice")},
			{Identity.of(Strings.create("did:web:example.com")), Names.NONE},
			{Identity.of(Strings.create("did:convex:user.alice")), Names.of(null, "A name far too long to be shown in full beside an identifier")},
			{Identity.of(Strings.create("did:web:a-long-host-name.example.com:users:alice")), Names.NONE},
		};

		JPanel p=new JPanel(new MigLayout("insets 20, wrap 2, gapx 40"));
		for (Object[] row: rows) {
			for (Form form: Form.values()) {
				IdentityChip chip=new IdentityChip(keyRing, form);
				chip.setIdentity((Identity)row[0], (Names)row[1]);
				p.add(chip);
			}
		}
		Toolkit.showMainFrame(p);
	}
}
