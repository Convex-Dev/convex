package convex.gui;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.EventQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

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
}
