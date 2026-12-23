package convex.lattice.fs.impl;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryStream.Filter;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Cells;
import convex.core.data.Hash;
import convex.core.store.Persister;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSCondition;
import convex.lattice.fs.DLFSCorruptionException;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLFileSystem;
import convex.lattice.fs.DLPath;

/**
 * Reads a projected directory tree. Each lookup takes one snapshot at the
 * root. Only explicit node and hash requests materialise a virtual subtree.
 */
public final class ViewFileSystem extends DLFileSystem {
	private final Supplier<DLFSEntry> source;

	public ViewFileSystem(Supplier<DLFSEntry> source) {
		super(DLFS.provider(),null);
		this.source=Objects.requireNonNull(source);
	}

	@Override public boolean isReadOnly() { return true; }

	@Override public DLFSEntry entry(DLPath path) throws IOException {
		checkOpen();
		if (path.getFileSystem()!=this) throw new ProviderMismatchException();
		return lookup(capture(),path.toAbsolutePath().normalize());
	}

	private DLFSEntry capture() throws IOException {
		try {
			var entry=source.get();
			if (entry!=null && !entry.isDirectory()) throw new NotDirectoryException("/");
			return entry;
		} catch (UncheckedIOException e) {
			throw e.getCause();
		} catch (IllegalArgumentException e) {
			throw new DLFSCorruptionException("/",e.getMessage());
		}
	}

	private DLFSEntry lookup(DLFSEntry entry,DLPath absolute) throws IOException {
		try {
			for (int i=0;entry!=null && i<absolute.getNameCount();i++) {
				if (!entry.isDirectory()) throw new NotDirectoryException(absolute.toString());
				entry=entry.child(absolute.getCVMName(i));
			}
			return entry;
		} catch (UncheckedIOException e) {
			throw e.getCause();
		} catch (IllegalArgumentException e) {
			throw new DLFSCorruptionException(absolute.toString(),e.getMessage());
		}
	}

	@Override protected boolean isSameFile(DLPath first,DLPath second) throws IOException {
		if (second.getFileSystem()!=this) return super.isSameFile(first,second);
		var root=capture();
		var a=first.toAbsolutePath().normalize();
		var b=second.toAbsolutePath().normalize();
		var left=lookup(root,a);
		if (left==null) throw new NoSuchFileException(first.toString());
		if (a.equals(b)) return true;
		var right=lookup(root,b);
		if (right==null) throw new NoSuchFileException(second.toString());
		Object key=left.identity();
		return key!=null && key.equals(right.identity());
	}

	private DLFSEntry require(DLPath path) throws IOException {
		var entry=entry(path);
		if (entry==null) throw new NoSuchFileException(path.toString());
		return entry;
	}

	@Override public AVector<ACell> getNode(DLPath path) throws IOException {
		var entry=entry(path);
		try {
			return entry==null?null:entry.snapshot();
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
	}

	@Override public Hash getRootHash() {
		try {
			return Cells.getHash(require(root).snapshot());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	@Override public DLFSFileAttributes getFileAttributes(DLPath path) throws IOException {
		return new DLFSFileAttributes(require(path));
	}

	@Override protected void checkAccess(DLPath path) throws IOException { require(path); }

	@Override protected DLDirectoryStream newDirectoryStream(DLPath path,Filter<? super Path> filter) throws IOException {
		var entry=require(path);
		if (!entry.isDirectory()) throw new NotDirectoryException(path.toString());
		return DLDirectoryStream.listing(path,entry.names(),filter);
	}

	@Override public SeekableByteChannel newByteChannel(DLPath path,Set<? extends OpenOption> options,
			FileAttribute<?>[] attrs) throws IOException {
		checkOpen();
		for (OpenOption option:options) {
			if (option!=StandardOpenOption.READ && option!=java.nio.file.LinkOption.NOFOLLOW_LINKS) throw readOnly();
		}
		ABlob data=require(path).data();
		if (data==null) throw new FileSystemException(path.toString(),null,"Is a directory");
		return DLFileChannel.snapshot(path,data);
	}

	/** A detached writable copy requires an explicit snapshot of the visible tree. */
	@Override public DLFSLocal clone() {
		try {
			return new DLFSLocal(provider(),null,require(root).snapshot());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private ReadOnlyFileSystemException readOnly() {
		checkOpen();
		return new ReadOnlyFileSystemException();
	}

	@Override public void sync() { checkOpen(); }
	@Override public DLFileSystem fork() { throw readOnly(); }
	@Override protected Persister getContentPersister() { throw readOnly(); }
	@Override public void merge(AVector<ACell> other) { throw readOnly(); }
	@Override public void delete(DLPath path) { throw readOnly(); }
	@Override public void move(DLPath src,DLPath dst) { throw readOnly(); }
	@Override public void copy(DLPath src,DLPath dst,boolean recursive) { throw readOnly(); }
	@Override public void setTimes(DLPath path,FileTime modified,FileTime accessed,FileTime created) { throw readOnly(); }
	@Override public AVector<ACell> createFile(DLPath path) { throw readOnly(); }
	@Override protected DLPath createDirectory(DLPath path,FileAttribute<?>[] attrs) { throw readOnly(); }
	@Override public AVector<ACell> updateNode(DLPath path,AVector<ACell> node) { throw readOnly(); }
	@Override public AVector<ACell> install(DLPath path,ABlob content,DLFSCondition condition) { throw readOnly(); }
}
