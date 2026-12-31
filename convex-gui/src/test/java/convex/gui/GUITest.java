package convex.gui;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.awt.EventQueue;
import java.awt.GraphicsEnvironment;
import java.awt.HeadlessException;
import java.awt.event.WindowEvent;
import java.util.concurrent.CompletableFuture;

import javax.swing.JFrame;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import convex.api.Convex;
import convex.core.cvm.State;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.AWalletEntry;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.AccountKey;
import convex.core.exceptions.InvalidDataException;
import convex.gui.dlfs.DLFSBrowser;
import convex.gui.identity.Identity;
import convex.gui.keys.KeyRing;
import convex.gui.node.UserAddressBook;
import convex.gui.peer.PeerGUI;
import convex.gui.repl.REPLClient;
import convex.gui.tools.HackerTools;
import convex.gui.utils.Async;
import convex.gui.utils.Toolkit;
import convex.lattice.fs.DLFileSystem;
import convex.peer.PeerException;
import convex.peer.Server;

/**
 * We can't test much of the GUI easily in unit tests, but we can at least test
 * that the GUI component tree is initialised correctly and consistently.
 */
@ExtendWith(GUIFixtureExtension.class)
public class GUITest {
	
	public static Server SERVER;
	public static Convex CONVEX;
	private static PeerGUI manager = null;
	

	static {
		try {
			Toolkit.init();
			// One peer: no test needs more than the primary server.
			// REST API on port 0 (random): tests must not contend for the default port
			manager=PeerGUI.create(1,AKeyPair.generate(),0);
			SERVER=manager.getPrimaryServer();
			CONVEX=Convex.connect(SERVER);
		} catch (HeadlessException e) {
			// ensure null manager
			manager=null;
		} catch (PeerException e) {
			closeAfterFailedSetup(e);
			throw new Error(e);
		} catch (RuntimeException | Error e) {
			closeAfterFailedSetup(e);
			throw e;
		}
	}

	/** A class that fails to initialise never reaches closeFixture, so its setup closes what it opened */
	private static void closeAfterFailedSetup(Throwable failure) {
		try {
			closeFixture();
		} catch (Throwable closeFailure) {
			failure.addSuppressed(closeFailure);
		}
	}
	
	/**
	 * Test assumption that the GUI can be initialised. If not, we are probably in headless mode, and there is
	 * no point trying to test and GUI components that will just fail with HeadlessException
	 */
	public static void assumeGUI() {
		assumeTrue(manager!=null);
		assumeFalse(GraphicsEnvironment.isHeadless());
	}

	static synchronized void closeFixture() {
		Convex convex=CONVEX;
		PeerGUI gui=manager;
		manager=null;
		CONVEX=null;
		SERVER=null;
		// The client closes before the network it connects to
		assertAll("Close the shared GUI network",
			() -> { if (convex!=null) convex.close(); },
			() -> { if (gui!=null) gui.close(); });
	}

	/**
	 * Manager is the root panel of the GUI. A lot of other stuff is built in its
	 * constructor.
	 */

	@Test
	public void testState() throws InvalidDataException {
		GUITest.assumeGUI();
		
		State s = manager.getLatestState();
		s.validate();
	}

	/**
	 * Closing the Peer Manager window shuts down the local network it runs, and
	 * removes the temporary keys it added without touching keys already present
	 */
	@Test
	public void testClosingPeerManager() throws Exception {
		GUITest.assumeGUI();

		KeyRing keyRing=KeyRing.get();
		AKeyPair genesis=AKeyPair.generate();
		AWalletEntry existing=HotWalletEntry.create(genesis,"Test genesis key");
		keyRing.add(existing);
		// Closing again after the window has closed it does nothing
		try (PeerGUI gui=PeerGUI.create(1,genesis,0)) {
			Server server=gui.getPrimaryServer();
			AccountKey peerKey=server.getKeyPair().getAccountKey();
			assertTrue(server.isLive());
			assertNotNull(keyRing.find(peerKey));
			assertNotNull(gui.getRestPort());

			gui.run();
			// run() queued the frame's creation first, so the frame exists by the time this runs
			EventQueue.invokeAndWait(()->{
				JFrame frame=gui.getFrame();
				frame.dispatchEvent(new WindowEvent(frame, WindowEvent.WINDOW_CLOSING));
			});
			gui.waitForClose();

			assertFalse(server.isLive());
			assertNull(gui.getRestPort());
			assertNull(keyRing.find(peerKey));
			assertSame(existing,keyRing.find(genesis.getAccountKey()));
		} finally {
			keyRing.remove(existing);
		}
	}

	/** A Peer Manager that fails to launch leaves none of its temporary keys in the key ring. */
	@Test
	public void testFailedPeerManagerLaunchRemovesItsKeys() {
		GUITest.assumeGUI();
		AKeyPair genesis=AKeyPair.generate();
		// No peers to manage, which fails once the genesis key is in the key ring, whichever step notices
		assertThrows(Throwable.class,() -> PeerGUI.create(0,genesis,0));
		assertNull(KeyRing.get().find(genesis.getAccountKey()));
	}

	/**
	 * Simple test that DLFSBrowser can be constructed and functionality is working
	 */
	@Test
	public void testDLFSBrowser() throws Exception {
		GUITest.assumeGUI();

		java.io.File tempDb = java.io.File.createTempFile("dlfs-guitest-", ".db");
		tempDb.deleteOnExit();
		var key=HotWalletEntry.create(AKeyPair.generate(),"test");
		KeyRing.get().add(key);
		DLFSBrowser browser=CompletableFuture.supplyAsync(()->new DLFSBrowser(tempDb,new UserAddressBook()),Async.EDT).get();
		try {
			CompletableFuture.runAsync(()->browser.setOwner(Identity.forKey(key.getPublicKey())),Async.EDT).get();
			assertTrue(browser.createDrive("demo"));
			DLFileSystem drive=browser.getDrive("demo");
			assertNotNull(drive);
			assertEquals(0,drive.getRoot().getNameCount());
		} finally {
			KeyRing.get().remove(key);
			browser.close();
		}
	}
	
	@Test
	public void testHackerTools() {
		GUITest.assumeGUI();
		
		try (HackerTools tools=new HackerTools()) {
			assertNotNull(tools.tabs);
		}
	}

	@Test
	public void testClientTools() {
		GUITest.assumeGUI();

		// Closing the client leaves the shared connection open: the caller owns it
		try (REPLClient client=new REPLClient(CONVEX)) {
			assertNotNull(client.tabs);
		}
	}
}
