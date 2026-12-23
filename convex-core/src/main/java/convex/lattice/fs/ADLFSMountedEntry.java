package convex.lattice.fs;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.NotDirectoryException;
import java.nio.file.ProviderMismatchException;
import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Path;
import convex.lattice.cursor.AForkableCursor;

/**
 * A live name in a drive, including the drive root. Binding reads no directory
 * and retains no snapshot. After a move the old name can be absent or reused.
 * Resolve on the draft inside a drive transaction so all edits share its cursor.
 *
 * <p>Domain edits use the same path operations as NIO. Direct node writes would
 * bypass parent timestamps, validation and the drive's blob persister. Streaming
 * keeps checked IO errors. Other edits wrap them in UncheckedIOException for
 * transaction callbacks.</p>
 */
public abstract class ADLFSMountedEntry<V extends ACell> extends DLFSEntryComponent<V> {
	protected ADLFSMountedEntry(AForkableCursor<V> storage,Function<V,? extends DLFSSnapshot> projection) {
		super(storage,projection);
	}

	public abstract DLPath path();
	protected abstract ADLFSDrive<?> drive();

	@Override public boolean isReadOnly() { return path().getFileSystem().isReadOnly(); }

	/** Look up an existing live name. Use resolve to bind without a lookup. */
	@Override public ADLFSMountedEntry<?> child(AString name) {
		var child=resolve(name);
		try {
			return child.exists()?child:null;
		} catch (UncheckedIOException e) {
			// Bulk lookup through a virtual file reports the NIO traversal error.
			if (e.getCause() instanceof NotDirectoryException) return null;
			throw e;
		}
	}

	/** Resolve a filesystem path, including relative navigation. */
	public ADLFSMountedEntry<?> resolve(String name) {
		return resolve(path().getFileSystem().getPath(name));
	}

	public ADLFSMountedEntry<?> resolve(DLPath other) {
		var base=path();
		if (base.getFileSystem()!=other.getFileSystem()) throw new ProviderMismatchException();
		var target=((DLPath)base.resolve(other)).absoluteNormal();
		if (target.getNameCount()==0) return drive();
		return target.equals(base)?this:new Bound(drive(),target);
	}

	@Override public ADLFSMountedEntry<?> resolve(AString... segments) {
		return resolve(segments,0,segments.length);
	}

	@Override public ADLFSMountedEntry<?> resolve(Path request) {
		return (ADLFSMountedEntry<?>)super.resolve(request);
	}

	@Override public ADLFSMountedEntry<?> resolve(AString[] segments,int start,int end) {
		Objects.checkFromToIndex(start,end,segments.length);
		if (start==end) return this;
		return new Bound(drive(),path().appendNames(segments,start,end));
	}

	/** Create or replace one file atomically. For large inputs use write or newWriter. */
	@Override public void setData(ABlob data) {
		try { path().getFileSystem().install(path(),Objects.requireNonNull(data),DLFSCondition.ANY); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	/** Stream once and install on success. Keep one-shot input outside retryable callbacks. */
	@Override public void write(InputStream in) throws IOException {
		path().getFileSystem().write(path(),in,DLFSCondition.ANY);
	}

	/** Use the drive's incremental persister. Commit explicitly to install the completed file. */
	@Override public DLFileWriter newWriter(DLFSCondition condition) {
		return path().getFileSystem().newWriter(path(),condition);
	}

	@Override public void setMetadata(ACell metadata) {
		try { path().getFileSystem().setMetadata(path(),metadata); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	@Override public ADLFSMountedEntry<?> createFile(String name) {
		var child=resolve(name);
		try { path().getFileSystem().createFile(child.path()); }
		catch (IOException e) { throw new UncheckedIOException(e); }
		return child;
	}

	@Override public ADLFSMountedEntry<?> createDirectory(String name) {
		var child=resolve(name);
		try { path().getFileSystem().createDirectory(child.path(),null); }
		catch (IOException e) { throw new UncheckedIOException(e); }
		return child;
	}

	@Override public void delete() {
		try { path().getFileSystem().delete(path()); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	@Override public void move(String from,String to) {
		var fs=path().getFileSystem();
		try { fs.move((DLPath)path().resolve(from),(DLPath)path().resolve(to)); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	private static final class Bound extends ADLFSMountedEntry<AVector<ACell>> {
		private final ADLFSDrive<?> drive;
		private final DLPath path;

		Bound(ADLFSDrive<?> drive,DLPath path) {
			super(drive.entryCursor(path),DLFSEntry::of);
			this.drive=drive;
			this.path=path;
		}

		@Override protected ADLFSDrive<?> drive() { return drive; }
		@Override public DLPath path() { return path; }

		// Virtual directories can be arbitrarily large. Neither lookup nor a
		// presence test should ask the component cursor to materialise a node.
		@Override public DLFSSnapshot snapshot() {
			try { return path.getFileSystem().entry(path); }
			catch (IOException e) { throw new UncheckedIOException(e); }
		}

		// Refuse before reading storage, which could materialise an entire virtual tree.
		@Override public DLFSEntryComponent<AVector<ACell>> snapshotComponent() {
			throw new UnsupportedOperationException("Use snapshot() for the entry or snapshotComponent() on the drive");
		}

		// A node alone cannot reconstruct the parent edit policy or its clock.
		@Override public ADLFSMountedEntry<AVector<ACell>> fork() {
			throw new UnsupportedOperationException("Fork the drive and resolve the path on it");
		}

		@Override public DLFSEntryComponent<AVector<ACell>> rebind(AForkableCursor<AVector<ACell>> cursor) {
			throw new UnsupportedOperationException("Rebind the drive and resolve the path on it");
		}
	}
}
