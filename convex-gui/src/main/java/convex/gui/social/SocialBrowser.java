package convex.gui.social;

import java.awt.Dimension;
import java.util.concurrent.CompletableFuture;

import javax.swing.JTabbedPane;

import convex.core.util.FileUtils;
import convex.gui.components.AbstractGUI;
import convex.gui.utils.Async;
import convex.gui.utils.SymbolIcon;
import convex.gui.utils.Toolkit;
import net.miginfocom.swing.MigLayout;

/**
 * A public social network over this machine's own P2P node: rooms anyone can join by ID,
 * people to follow, their posts, and the nodes that carry them. Everything shown is
 * lattice state held by the node, which each view watches.
 */
@SuppressWarnings("serial")
public class SocialBrowser extends AbstractGUI {

	/** Shows a session, which closes with this window. Construct on the EDT. */
	SocialBrowser(SocialSession session) {
		super("Convex Social");
		own(session);
		setLayout(new MigLayout("fill","[grow]","[][grow]"));
		add(new IdentityPanel(session),"growx, wrap");
		JTabbedPane tabs=new JTabbedPane();
		tabs.addTab("Rooms",icon(0xe0bf),new RoomsPanel(session));
		tabs.addTab("Timeline",icon(0xe8ef),new ConversationPanel(session,session::timeline,session::postToFeed));
		tabs.addTab("People",icon(0xe7ef),new PeoplePanel(session));
		tabs.addTab("Network",icon(0xe335),new NetworkPanel(session));
		tabs.setPreferredSize(new Dimension(1100,700));
		add(tabs,"grow");
	}

	private static SymbolIcon icon(int code) { return SymbolIcon.get(code,Toolkit.SMALL_ICON_SIZE); }

	/** Starts the user's node and creates its window, ready to run, completing on the EDT. */
	public static CompletableFuture<SocialBrowser> open() {
		return Async.background(() -> SocialSession.open(FileUtils.getFile(SocialSession.DEFAULT_FOLDER)))
			.thenApplyAsync(SocialBrowser::new,Async.EDT);
	}
}
