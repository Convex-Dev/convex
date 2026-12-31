package convex.gui.social;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.event.ActionEvent;
import java.util.Objects;
import java.util.function.Consumer;

import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.ListSelectionModel;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Keyword;
import convex.gui.components.ActionButton;
import convex.gui.components.ActionPanel;
import convex.gui.components.LatticePanel;
import convex.gui.components.Widgets;
import convex.gui.identity.Names;
import convex.gui.utils.Async;
import convex.p2p.P2PNode;
import net.miginfocom.swing.MigLayout;

/** The public rooms this node has joined, and the conversation in the selected one. */
@SuppressWarnings("serial")
class RoomsPanel extends JPanel {
	private final SocialSession session;
	private final JSplitPane split=new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);
	final RoomList rooms;
	private ConversationPanel conversation;
	private Blob shown;

	RoomsPanel(SocialSession session) {
		super(new BorderLayout());
		this.session=session;
		rooms=new RoomList(session,this::show);

		JPanel left=new JPanel(new MigLayout("fill, insets 0","[grow]","[grow][]"));
		left.add(rooms,"grow, wrap");
		JPanel actions=new ActionPanel();
		actions.add(ActionButton.build("New",0xe145,this::create,"Create a public room"));
		actions.add(ActionButton.build("Join",0xe157,this::join,"Join a public room by its ID"));
		actions.add(ActionButton.build(0xe14d,e -> {
			if (shown!=null) Widgets.copy(this,"Room ID",shown.toString());
		},"Copy the room's ID, which others join with"));
		actions.add(ActionButton.build(0xe879,this::leave,"Leave the room and drop this copy of it"));
		left.add(actions,"growx");
		split.setLeftComponent(left);
		split.setRightComponent(null);
		split.setDividerLocation(300);
		add(split,BorderLayout.CENTER);
		show(null);
	}

	private void show(Blob id) {
		if (split.getRightComponent()!=null && Objects.equals(id,shown)) return;
		if (conversation!=null) conversation.close();
		shown=id;
		conversation=id==null?null:new ConversationPanel(session,() -> session.posts(id),
			(text,parent) -> session.postInRoom(id,text,parent));
		int divider=split.getDividerLocation();
		split.setRightComponent(conversation!=null?conversation
			:new JLabel("Create a room, or join one with its ID. Anyone can read and post in a public room.",JLabel.CENTER));
		split.setDividerLocation(divider);
	}

	private void create(ActionEvent e) {
		String name=Widgets.ask(this,"New Public Room","Name of the room:");
		if (name!=null) Async.whileBusy(e,Async.background(() -> session.createRoom(name))
			.thenAcceptAsync(rooms::select,Async.EDT));
	}

	private void join(ActionEvent e) {
		String text=Widgets.ask(this,"Join Public Room","Room ID:");
		if (text!=null) Async.whileBusy(e,Async.background(() -> {
			Blob id=P2PNode.roomID(text);
			session.joinRoom(id);
			return id;
		}).thenAcceptAsync(rooms::select,Async.EDT));
	}

	private void leave(ActionEvent e) {
		Blob id=shown;
		if (id!=null) Async.whileBusy(e,Async.background(() -> {
			session.leaveRoom(id);
			return null;
		}));
	}

	static class RoomList extends LatticePanel<AVector<AHashMap<Keyword,ACell>>> {
		final DefaultListModel<AHashMap<Keyword,ACell>> model=new DefaultListModel<>();
		final JList<AHashMap<Keyword,ACell>> list=new JList<>(model);
		private final Consumer<Blob> selected;
		/** The room to select, which may not be listed yet */
		private Blob wanted;
		private boolean updating;

		RoomList(SocialSession session,Consumer<Blob> selected) {
			super(session::rooms,session.changes());
			this.selected=selected;
			setLayout(new BorderLayout());
			setPreferredSize(new Dimension(300,400));
			add(new JScrollPane(list),BorderLayout.CENTER);
			list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
			list.setCellRenderer(new RoomRenderer());
			list.addListSelectionListener(e -> {
				if (updating || e.getValueIsAdjusting() || list.getSelectedValue()==null) return;
				wanted=(Blob)list.getSelectedValue().get(SocialSession.ID);
				selected.accept(wanted);
			});
		}

		void select(Blob id) {
			wanted=id;
			restore();
		}

		@Override protected void render(AVector<AHashMap<Keyword,ACell>> rows) {
			// Rows change as posts arrive, which must not look like the user choosing another room
			updating=true;
			try {
				Widgets.update(model,rows);
			} finally {
				updating=false;
			}
			restore();
		}

		private void restore() {
			int index=-1;
			for (int i=0;i<model.size();i++) {
				if (model.get(i).get(SocialSession.ID).equals(wanted)) index=i;
			}
			// At the start, or after leaving the selected room
			if (index<0 && list.isSelectionEmpty() && !model.isEmpty()) index=0;
			if (index>=0) list.setSelectedIndex(index);
			else if (model.isEmpty()) selected.accept(null);
		}
	}

	private static class RoomRenderer extends DefaultListCellRenderer {
		@Override public Component getListCellRendererComponent(JList<?> list,Object value,int index,
				boolean isSelected,boolean cellHasFocus) {
			AHashMap<?,?> row=(AHashMap<?,?>)value;
			ACell id=row.get(SocialSession.ID);
			String name=Names.clean(row.get(SocialSession.NAME));
			String title=row.get(SocialSession.NAME)==null?"Waiting for "+id
				:(name==null?"Unnamed room":name)+"  ("+row.get(SocialSession.COUNT)+")";
			super.getListCellRendererComponent(list,title,index,isSelected,cellHasFocus);
			setToolTipText(id.toString());
			return this;
		}
	}
}
