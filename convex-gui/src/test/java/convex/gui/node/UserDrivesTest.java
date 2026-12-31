package convex.gui.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.lang.RT;
import convex.core.store.MemoryStore;
import convex.core.util.Utils;
import convex.dlfs.DLFSDrives;
import convex.dlfs.DLFSRegion;
import convex.lattice.LatticeHost;
import convex.lattice.LocalLattice;

/** The desktop's node keeps the user's drives and saves them. */
public class UserDrivesTest {
	private static final AKeyPair ALICE=AKeyPair.generate();

	private static DLFSDrives alicesDrives(UserDrives.Place place) {
		return DLFSRegion.connect(place.cursor(),place.persister(),null,Utils::getCurrentTimestampCell)
			.drives(ALICE.getAccountKey(),ALICE::signData);
	}

	@Test void editsAreSavedTogetherSoonAfterTheyAreMade() throws Exception {
		try (var service=TestNodes.service()) {
			LatticeHost<?> host=service.node().getNodeServer().getHost();
			Queue<Runnable> saves=new ArrayDeque<>();
			var alices=alicesDrives(new UserDrives(service.node(),saves::add).local());
			assertTrue(saves.isEmpty());

			var files=alices.createDrive("photos").fileSystem();
			Files.writeString(files.getPath("/note.txt"),"kept");
			assertEquals(1,saves.size(),"one save for every edit so far");
			var before=host.value();
			saves.remove().run();
			assertFalse(before.equals(host.value()));
			assertEquals(host.value(),host.retained().value());
			assertTrue(saves.isEmpty(),"saving is not an edit");

			Files.writeString(files.getPath("/note.txt"),"changed");
			assertEquals(1,saves.size());
			saves.remove().run();
			assertEquals("changed",Files.readString(files.getPath("/note.txt")));

			Files.writeString(files.getPath("/note.txt"),"as it closes");
			service.close();
			var closed=host.value();
			saves.remove().run(); // too late, and harmless
			assertEquals(closed,host.value());
		}
	}

	/** A node with the :fs region keeps drives there too, apart from the local ones, with one save for both. */
	@Test void drivesStayInThePlaceTheyWereMade() throws Exception {
		var store=new MemoryStore();
		try (var node=TestNodes.nodeWithDrivesRegion(store); var host=node.getNodeServer().getHost()) {
			Queue<Runnable> saves=new ArrayDeque<>();
			var drives=new UserDrives(node,saves::add);
			assertEquals(List.of(),alicesDrives(drives.region()).driveNames());
			alicesDrives(drives.local()).createDrive("mine");
			var files=alicesDrives(drives.region()).createDrive("regional").fileSystem();
			Files.writeString(files.getPath("/note.txt"),"kept");
			assertEquals(1,saves.size());
			saves.remove().run();
			assertEquals(host.value(),host.retained().value());
			assertTrue(saves.isEmpty(),"saving is not an edit");
		}
		try (var node=TestNodes.nodeWithDrivesRegion(store); var host=node.getNodeServer().getHost()) {
			var drives=new UserDrives(node);
			assertEquals(List.of("mine"),alicesDrives(drives.local()).driveNames());
			assertEquals(List.of("regional"),alicesDrives(drives.region()).driveNames());
			var files=alicesDrives(drives.region()).drive("regional").fileSystem();
			assertEquals("kept",Files.readString(files.getPath("/note.txt")));
		}
	}

	@Test void aNodeWithoutTheRegionKeepsLocalDrivesOnly() throws Exception {
		try (var service=TestNodes.service()) {
			var drives=new UserDrives(service.node());
			assertNotNull(drives.local());
			assertNull(drives.region());
		}
	}

	/** (NEVER: Windows can hold a closed store's mapping until GC.) */
	@Test void localDrivesOutliveTheNodeAndAreNotPublished(@TempDir(cleanup=CleanupMode.NEVER) File folder) throws Exception {
		String note="a private note ".repeat(100);
		try (var app=AppNode.inFolder(folder)) {
			assertNull(app.drives());
			app.start().get(10,TimeUnit.SECONDS);
			var files=alicesDrives(app.drives().local()).createDrive("photos").fileSystem();
			Files.writeString(files.getPath("/note.txt"),note);
		}
		try (var app=AppNode.inFolder(folder)) {
			var node=app.start().get(10,TimeUnit.SECONDS);
			var files=alicesDrives(app.drives().local()).drive("photos").fileSystem();
			assertEquals(note,Files.readString(files.getPath("/note.txt")));

			// Only in the node's local slot, which it does not publish
			ACell root=node.getNodeServer().getHost().value();
			assertNotNull(RT.getIn(root,LocalLattice.KEY_LOCAL,node.getNodeKey()));
			assertNull(RT.getIn(root,Keywords.FS));
		}
	}
}
