package convex.gui;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.Component;
import java.awt.Container;
import java.awt.EventQueue;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.swing.JButton;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import convex.gui.components.ActionPanel;
import convex.gui.node.AppNode;
import convex.gui.node.TestNodes;
import convex.gui.social.SocialBrowser;
import convex.p2p.P2PNode;

/** The launcher, built without showing it. */
class MainGUITest {

	/** The node stops after the windows using it, which still need it to sign out. */
	@Test void closingTheLauncherClosesItsWindowsThenItsNode() throws Exception {
		var app=new AppNode(TestNodes::service);
		var gui=CompletableFuture.supplyAsync(() -> new MainGUI(app),EventQueue::invokeLater).get();
		P2PNode node=app.start().get(10,TimeUnit.SECONDS);
		var browser=CompletableFuture.supplyAsync(() -> gui.adopt(new SocialBrowser(node,app.addressBook(),app.access())),EventQueue::invokeLater).get();
		var runningAtClose=new CompletableFuture<Boolean>();
		browser.own(() -> runningAtClose.complete(node.isRunning()));
		gui.close();
		assertTrue(runningAtClose.get(10,TimeUnit.SECONDS));
		assertFalse(node.isRunning());
	}

	/** Launch buttons form a grid of evenly spaced columns, whatever the length of their labels. */
	@Test void launchButtonsAlignInAGrid() throws Exception {
		var app=new AppNode(TestNodes::service);
		var gui=CompletableFuture.supplyAsync(() -> new MainGUI(app),EventQueue::invokeLater).get();
		try {
			CompletableFuture.runAsync(() -> {
				ActionPanel panel=find(gui,ActionPanel.class).getFirst();
				panel.setSize(panel.getPreferredSize());
				panel.doLayout();
				for (Component tile: panel.getComponents()) tile.doLayout();

				List<JButton> buttons=find(panel,JButton.class);
				int[] xs=buttons.stream().mapToInt(b -> centreX(b,panel)).distinct().sorted().toArray();
				int[] ys=buttons.stream().mapToInt(b -> SwingUtilities.convertPoint(b,0,0,panel).y).distinct().toArray();
				assertEquals(buttons.size(),xs.length*ys.length,() -> "Columns at "+Arrays.toString(xs)+", rows at "+Arrays.toString(ys));
				for (int i=2; i<xs.length; i++) {
					assertEquals(xs[1]-xs[0],xs[i]-xs[i-1],1,() -> "Columns at "+Arrays.toString(xs));
				}
			},EventQueue::invokeLater).get();
		} finally {
			gui.close();
		}
	}

	private static int centreX(Component c, Component ancestor) {
		return SwingUtilities.convertPoint(c,c.getWidth()/2,0,ancestor).x;
	}

	private static <T> List<T> find(Container root, Class<T> type) {
		List<T> found=new ArrayList<>();
		for (Component c: root.getComponents()) {
			if (type.isInstance(c)) found.add(type.cast(c));
			else if (c instanceof Container inner) found.addAll(find(inner,type));
		}
		return found;
	}
}
