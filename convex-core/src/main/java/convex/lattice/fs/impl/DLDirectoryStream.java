package convex.lattice.fs.impl;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.NoSuchElementException;

import convex.core.data.AString;
import convex.core.data.Index;
import convex.lattice.fs.DLFSCorruptionException;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLPath;

public class DLDirectoryStream implements DirectoryStream<Path> {

	/**
	 * Iterator over the directory's live entries. Deleted children are recorded as
	 * tombstones in the parent node's separate POS_TOMBS index, not in the live entries,
	 * so this map already contains exactly the visible children.
	 */
	public class DIterator implements Iterator<Path> {
		long pos=0;
		DLPath next;
		boolean prepared;

		private void prepare() {
			if (!isOpen()) {
				next=null;
				prepared=true;
				return;
			}
			if (prepared) return;
			while (names==null?pos<dirs.count():names.hasNext()) {
				Object key=names==null?dirs.entryAt(pos++).getKey():names.next();
				if (!(key instanceof AString name)) {
					throw new DirectoryIteratorException(new DLFSCorruptionException(base.toString(),
						"Directory contains a non-string name"));
				}
				if (names!=null) {
					try {
						DLFSEntry.requireName(name);
					} catch (IllegalArgumentException e) {
						throw new DirectoryIteratorException(new DLFSCorruptionException(base.toString(),e.getMessage()));
					}
				}
				DLPath candidate=base.resolve(name);
				try {
					if (filter==null || filter.accept(candidate)) {
						next=candidate;
						prepared=true;
						return;
					}
				} catch (IOException e) {
					throw new DirectoryIteratorException(e);
				}
			}
			prepared=true;
			next=null;
		}

		@Override
		public boolean hasNext() {
			prepare();
			return next!=null;
		}

		@Override
		public DLPath next() {
			prepare();
			if (next==null) throw new NoSuchElementException();
			DLPath result=next;
			prepared=false;
			next=null;
			return result;
		}

	}

	private Iterator<AString> names;
	private Index<?,?> dirs;
	private DLPath base;
	private Filter<? super Path> filter;
	private volatile boolean open=true;
	private boolean iterated=false;

	public DLDirectoryStream(DLPath base, Index<?,?> dirs, Filter<? super Path> filter) {
		this.base=base;
		this.dirs=dirs;
		this.filter=filter;
	}

	@Override
	public void close() throws IOException {
		open=false;
	}

	private boolean isOpen() {
		return open && base.getFileSystem().isOpen();
	}

	@Override
	public synchronized DIterator iterator() {
		if (!isOpen()) throw new IllegalStateException("Directory stream is closed");
		if (iterated) throw new IllegalStateException("Directory stream iterator already obtained");
		iterated=true;
		return new DIterator();
	}

	/** Lists a captured directory without rendering child nodes or file contents. */
	public static DLDirectoryStream listing(DLPath base,Iterable<AString> names,Filter<? super Path> filter) {
		var result=new DLDirectoryStream(base,null,filter);
		result.names=names.iterator();
		return result;
	}

	public static DLDirectoryStream create(DLPath base, Index<?,?> dirs, Filter<? super Path> filter) {
		if (dirs==null) return null;
		return new DLDirectoryStream(base,dirs,filter);
	}

}
