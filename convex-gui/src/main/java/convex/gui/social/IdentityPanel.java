package convex.gui.social;

import java.awt.event.ActionEvent;

import javax.swing.JLabel;

import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Keyword;
import convex.gui.components.ActionButton;
import convex.gui.components.LatticePanel;
import convex.gui.components.Toast;
import convex.gui.identity.AddIdentity;
import convex.gui.identity.Identity;
import convex.gui.identity.IdentityChip;
import convex.gui.identity.IdentityPicker;
import convex.gui.identity.LocalName;
import convex.gui.keys.KeyAccess;
import convex.gui.keys.KeyRing;
import convex.gui.keys.KeyRingPanel;
import convex.gui.utils.Async;
import net.miginfocom.swing.MigLayout;

/** Who is taking part: chooses which of the user's identities to sign in as, and names them. */
@SuppressWarnings("serial")
class IdentityPanel extends LatticePanel<AHashMap<Keyword,ACell>> {
	private final SocialSession session;
	final IdentityPicker picker;
	private final IdentityChip who=new IdentityChip();
	private final ActionButton rename=ActionButton.build("Profile name...",0xe3c9,this::rename,"Set the name others see");
	private final ActionButton name;
	private final ActionButton copy=ActionButton.build(0xe14d,e -> copyDID(),"Copy your DID, which others follow");
	private AString did;

	IdentityPanel(SocialSession session) {
		super(session::me,session.changes());
		this.session=session;
		name=LocalName.button(session.addressBook(),() -> did);
		setLayout(new MigLayout("insets 4","[][][][][grow][][][]"));
		add(new JLabel("Sign in as"));
		picker=new IdentityPicker(KeyRing.get(),session.addressBook(),session.node().getDIDAuthorizer(),this::signIn);
		add(picker);
		add(AddIdentity.button(KeyRing.get(),session.addressBook(),session.node().getDIDAuthorizer()));
		add(ActionButton.build("New Key",0xe145,e -> newKey(),"Create a new identity and save its key"));
		add(who,"growx, wmin 0");
		add(name);
		add(rename);
		add(copy);
	}

	private void signIn(Identity identity) {
		var signer=identity==null?null:KeyAccess.signerFor(this,identity,session.node().getDIDAuthorizer());
		if (signer!=null && signer.keyPair()==null) {
			picker.select(did); // still whoever was signed in before
			Toast.display(this,signer.reason(),Toast.FAIL);
			return;
		}
		picker.setEnabled(false); // one at a time, so the last choice is the one that counts
		Async.background(() -> {
			if (signer==null) session.signOut();
			else session.signIn(identity.did(),signer.keyPair());
			return null;
		}).whenCompleteAsync((done,failure) -> {
			picker.setEnabled(true);
			if (failure==null) return;
			picker.select(did);
			Async.showFailure(this,failure);
		},Async.EDT);
	}

	private void newKey() {
		var entry=HotWalletEntry.create(AKeyPair.generate(),"Convex Social identity");
		KeyRing.get().add(entry);
		if (!KeyRingPanel.saveKey(this,entry)) {
			Toast.display(this,"This key is not saved: you lose this identity when Convex Desktop closes",Toast.FAIL);
		}
		signIn(Identity.forKey(entry.getPublicKey()));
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
		picker.select(did);
		if (me==null) who.showNone("Not signed in: you can read, but not post");
		else SocialWidgets.show(who,session,did,me);
		name.setEnabled(me!=null);
		rename.setEnabled(me!=null);
		copy.setEnabled(me!=null);
	}
}
