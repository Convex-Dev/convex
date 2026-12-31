package convex.gui.node;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.util.ConfigUtils;
import convex.core.util.FileUtils;
import convex.core.util.JSON;

/**
 * The settings the application's node starts with, which the user can also change from
 * its windows. They hold the node's key, so a file is readable only by its owner and is
 * replaced as a whole: a failed change leaves the previous settings. A change writes
 * the file afresh, without any comments it had. Safe to use from any thread.
 */
final class NodeSettings {
	private final File file;
	/** Settings without a file. Guarded by this. */
	private AMap<AString,ACell> held=Maps.empty();

	/** Settings kept in a file, or in memory if it is null. */
	NodeSettings(File file) {
		this.file=file;
	}

	/** Whether there are any settings yet. */
	synchronized boolean exist() {
		return file==null || file.exists();
	}

	synchronized AMap<AString,ACell> read() throws IOException {
		if (file==null) return held;
		// Closed after reading: Windows does not replace a file that is open
		try (var in=new FileInputStream(file)) {
			return ConfigUtils.readConfig(in);
		}
	}

	/** Changes the settings, creating them if there are none. */
	synchronized void change(UnaryOperator<AMap<AString,ACell>> change) throws IOException {
		AMap<AString,ACell> settings=change.apply(exist()?read():Maps.empty());
		if (file==null) held=settings;
		else write(settings);
	}

	private void write(AMap<AString,ACell> settings) throws IOException {
		Path target=FileUtils.ensureFilePath(file).toPath().toAbsolutePath();
		// A temporary file is its owner's alone, where the file system has such permissions
		Path temp=Files.createTempFile(target.getParent(),file.getName()+".",".tmp");
		try {
			Files.writeString(temp,JSON.toStringPretty(settings)+"\n");
			Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(temp);
		}
	}
}
