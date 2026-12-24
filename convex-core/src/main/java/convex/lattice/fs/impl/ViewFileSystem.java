package convex.lattice.fs.impl;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.util.Objects;
import java.util.function.Supplier;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.store.Persister;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSCondition;
import convex.lattice.fs.DLFSCorruptionException;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLFSSnapshot;
import convex.lattice.fs.DLFileSystem;
import convex.lattice.fs.DLPath;

/**
 * Reads a projected directory tree. Each lookup takes one snapshot at the
 * root. Only node and hash requests and copies materialise a virtual subtree.
 */
public final class ViewFileSystem extends DLFileSystem {
	private final Supplier<? extends DLFSEntry> source;

	public ViewFileSystem(Supplier<? extends DLFSEntry> source) {
		super(DLFS.provider(),null);
		this.source=Objects.requireNonNull(source);
	}

	@Override public boolean isReadOnly() { return true; }

	@Override protected DLFSSnapshot resolveEntry(DLPath path) throws IOException {
		return lookup(capture(),path);
	}

	private DLFSSnapshot capture() throws IOException {
		try {
			var current=source.get();
			var entry=current==null?null:current.entry();
			if (entry!=null && !entry.isDirectory()) throw new NotDirectoryException("/");
			return entry;
		} catch (UncheckedIOException e) {
			throw e.getCause();
		} catch (IllegalArgumentException e) {
			throw new DLFSCorruptionException("/",e.getMessage());
		}
	}

	private DLFSSnapshot lookup(DLFSSnapshot entry,DLPath absolute) throws IOException {
		try {
			return entry==null?null:entry.resolve(absolute,0);
		} catch (UncheckedIOException e) {
			throw e.getCause();
		} catch (IllegalArgumentException e) {
			throw new DLFSCorruptionException(absolute.toString(),e.getMessage());
		}
	}

	@Override protected boolean isSameFile(DLPath first,DLPath second) throws IOException {
		if (second.getFileSystem()!=this) return super.isSameFile(first,second);
		var root=capture();
		var a=lookupPath(first);
		var b=lookupPath(second);
		var left=lookup(root,a);
		if (left==null) throw new NoSuchFileException(first.toString());
		if (a.equals(b)) return true;
		var right=lookup(root,b);
		if (right==null) throw new NoSuchFileException(second.toString());
		Object key=left.identity();
		return key!=null && key.equals(right.identity());
	}

	@Override public AVector<ACell> getNode(DLPath path) throws IOException {
		var entry=entry(path);
		try {
			return entry==null?null:entry.toNode();
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
	}

	/** A detached writable copy materialises the visible tree. */
	@Override public DLFSLocal clone() {
		try {
			return new DLFSLocal(provider(),null,requireEntry(root).toNode());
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
	@Override public void copy(DLPath src,DLPath dst,boolean recursive) throws IOException {
		copy(src,dst,recursive,false);
	}

	@Override public void copy(DLPath src,DLPath dst,boolean recursive,boolean replaceExisting) throws IOException {
		copy(src,dst,recursive,replaceExisting,false);
	}

	/** Copies out to a writable drive. The copy reads one version of this view. */
	@Override public void copy(DLPath src,DLPath dst,boolean recursive,boolean replaceExisting,boolean copyAttributes) throws IOException {
		if (dst.getFileSystem().isReadOnly()) throw readOnly();
		var entry=requireEntry(src);
		var target=dst.toAbsolutePath().normalize();
		if (target.getNameCount()==0) throw new FileAlreadyExistsException(dst.toString());
		if (!(target.getFileSystem() instanceof DLFSLocal destination)) {
			throw new FileSystemException(src.toString(),dst.toString(),"Unsupported DLFS destination implementation");
		}
		// Before rendering, which can be expensive for a virtual entry
		destination.checkReceive(target,replaceExisting);
		AVector<ACell> node;
		try {
			node=copyNode(entry,recursive);
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
		// A view does not know which stores its entries read from
		destination.receive(target,node,replaceExisting,copyAttributes,true);
	}

	@Override public void setTimes(DLPath path,FileTime modified,FileTime accessed,FileTime created) { throw readOnly(); }
	@Override public void setMetadata(DLPath path,ACell metadata) { throw readOnly(); }
	@Override public AVector<ACell> createFile(DLPath path) { throw readOnly(); }
	@Override protected DLPath createDirectory(DLPath path,FileAttribute<?>[] attrs) { throw readOnly(); }
	@Override public AVector<ACell> updateNode(DLPath path,AVector<ACell> node) { throw readOnly(); }
	@Override public AVector<ACell> install(DLPath path,ABlob content,DLFSCondition condition) { throw readOnly(); }
}
