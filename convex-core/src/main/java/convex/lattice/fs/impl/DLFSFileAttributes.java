package convex.lattice.fs.impl;

import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Cells;
import convex.lattice.fs.DLFSSnapshot;
import convex.lattice.fs.DLFSNode;

public class DLFSFileAttributes implements BasicFileAttributes {

	private final AVector<ACell> node;
	private final DLFSSnapshot entry;

	public DLFSFileAttributes(AVector<ACell> node) {
		this.node=node;
		this.entry=null;
	}

	private DLFSFileAttributes(DLFSSnapshot entry) {
		this.entry=entry;
		this.node=null;
	}

	public static DLFSFileAttributes fromEntry(DLFSSnapshot entry) {
		return new DLFSFileAttributes(entry);
	}

	public static DLFSFileAttributes create(AVector<ACell> node) {
		return new DLFSFileAttributes(node);
	}
	
	@Override
	public FileTime lastModifiedTime() {
		return getFileTime();
	}

	protected FileTime getFileTime() {
		return FileTime.fromMillis((entry==null?DLFSNode.getMTime(node):entry.modified()).longValue());
	}

	@Override
	public FileTime lastAccessTime() {
		return lastModifiedTime(); // unsupported: documented NIO fallback
	}

	@Override
	public FileTime creationTime() {
		return FileTime.fromMillis(0); // creation time is not recorded
	}

	@Override
	public boolean isRegularFile() {
		return entry==null?DLFSNode.isRegularFile(node):!entry.isDirectory();
	}

	@Override
	public boolean isDirectory() {
		return entry==null?DLFSNode.isDirectory(node):entry.isDirectory();
	}

	@Override
	public boolean isSymbolicLink() {
		return false;
	}

	@Override
	public boolean isOther() {
		return false;
	}

	@Override
	public long size() {
		if (entry!=null) return entry.size();
		ABlob blob=DLFSNode.getData(node);
		if (blob!=null) return blob.count();
		return 0;
	}

	@Override
	public Object fileKey() {
		// The legacy native file key identifies a version, not an inode.
		return entry==null?Cells.getHash(node):entry.identity();
	}

}
