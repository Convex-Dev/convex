package convex.gui.social;

import java.awt.EventQueue;
import java.awt.event.ActionEvent;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.swing.DefaultListModel;
import javax.swing.JLabel;
import javax.swing.JScrollBar;
import javax.swing.JTextArea;
import javax.swing.JTextField;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Keyword;
import convex.core.data.prim.CVMLong;
import convex.gui.components.ActionButton;
import convex.gui.components.BaseListComponent;
import convex.gui.components.LatticePanel;
import convex.gui.components.RightCopyMenu;
import convex.gui.components.ScrollyList;
import convex.gui.utils.Async;
import convex.gui.utils.Toolkit;
import net.miginfocom.swing.MigLayout;

/** Posts, oldest first, with a line to write or reply. Shows a room or a timeline. */
@SuppressWarnings("serial")
class ConversationPanel extends LatticePanel<AVector<AHashMap<Keyword,ACell>>> {
	private static final int TEXT_COLUMNS=70;

	private final BiConsumer<String,AHashMap<Keyword,ACell>> poster;
	final DefaultListModel<AHashMap<Keyword,ACell>> posts=new DefaultListModel<>();
	private final ScrollyList<AHashMap<Keyword,ACell>> list=new ScrollyList<>(posts,row -> new PostComponent(row,this::replyTo));
	final JTextField input=new JTextField();
	private final JLabel replying=new JLabel();
	private final ActionButton cancel=ActionButton.build(0xe5cd,e -> replyTo(null),"Stop replying");
	private AHashMap<Keyword,ACell> parent;

	/**
	 * @param session session that signals changes
	 * @param posts reads the rows to show
	 * @param poster posts text in reply to a row, or to none if null; called off the EDT
	 */
	ConversationPanel(SocialSession session,Supplier<AVector<AHashMap<Keyword,ACell>>> posts,
			BiConsumer<String,AHashMap<Keyword,ACell>> poster) {
		super(posts,session.changes());
		this.poster=poster;
		setLayout(new MigLayout("fill, insets 0, hidemode 3","[grow][]","[grow][][]"));
		add(list,"grow, span, wrap");
		add(replying,"growx, wmin 0");
		add(cancel,"wrap");
		var send=ActionButton.build("Post",0xe163,this::send,"Post publicly");
		// Through the button, which is disabled while posting, so typing keeps the focus
		input.addActionListener(e -> send.doClick());
		add(input,"growx, wmin 0");
		add(send);
		replyTo(null);
	}

	private void replyTo(AHashMap<Keyword,ACell> row) {
		parent=row;
		replying.setText(row==null?null:"Replying to "+quote(row));
		replying.setVisible(row!=null);
		cancel.setVisible(row!=null);
		if (row!=null) input.requestFocusInWindow();
	}

	private void send(ActionEvent e) {
		String text=input.getText().strip();
		if (text.isEmpty()) return;
		var target=parent;
		Async.whileBusy(e,Async.background(() -> {
			poster.accept(text,target);
			return null;
		}).thenRunAsync(() -> {
			input.setText("");
			replyTo(null);
		},Async.EDT));
	}

	@Override protected void render(AVector<AHashMap<Keyword,ACell>> rows) {
		JScrollBar bar=list.getVerticalScrollBar();
		boolean atEnd=posts.isEmpty() || bar.getValue()+bar.getVisibleAmount()>=bar.getMaximum()-bar.getBlockIncrement();
		SocialWidgets.update(posts,rows);
		list.revalidate();
		list.repaint();
		// Someone reading earlier posts keeps their place
		if (atEnd) EventQueue.invokeLater(() -> Toolkit.scrollToBottom(list)); // once the new rows are laid out
	}

	static String quote(AHashMap<Keyword,ACell> post) {
		String text=post.get(SocialSession.TEXT).toString().replaceAll("\\s+"," ");
		return SocialWidgets.person(post.get(SocialSession.NAME),(AString)post.get(SocialSession.AUTHOR))
			+": "+(text.length()>60?text.substring(0,60)+"…":text);
	}

	private static class PostComponent extends BaseListComponent {
		PostComponent(AHashMap<Keyword,ACell> post,Consumer<AHashMap<Keyword,ACell>> reply) {
			setLayout(new MigLayout("insets 2","[][grow][]"));
			AString author=(AString)post.get(SocialSession.AUTHOR);
			add(SocialWidgets.identicon(author),"top, spany 3");
			add(SocialWidgets.personLabel(post.get(SocialSession.NAME),author),"split 2");
			JLabel time=new JLabel(SocialWidgets.time(((CVMLong)post.get(SocialSession.TIMESTAMP)).longValue()));
			time.setEnabled(false);
			add(time,"gapleft 12");
			add(ActionButton.build(0xe15e,e -> reply.accept(post),"Reply"),"top, spany 3, wrap");
			if (post.get(SocialSession.PARENT) instanceof AHashMap<?,?> parent) {
				@SuppressWarnings("unchecked")
				JLabel context=new JLabel("↪ "+quote((AHashMap<Keyword,ACell>)parent));
				context.setEnabled(false);
				add(context,"wrap");
			}
			JTextArea text=new JTextArea(post.get(SocialSession.TEXT).toString(),0,TEXT_COLUMNS);
			text.setEditable(false);
			text.setOpaque(false);
			text.setLineWrap(true);
			text.setWrapStyleWord(true);
			// A wrapped text area only knows its height once it has a width
			text.setSize(text.getPreferredSize());
			RightCopyMenu.addTo(text);
			add(text);
		}
	}
}
