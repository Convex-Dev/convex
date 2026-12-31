package convex.gui.dlfs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.GraphicsEnvironment;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.Blobs;
import convex.gui.identity.Identity;
import convex.gui.identity.Names;
import convex.gui.keys.KeyRing;
import convex.gui.node.TestNodes;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSProvider;
import convex.lattice.fs.DLFileSystem;

public class DLFSGUITest {

	@Test public void testDLFSPanel() throws Exception {
		assumeFalse(GraphicsEnvironment.isHeadless());

		DLFSProvider provider=DLFS.provider();
		try (DLFileSystem fs=provider.newFileSystem(new URI("dlfs-test"),null)) {
			DLFSPanel pan=new DLFSPanel(fs);
			try {
				assertSame(fs,pan.getFileSystem());
			} finally {
				pan.close();
			}
		}

	}

	/** One of the user's keys, in the key ring until closed */
	private record OwnerKey(HotWalletEntry entry) implements AutoCloseable {
		OwnerKey() {
			this(HotWalletEntry.create(AKeyPair.generate(),"test"));
			KeyRing.get().add(entry);
		}
		Identity identity() { return Identity.forKey(entry.getPublicKey()); }
		@Override public void close() { KeyRing.get().remove(entry); }
	}

	private static void onEDT(Runnable work) throws Exception {
		SwingUtilities.invokeAndWait(work);
	}

	private static DLFSBrowser open(File store) throws Exception {
		var opened=new AtomicReference<DLFSBrowser>();
		onEDT(() -> opened.set(new DLFSBrowser(store,TestNodes.addressBook())));
		return opened.get();
	}

	private static File newStore() throws IOException {
		File store=File.createTempFile("dlfs-guitest-",".db");
		store.deleteOnExit();
		return store;
	}

	private static int webDAV(DLFSBrowser browser,String method,String path) throws Exception {
		try (var client=HttpClient.newHttpClient()) {
			return client.send(HttpRequest.newBuilder(URI.create(browser.getWebDAVUrl()+path))
				.method(method,HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding()).statusCode();
		}
	}

	/** Drives belong to the key the user picked, so the next browser can open them again. */
	@Test public void testDrivesOutliveTheBrowserThatMadeThem() throws Exception {
		assumeFalse(GraphicsEnvironment.isHeadless());
		File store=newStore();
		try (OwnerKey alice=new OwnerKey(); OwnerKey bob=new OwnerKey()) {
			try (DLFSBrowser browser=open(store)) {
				assertEquals(List.of(),browser.listDrives(),"opening a store creates nothing in it");
				assertFalse(browser.isEditable());
				assertFalse(browser.createDrive("photos"),"no owner to sign for it");

				onEDT(() -> browser.setOwner(alice.identity()));
				assertTrue(browser.isEditable());
				assertTrue(browser.createDrive("photos"));
				Files.createDirectory(browser.getDrive("photos").getPath("/2026"));
				assertEquals(201,webDAV(browser,"MKCOL","photos/2027"),"WebDAV writes as the owner too");
			}
			try (DLFSBrowser browser=open(store)) {
				// Until an owner is picked, whatever the store holds can be seen
				String shown="photos ("+Names.shortIdentifier(alice.identity().did())+")";
				assertEquals(List.of(shown),browser.listDrives());
				var drive=browser.getDrive(shown);
				assertTrue(Files.isDirectory(drive.getPath("/2026")) && Files.isDirectory(drive.getPath("/2027")));
				assertTrue(drive.isReadOnly());
				assertThrows(UnsupportedOperationException.class,() -> Files.createDirectory(drive.getPath("/2028")));
				assertFalse(browser.deleteDrive(shown));

				onEDT(() -> browser.setOwner(bob.identity()));
				assertEquals(List.of(),browser.listDrives());
				onEDT(() -> browser.setOwner(alice.identity()));
				assertEquals(List.of("photos"),browser.listDrives());
				Files.createDirectory(browser.getDrive("photos").getPath("/2028"));
				assertTrue(browser.deleteDrive("photos"));
			}
		}
	}

	/** Picking an owner unlocks nothing: their drives are shown, and nothing can change them. */
	@Test public void testLockedOwnersDrivesAreReadOnly() throws Exception {
		assumeFalse(GraphicsEnvironment.isHeadless());
		try (OwnerKey alice=new OwnerKey(); DLFSBrowser browser=open(newStore())) {
			onEDT(() -> browser.setOwner(alice.identity()));
			assertTrue(browser.createDrive("photos"));
			alice.entry().lock("secret".toCharArray());
			onEDT(() -> browser.setOwner(null));
			onEDT(() -> browser.setOwner(alice.identity()));

			assertTrue(alice.entry().isLocked());
			assertEquals(List.of("photos"),browser.listDrives());
			assertFalse(browser.isEditable());
			assertTrue(browser.getDrive("photos").isReadOnly());
			assertFalse(browser.createDrive("music"));
			assertFalse(browser.deleteDrive("photos"));
			assertEquals(403,webDAV(browser,"MKCOL","photos/2026"));
			assertEquals(200,webDAV(browser,"GET","photos/"));
		}
	}

	/** A store that cannot be opened leaves the browser serving its previous store (#777). */
	@Test public void testFailedStoreSwitchRestoresPreviousStore() throws Exception {
		assumeFalse(GraphicsEnvironment.isHeadless());

		File good=File.createTempFile("dlfs-guitest-",".db");
		good.deleteOnExit();
		File bad=File.createTempFile("dlfs-guitest-bad-",".db");
		bad.deleteOnExit();
		Files.write(bad.toPath(),Blobs.createRandom(10000).getBytes());

		DLFSBrowser browser=open(good);
		try (OwnerKey alice=new OwnerKey()) {
			onEDT(() -> browser.setOwner(alice.identity()));
			assertTrue(browser.createDrive("demo"));
			AtomicReference<Throwable> failure=new AtomicReference<>();
			SwingUtilities.invokeAndWait(() -> {
				try {
					browser.switchStore(bad);
				} catch (Throwable e) {
					failure.set(e);
				}
			});
			assertInstanceOf(IOException.class,failure.get());
			assertNotNull(browser.getDrive("demo"),"the previous store's drives are served again");
			assertNotNull(browser.getWebDAVUrl(),"WebDAV is restarted after a failed switch");
		} finally {
			browser.close();
		}
	}

}
