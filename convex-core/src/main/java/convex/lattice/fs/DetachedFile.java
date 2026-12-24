package convex.lattice.fs;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.Objects;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.util.BlobOutputStream;
import convex.core.util.Utils;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.MissingValueException;

/**
 * A CAD028 file in its own working cursor. There is no parent to timestamp,
 * rename or delete from. An absent fork can acquire its first value by writing.
 */
final class DetachedFile extends DLFSEntryComponent<AVector<ACell>> {
	DetachedFile(AForkableCursor<AVector<ACell>> cursor) { super(cursor,DLFSEntry::of); }

	@Override public boolean isReadOnly() { return storage.isReadOnly(); }
	@Override public DetachedFile rebind(AForkableCursor<AVector<ACell>> cursor) { return new DetachedFile(cursor); }

	@Override public void setMetadata(ACell metadata) {
		var time=Utils.getCurrentTimestampCell();
		storage.updateAndGet(file -> {
			if (file==null) throw new MissingValueException();
			return DLFSNode.withMetadata(file,metadata,time);
		});
	}

	@Override public void setData(ABlob data) {
		install(Objects.requireNonNull(data),DLFSCondition.ANY);
	}

	private AVector<ACell> install(ABlob data,DLFSCondition condition) {
		var time=Utils.getCurrentTimestampCell();
		return storage.getAndUpdate(file -> {
			if (!condition.test(file)) throw new UncheckedIOException(new ConditionFailedException(null,file==null));
			return DLFSNode.withData(file,data,time);
		});
	}

	@Override public DLFileWriter newWriter(DLFSCondition condition) {
		if (isReadOnly()) throw new ReadOnlyFileSystemException();
		return new DLFileWriter(BlobOutputStream.create(null),data -> {
			try { return install(data,condition); }
			catch (UncheckedIOException e) { throw e.getCause(); }
		});
	}

	@Override public void write(InputStream input) throws IOException {
		try (var writer=newWriter(DLFSCondition.ANY)) {
			input.transferTo(writer);
			writer.commit();
		}
	}

	@Override protected AVector<ACell> reconcile(AVector<ACell> own,AVector<ACell> other) {
		return DLFSLattice.INSTANCE.merge(own,other);
	}
}
