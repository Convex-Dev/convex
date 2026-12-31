package convex.gui.social;

import java.awt.event.ActionEvent;

import javax.swing.DefaultListModel;
import javax.swing.JPanel;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Keyword;
import convex.core.data.prim.CVMBool;
import convex.gui.components.ActionButton;
import convex.gui.components.ActionPanel;
import convex.gui.components.BaseListComponent;
import convex.gui.components.LatticePanel;
import convex.gui.components.ScrollyList;
import convex.gui.components.Widgets;
import convex.gui.identity.Identity;
import convex.gui.identity.IdentityChip.Form;
import convex.gui.identity.IdentityField;
import convex.gui.identity.LocalName;
import convex.gui.keys.KeyRing;
import convex.gui.utils.Async;
import net.miginfocom.swing.MigLayout;

/** The people this node knows from follows and shared rooms, each to follow or unfollow. */
@SuppressWarnings("serial")
class PeoplePanel extends LatticePanel<AVector<AHashMap<Keyword,ACell>>> {
	private final SocialSession session;
	final DefaultListModel<AHashMap<Keyword,ACell>> people=new DefaultListModel<>();
	private final ScrollyList<AHashMap<Keyword,ACell>> list=new ScrollyList<>(people,PersonComponent::new);

	PeoplePanel(SocialSession session) {
		super(session::people,session.changes());
		this.session=session;
		setLayout(new MigLayout("fill, insets 0","[grow]","[grow][]"));
		add(list,"grow, wrap");
		JPanel actions=new ActionPanel();
		actions.add(ActionButton.build("Follow...",0xe7fe,this::followByDID,"Follow someone by their DID"));
		add(actions,"growx");
	}

	private void followByDID(ActionEvent e) {
		Identity person=IdentityField.ask(this,"Follow","DID of the person to follow:",
			new IdentityField(KeyRing.get(),session.addressBook(),session.node().getDIDAuthorizer()));
		if (person!=null) follow(e,person.did(),true);
	}

	private void follow(ActionEvent e,AString did,boolean following) {
		Async.whileBusy(e,Async.background(() -> {
			session.follow(did,following);
			return null;
		}));
	}

	@Override protected void render(AVector<AHashMap<Keyword,ACell>> rows) {
		Widgets.update(people,rows);
		list.revalidate();
		list.repaint();
	}

	private class PersonComponent extends BaseListComponent {
		PersonComponent(AHashMap<Keyword,ACell> row) {
			setLayout(new MigLayout("insets 2","[300:n][][][]"));
			AString did=(AString)row.get(SocialSession.ID);
			boolean following=CVMBool.TRUE.equals(row.get(SocialSession.FOLLOWING));
			add(SocialWidgets.chip(Form.FULL,session,did,row),"growx");
			add(LocalName.button(session.addressBook(),() -> did));
			add(ActionButton.build(0xe14d,e -> Widgets.copy(this,"DID",did.toString()),"Copy DID"));
			add(new ActionButton(following?"Unfollow":"Follow",e -> follow(e,did,!following)));
		}
	}
}
