package convex.gui.dlfs;

import java.io.File;
import java.io.IOException;
import java.nio.channels.OverlappingFileLockException;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.SignedData;
import convex.core.store.Persister;
import convex.core.util.FileUtils;
import convex.dlfs.DLFSRegion;
import convex.etch.EtchStore;
import convex.gui.node.UserDrives;
import convex.lattice.LatticeHost;
import convex.lattice.cursor.AForkableCursor;

/**
 * Where a DLFS browser finds drives: the user's own, or those in a store file. Edits made
 * through the cursor are saved.
 *
 * @param cursor every owner's signed drives, live
 * @param persister writes to the store that holds the drives
 * @param description where the drives are, in words for the user
 * @param file store file, or null for the user's own drives
 * @param release ends the browser's use of the drives
 */
record DriveSource(AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor,
		Persister persister,String description,File file,Runnable release) implements AutoCloseable {
	private static final Logger log=LoggerFactory.getLogger(DriveSource.class);

	/** The user's own drives in one place, which the desktop's node keeps and saves. */
	static DriveSource of(UserDrives.Place place) {
		return new DriveSource(place.cursor(),place.persister(),place.description(),null,() -> {});
	}

	/**
	 * The drives in a store file, creating it if absent. They are retained every second
	 * and written to disk every 30 seconds, and saved in full on close.
	 *
	 * @throws IOException if the file cannot be opened, as when it is in use
	 */
	static DriveSource open(File file) throws IOException {
		EtchStore store;
		try {
			store=EtchStore.create(FileUtils.ensureFilePath(file));
		} catch (OverlappingFileLockException e) {
			throw new IOException("Store is already in use: "+file,e);
		}
		try {
			var host=LatticeHost.open(DLFSRegion.LATTICE.zero(),store);
			// Drives write straight into the host root, so there is no application sync
			host.autoSync(Duration.ofSeconds(1)).failure()
				.thenAcceptAsync(error -> log.warn("DLFS store sync failed",error));
			host.autoFlush(Duration.ofSeconds(30)).failure()
				.thenAcceptAsync(error -> log.warn("DLFS store flush failed",error));
			return new DriveSource(host.cursor(),host::persist,file.getAbsolutePath(),file,() -> {
				try (store; host) {
					// Closing the host saves
				} catch (IOException e) {
					log.warn("Unable to save DLFS store {}",file,e);
				}
			});
		} catch (IOException | RuntimeException e) {
			store.close();
			throw e;
		}
	}

	@Override public void close() { release.run(); }
}
