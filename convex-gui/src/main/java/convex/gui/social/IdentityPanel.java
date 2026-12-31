package convex.gui.social;

import java.awt.event.ActionEvent;

import javax.swing.JLabel;

import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.AWalletEntry;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Keyword;
import convex.gui.components.ActionButton;
import convex.gui.components.LatticePanel;
import convex.gui.components.Toast;
import convex.gui.components.account.KeyPairCombo;
import convex.gui.identity.IdentityChip;
import convex.gui.identity.LocalName;
import convex.gui.keys.KeyAccess;
import convex.gui.keys.KeyRing;
import convex.gui.keys.KeyRingPanel;
import convex.gui.utils.Async;
import net.miginfocom.swing.MigLayout;

/** Who is taking part: chooses a key from the key ring to sign in with, and names them. */
@SuppressWarnings("serial")
class IdentityPanel extends LatticePanel<AHashMap<Keyword,ACell>> {
	private final SocialSession session;
	private final KeyPairCombo.KeyPairModel keys=new KeyPairCombo.KeyPairModel();
	private final IdentityChip who=new IdentityChip();
	private final ActionButton rename=ActionButton.build("Profile name...",0xe3c9,this::rename,"Set the name others see");
	private final ActionButton name;
	private final ActionButton copy=ActionButton.build(0xe14d,e -> copyDID(),"Copy your DID, which others follow");
	private AString did;

	IdentityPanel(SocialSession session) {
		super(session::me,session.changes());
		this.session=session;
		name=LocalName.button(session.addressBook(),() -> did);
		setLayout(new MigLayout("insets 4","[][][][grow][][][]"));
		add(new JLabel("Sign in as"));
		var combo=new KeyPairCombo(keys);
		combo.addActionListener(e -> signIn((AWalletEntry)keys.getSelectedItem()));
		add(combo);
		add(ActionButton.build("New Key",0xe145,e -> newKey(),"Create a new identity and save its key"));
		add(who,"growx, wmin 0");
		add(name);
		add(rename);
		add(copy);
	}

	private void signIn(AWalletEntry entry) {
		AKeyPair key=KeyAccess.unlockForUse(this,entry);
		if (key==null && entry!=null) {
			keys.setSelectedItem(null);
			return;
		}
		Async.background(() -> {
			session.signIn(key);
			return null;
		}).whenCompleteAsync((done,failure) -> {
			if (failure!=null) Async.showFailure(this,failure);
		},Async.EDT);
	}

	private void newKey() {
		var entry=HotWalletEntry.create(AKeyPair.generate(),"Convex Social identity");
		KeyRing.get().add(entry);
		if (!KeyRingPanel.saveKey(this,entry)) {
			Toast.display(this,"This key is not saved: you lose this identity when Convex Desktop closes",Toast.FAIL);
		}
		keys.setSelectedItem(entry);
	}

	private void rename(ActionEvent e) {
		String name=SocialWidgets.ask(this,"Your Name","Name others see. Anyone can use any name, so your DID is shown beside it:");
		if (name!=null) Async.whileBusy(e,Async.background(() -> {
			session.setName(name);
			return null;
		}));
	}

	private void copyDID() {
		if (did!=null) SocialWidgets.copy(this,"DID",did.toString());
	}

	@Override protected void render(AHashMap<Keyword,ACell> me) {
		did=me==null?null:(AString)me.get(SocialSession.ID);
		if (me==null) who.showNone("Not signed in: you can read, but not post");
		else SocialWidgets.show(who,session,did,me);
		name.setEnabled(me!=null);
		rename.setEnabled(me!=null);
		copy.setEnabled(me!=null);
	}
}
