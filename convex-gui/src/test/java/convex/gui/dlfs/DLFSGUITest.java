package convex.gui.dlfs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.Component;
import java.awt.GraphicsEnvironment;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import javax.swing.JMenuItem;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blobs;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.store.MemoryStore;
import convex.core.util.JSON;
import convex.dlfs.DLFSRegion;
import convex.etch.EtchStore;
import convex.gui.identity.Identity;
import convex.gui.identity.Names;
import convex.gui.keys.KeyRing;
import convex.gui.node.TestNodes;
import convex.gui.node.UserDrives;
import convex.lattice.LatticeHost;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.DLFSProvider;
import convex.lattice.fs.DLFileSystem;
import convex.p2p.P2PNode;
import convex.p2p.P2PService;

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

	private static DLFSBrowser open(UserDrives drives) throws Exception {
		var opened=new AtomicReference<DLFSBrowser>();
		onEDT(() -> opened.set(new DLFSBrowser(drives,TestNodes.addressBook())));
		return opened.get();
	}

	private static void switchStore(DLFSBrowser browser,File store) throws Exception {
		onEDT(() -> {
			try {
				browser.switchStore(store);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		});
	}

	private static File newStore() throws IOException {
		File store=File.createTempFile("dlfs-guitest-",".db");
		store.deleteOnExit();
		return store;
	}

	/** Another program on this computer, which uses the browser's WebDAV server */
	private record Program(HttpClient client,DLFSBrowser browser) implements AutoCloseable {
		Program(DLFSBrowser browser) { this(HttpClient.newHttpClient(),browser); }

		/** Sends a request, with a destination for the methods that need one */
		HttpResponse<String> send(String method,String path,String body) throws Exception {
			return client.send(HttpRequest.newBuilder(URI.create(browser.getWebDAVUrl()+path))
				.header("Destination",browser.getWebDAVUrl()+path+"-2")
				.method(method,HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
		}

		int status(String method,String path) throws Exception { return send(method,path,"").statusCode(); }

		String callTool(String tool,AMap<AString,ACell> arguments) throws Exception {
			var call=Maps.of("jsonrpc","2.0","id",1,"method","tools/call","params",Maps.of("name",tool,"arguments",arguments));
			return client.send(HttpRequest.newBuilder(URI.create(browser.getWebDAVUrl()).resolve("/mcp"))
				.header("Content-Type","application/json")
				.POST(HttpRequest.BodyPublishers.ofString(JSON.print(call).toString())).build(),HttpResponse.BodyHandlers.ofString()).body();
		}

		@Override public void close() { client.close(); }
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
			}
			try (DLFSBrowser browser=open(store)) {
				// Until an owner is picked, whatever the store holds can be seen
				String shown="photos ("+Names.shortIdentifier(alice.identity().did())+")";
				assertEquals(List.of(shown),browser.listDrives());
				var drive=browser.getDrive(shown);
				assertTrue(Files.isDirectory(drive.getPath("/2026")));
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

	/** Browsers share the drives on the user's node, and any of them can look in a store file instead. */
	@Test public void testBrowsersShareTheUsersDrives() throws Exception {
		assumeFalse(GraphicsEnvironment.isHeadless());
		File store=newStore();
		try (P2PService service=TestNodes.service(); OwnerKey alice=new OwnerKey()) {
			UserDrives drives=TestNodes.drives(service.node());
			try (DLFSBrowser first=open(drives); DLFSBrowser second=open(drives); Program program=new Program(second)) {
				onEDT(() -> first.setOwner(alice.identity()));
				onEDT(() -> second.setOwner(alice.identity()));
				assertTrue(first.createDrive("photos"));
				assertEquals(List.of("photos"),second.listDrives());
				Files.writeString(second.getDrive("photos").getPath("/note.txt"),"kept");
				assertEquals("kept",Files.readString(first.getDrive("photos").getPath("/note.txt")));

				switchStore(second,store);
				assertEquals(List.of(),second.listDrives());
				assertEquals(404,program.status("GET","photos/note.txt"));
				assertTrue(second.createDrive("old"));
				assertEquals(List.of("photos"),first.listDrives());

				onEDT(() -> second.showPlace(drives.local()));
				assertEquals(List.of("photos"),second.listDrives());
				assertEquals("kept",program.send("GET","photos/note.txt","").body());
			}
			try (DLFSBrowser browser=open(store)) {
				onEDT(() -> browser.setOwner(alice.identity()));
				assertEquals(List.of("old"),browser.listDrives(),"saved when the browser left it");
			}
		}
	}

	/** A node with the :fs region offers its drives beside the local ones. One without it offers only those. */
	@Test public void testShowsTheNodesDrivesRegion() throws Exception {
		assumeFalse(GraphicsEnvironment.isHeadless());
		try (P2PNode node=TestNodes.nodeWithDrivesRegion(new MemoryStore()); OwnerKey alice=new OwnerKey();
				P2PService plain=TestNodes.service()) {
			UserDrives drives=TestNodes.drives(node);
			try (DLFSBrowser browser=open(drives); DLFSBrowser other=open(TestNodes.drives(plain.node()));
					Program program=new Program(browser)) {
				assertEquals(List.of("Local Drives","Region Drives (:fs)","Open Store File..."),sources(browser));
				assertEquals(List.of("Local Drives","Open Store File..."),sources(other));

				onEDT(() -> browser.setOwner(alice.identity()));
				assertTrue(browser.createDrive("mine"));
				onEDT(() -> browser.showPlace(drives.region()));
				assertEquals(List.of(),browser.listDrives());
				assertTrue(browser.createDrive("regional"));
				Files.writeString(browser.getDrive("regional").getPath("/note.txt"),"kept");
				assertEquals("kept",program.send("GET","regional/note.txt","").body());

				onEDT(() -> browser.showPlace(drives.local()));
				assertEquals(List.of("mine"),browser.listDrives());
				assertEquals(404,program.status("GET","regional/note.txt"));
			}
		}
	}

	/** The File menu's choices of where to find drives, which come before its first separator. */
	private static List<String> sources(DLFSBrowser browser) throws Exception {
		var names=new ArrayList<String>();
		onEDT(() -> {
			for (Component item:browser.menuBar.getMenu(0).getMenuComponents()) {
				if (!(item instanceof JMenuItem source)) return;
				names.add(source.getText());
			}
		});
		return names;
	}

	/** A store can hold entries that are not an owner's signed drives. They are not shown, and stay as they are. */
	@Test public void testOpensStoreWithUnsignedDrives() throws Exception {
		assumeFalse(GraphicsEnvironment.isHeadless());
		File store=newStore();
		try (OwnerKey alice=new OwnerKey(); OwnerKey bob=new OwnerKey()) {
			AHashMap<AString,AVector<ACell>> photos=Maps.of("photos",DLFSNode.createDirectory(CVMLong.ONE));
			var unsigned=DLFSNode.createDirectory(CVMLong.ONE);
			var forged=alice.entry().getKeyPair().signData(photos);
			AHashMap<ACell,ACell> root=Maps.of(
				alice.entry().getPublicKey(),alice.entry().getKeyPair().signData(photos),
				"old",unsigned,
				bob.entry().getPublicKey(),forged);
			try (EtchStore etch=EtchStore.create(store)) {
				etch.setRootData(root);
			}

			String shown="photos ("+Names.shortIdentifier(alice.identity().did())+")";
			try (DLFSBrowser browser=open(store)) {
				assertEquals(List.of(shown),browser.listDrives());
				onEDT(() -> browser.setOwner(alice.identity()));
				assertTrue(browser.createDrive("music"));
			}
			try (EtchStore etch=EtchStore.create(store)) {
				AHashMap<ACell,ACell> saved=etch.getRootData();
				assertEquals(unsigned,saved.get(Strings.create("old")));
				assertEquals(forged,saved.get(bob.entry().getPublicKey()));
				assertNotEquals(root,saved);
			}
		}
	}

	/** Picking an owner unlocks nothing: their drives are shown, and nothing can change them. */
	@Test public void testLockedOwnersDrivesAreReadOnly() throws Exception {
		assumeFalse(GraphicsEnvironment.isHeadless());
		try (OwnerKey alice=new OwnerKey(); DLFSBrowser browser=open(newStore()); Program program=new Program(browser)) {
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
			onEDT(() -> browser.setProgramsMayWrite(true));
			assertEquals(403,program.status("MKCOL","photos/2026"),"there is no key to let other programs use");
			assertEquals(200,program.status("GET","photos/"));
		}
	}

	/** Other programs can read the drives shown and change nothing, even while the user can. */
	@Test public void testOtherProgramsOnlyRead() throws Exception {
		assumeFalse(GraphicsEnvironment.isHeadless());
		try (OwnerKey alice=new OwnerKey(); DLFSBrowser browser=open(newStore()); Program program=new Program(browser)) {
			onEDT(() -> browser.setOwner(alice.identity()));
			assertTrue(browser.createDrive("photos"));
			var drive=browser.getDrive("photos");
			Files.writeString(drive.getPath("/note.txt"),"kept");
			var before=drive.getRootHash();

			for (var write:List.of(
					List.of("PUT","photos/note.txt"),
					List.of("PUT","photos/new.txt"),
					List.of("MKCOL","photos/folder"),
					List.of("DELETE","photos/note.txt"),
					List.of("MOVE","photos/note.txt"),
					List.of("COPY","photos/note.txt"),
					List.of("MKCOL","music"),
					List.of("DELETE","photos"),
					List.of("MOVE","photos"))) {
				assertEquals(403,program.status(write.get(0),write.get(1)),write.toString());
			}
			assertTrue(program.callTool("dlfs_write",Maps.of("drive","photos","path","note.txt","content","changed")).contains("read-only"));
			assertTrue(program.callTool("dlfs_delete_drive",Maps.of("name","photos")).contains("read-only"));
			assertEquals(before,drive.getRootHash());
			assertEquals(List.of("photos"),browser.listDrives());

			// They read each change the user makes
			assertEquals("kept",program.send("GET","photos/note.txt","").body());
			Files.writeString(drive.getPath("/note.txt"),"changed");
			assertEquals("changed",program.send("GET","photos/note.txt","").body());
		}
	}

	/** Other programs can change the drives once the user lets them, until that use of the key ends. */
	@Test public void testOtherProgramsWriteOnlyWhileAllowed() throws Exception {
		assumeFalse(GraphicsEnvironment.isHeadless());
		File store=newStore();
		try (OwnerKey alice=new OwnerKey(); OwnerKey bob=new OwnerKey()) {
			try (DLFSBrowser browser=open(store); Program program=new Program(browser)) {
				onEDT(() -> browser.setOwner(alice.identity()));
				assertTrue(browser.createDrive("photos"));
				var drive=browser.getDrive("photos");
				assertEquals(403,program.status("PUT","photos/note.txt"));

				onEDT(() -> browser.setProgramsMayWrite(true));
				assertEquals(201,program.send("PUT","photos/note.txt","from a program").statusCode());
				assertEquals("from a program",Files.readString(drive.getPath("/note.txt")));
				assertTrue(program.callTool("dlfs_mkdir",Maps.of("drive","photos","path","2026")).contains("created"));
				assertTrue(Files.isDirectory(drive.getPath("/2026")));
				assertEquals(201,program.status("MKCOL","music"));
				assertEquals(List.of("music","photos"),browser.listDrives(),"a drive made by a program is the owner's");

				// Turned off, the same program's next write is refused, and the user can still edit
				onEDT(() -> browser.setProgramsMayWrite(false));
				assertEquals(403,program.status("PUT","photos/note.txt"));
				assertTrue(program.callTool("dlfs_mkdir",Maps.of("drive","photos","path","2027")).contains("read-only"));
				assertSame(drive,browser.getDrive("photos"));
				Files.createDirectory(drive.getPath("/2027"));

				// It does not outlast the owner, or no owner, or the store
				for (Identity next:Arrays.asList(bob.identity(),null)) {
					onEDT(() -> browser.setProgramsMayWrite(true));
					assertEquals(204,program.send("PUT","photos/note.txt","from a program").statusCode());
					onEDT(() -> browser.setOwner(next));
					assertEquals(403,program.status("MKCOL","videos"));
					onEDT(() -> browser.setOwner(alice.identity()));
					assertEquals(403,program.status("PUT","photos/note.txt"));
				}
				onEDT(() -> browser.setProgramsMayWrite(true));
				switchStore(browser,store);
				assertEquals(List.of("music","photos"),browser.listDrives());
				assertEquals(403,program.status("PUT","photos/note.txt"));
			}

			// What the program wrote is in the owner's slot, signed with their key
			try (EtchStore etch=EtchStore.create(store); var host=LatticeHost.open(DLFSRegion.LATTICE.zero(),etch)) {
				var signed=host.cursor().get().get(alice.entry().getPublicKey());
				assertEquals(alice.entry().getPublicKey(),signed.getAccountKey());
				assertTrue(signed.checkSignature());
				var drives=DLFSRegion.connect(host.cursor().readOnly(),null).drives(alice.entry().getPublicKey());
				assertEquals("from a program",Files.readString(drives.drive("photos").fileSystem().getPath("/note.txt")));
			}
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
