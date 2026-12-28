package convex.lattice.fs;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.NotDirectoryException;
import java.nio.file.ProviderMismatchException;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Path;
import convex.core.data.util.BlobOutputStream;
import convex.lattice.Watch;
import convex.lattice.cursor.AForkableCursor;

/**
 * A live name in a drive, including the drive root. Binding reads no directory
 * and retains no snapshot. After a move the old name can be absent or reused.
 * Resolve on the draft inside a drive transaction so all edits share its cursor.
 *
 * <p>NIO adapts the same directory operations used here. Direct node writes would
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

	@Override public boolean isReadOnly() { return drive().isReadOnly(); }

	/**
	 * Experimental. Observe immediate child changes at this logical path without an initial listing.
	 * The registration follows the path across removal and recreation until closed.
	 * As with component watches, callbacks run on the committing thread and concurrent
	 * commits may deliver concurrently or out of order. Keep callbacks short.
	 */
	public Watch watchChanges(Consumer<DLFSChange> listener) {
		drive().checkOpen();
		return drive().directory().watchDirectory(path(),Objects.requireNonNull(listener));
	}

	private ADLFSDrive<?> directoryForEdit() {
		drive().checkOpen();
		return drive().directory();
	}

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
		drive().checkOpen();
		return bind(path().resolve(name).absoluteNormal());
	}

	public ADLFSMountedEntry<?> resolve(DLPath other) {
		var base=path();
		drive().checkOpen();
		if (!base.sameMount(other)) throw new ProviderMismatchException();
		return bind(((DLPath)base.resolve(other)).absoluteNormal());
	}

	private ADLFSMountedEntry<?> bind(DLPath target) {
		if (target.getNameCount()==0) return drive();
		return target.equals(path())?this:new Bound(drive(),target);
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
		drive().checkOpen();
		return new Bound(drive(),path().appendNames(segments,start,end));
	}

	/** Create or replace one file atomically. For large inputs use write or newWriter. */
	@Override public void setData(ABlob data) {
		try { directoryForEdit().install(path(),Objects.requireNonNull(data),DLFSCondition.ANY); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	/** Stream once and install on success. Keep one-shot input outside retryable callbacks. */
	@Override public void write(InputStream in) throws IOException {
		try (var writer=newWriter(DLFSCondition.ANY)) {
			in.transferTo(writer);
			writer.commit();
		}
	}

	/** Use the drive's incremental persister. Commit explicitly to install the completed file. */
	@Override public DLFileWriter newWriter(DLFSCondition condition) {
		var directory=directoryForEdit();
		if (directory.isReadOnly()) throw new ReadOnlyFileSystemException();
		// The unfinished blob is outside the cursor. Persist branches as they
		// grow, then recheck the binding's lifetime when publishing the file.
		return new DLFileWriter(BlobOutputStream.create(directory.contentPersister()),data -> {
			drive().checkOpen();
			return directory.install(path(),data,condition);
		});
	}

	@Override public void setMetadata(ACell metadata) {
		try { directoryForEdit().setMetadata(path(),metadata); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	@Override public ADLFSMountedEntry<?> createFile(String name) {
		var child=resolve(name);
		try { directoryForEdit().createFile(child.path()); }
		catch (IOException e) { throw new UncheckedIOException(e); }
		return child;
	}

	@Override public ADLFSMountedEntry<?> createDirectory(String name) {
		var child=resolve(name);
		try { directoryForEdit().createDirectory(child.path()); }
		catch (IOException e) { throw new UncheckedIOException(e); }
		return child;
	}

	@Override public void delete() {
		try { directoryForEdit().delete(path()); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	@Override public void move(String from,String to) {
		try { directoryForEdit().move(path().resolve(from).absoluteNormal(),path().resolve(to).absoluteNormal(),false); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	private static final class Bound extends ADLFSMountedEntry<AVector<ACell>> {
		private final ADLFSDrive<?> drive;
		private final DLPath path;

		Bound(ADLFSDrive<?> drive,DLPath path) {
			super(drive.directory().entryCursor(path),DLFSEntry::of);
			this.drive=drive;
			this.path=path;
		}

		@Override protected ADLFSDrive<?> drive() { return drive; }
		@Override public DLPath path() { return path; }

		// Virtual directories can be arbitrarily large. Neither lookup nor a
		// presence test should ask the component cursor to materialise a node.
		@Override public DLFSSnapshot entry() {
			drive.checkOpen();
			try { return drive.directory().lookup(path); }
			catch (IOException e) { throw new UncheckedIOException(e); }
		}

		@Override public DLFSEntryComponent<AVector<ACell>> snapshot() {
			return capture(entry());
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
