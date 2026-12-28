package convex.lattice.fs.impl;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.function.UnaryOperator;

import convex.core.data.ABlob;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.prim.CVMLong;
import convex.core.util.Utils;
import convex.lattice.fs.ConditionFailedException;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.DLFileSystem;
import convex.lattice.fs.DLPath;

public class DLFileChannel implements SeekableByteChannel {

	private volatile boolean isOpen=true;
	private final DLPath path;
	private final DLFileSystem fileSystem;
	private final ABlob snapshot;
	private final boolean readable, writable, append;

	// The monitor guards the position and countdown. Each chunk is one atomic edit.
	private long position;
	private int bytesUntilPersist=DLFileSystem.BLOB_PERSIST_INTERVAL;

	private DLFileChannel(DLPath path,ABlob snapshot,boolean readable,boolean writable,boolean append) {
		this.path=path;
		this.fileSystem=path.getFileSystem();
		this.snapshot=snapshot;
		this.readable=readable;
		this.writable=writable;
		this.append=append;
	}

	/** A read-only channel over one immutable file version, tied to its mount. */
	public static DLFileChannel snapshot(DLPath path,ABlob data) {
		return new DLFileChannel(path,java.util.Objects.requireNonNull(data),true,false,false);
	}

	/** Open a normalised path, using the component's conditional create for new files. */
	public static DLFileChannel create(DLPath path,Set<? extends OpenOption> options) throws IOException {
		var fs=path.getFileSystem();
		for (var option:options) {
			if (option==LinkOption.NOFOLLOW_LINKS) continue;
			if (!(option instanceof StandardOpenOption standard)) throw new UnsupportedOperationException("Unknown open option: "+option);
			switch (standard) {
				case DELETE_ON_CLOSE, SYNC, DSYNC -> throw new UnsupportedOperationException("Unsupported DLFS open option: "+option);
				default -> {}
			}
		}
		boolean append=options.contains(StandardOpenOption.APPEND);
		boolean writable=append || options.contains(StandardOpenOption.WRITE);
		boolean readable=!writable || options.contains(StandardOpenOption.READ);
		boolean truncate=writable && options.contains(StandardOpenOption.TRUNCATE_EXISTING);
		if (append && (readable || truncate)) throw new IllegalArgumentException("APPEND with READ or TRUNCATE_EXISTING");
		if (writable && fs.isReadOnly()) throw new ReadOnlyFileSystemException();

		boolean exclusive=writable && options.contains(StandardOpenOption.CREATE_NEW);
		ABlob data=null;
		if (!exclusive) data=lookup(path);
		if (data==null) {
			if (!exclusive && !(writable && options.contains(StandardOpenOption.CREATE))) throw new NoSuchFileException(path.toString());
			try {
				fs.createFile(path);
				data=Blob.EMPTY;
				truncate=false;
			} catch (FileAlreadyExistsException e) {
				if (exclusive) throw e;
				data=lookup(path);
				if (data==null) throw new NoSuchFileException(path.toString());
			}
		}
		if (!writable && !(fs instanceof DLFSLocal)) return snapshot(path,data);
		var channel=new DLFileChannel(path,null,readable,writable,append);
		if (truncate && data.count()!=0) channel.truncate(0);
		if (append) channel.position=data.count();
		return channel;
	}

	private static ABlob lookup(DLPath path) throws IOException {
		var fs=path.getFileSystem();
		ABlob data;
		if (fs instanceof DLFSLocal local) {
			var node=local.getNode(path);
			if (node==null) return null;
			data=DLFSNode.getData(node);
		} else {
			var entry=fs.entry(path);
			if (entry==null) return null;
			data=entry.data();
		}
		if (data==null) throw new FileSystemException(path.toString(),null,"Is a directory");
		return data;
	}

	@Override
	public boolean isOpen() {
		return isOpen && fileSystem.isOpen();
	}

	@Override
	public void close() throws IOException {
		isOpen=false;
	}

	@Override
	public int read(ByteBuffer dst) throws IOException {
		synchronized(this) {
			checkOpen();
			if (!readable) throw new NonReadableChannelException();
			ABlob data=getData();
			
			// position beyond end legal, but reads register end of file
			if (position>=data.count()) return -1;
			
			int read=data.toByteBuffer(position,dst);
			position+=read;
			return read;
		}
	}

	@Override
	public int write(ByteBuffer src) throws IOException {
		synchronized(this) {
			checkOpen();
			if (!writable) throw new NonWritableChannelException();
			int written=src.remaining();
			CVMLong operationTime=operationTime();
			while (src.hasRemaining()) {
				int n=Math.min(src.remaining(),bytesUntilPersist);
				ByteBuffer part=src.slice();
				part.limit(n);
				Blob blob=Blob.fromByteBuffer(part);

				long start=position;
				boolean persist=(n==bytesUntilPersist);
				long length=update(data -> {
					long pos=append?data.count():start;
					if (data.count()<pos) data=data.append(Blobs.createZero(pos-data.count()));
					return data.replaceSlice(pos,blob);
				},operationTime,persist);

				position=append?length:start+n;
				src.position(src.position()+n);
				bytesUntilPersist=persist
					? DLFileSystem.BLOB_PERSIST_INTERVAL
					: bytesUntilPersist-n;
			}
			return written;
		}
	}

	private CVMLong operationTime() {
		return fileSystem instanceof DLFSLocal local?local.currentTimestamp():null;
	}

	private long update(UnaryOperator<ABlob> edit,CVMLong time,boolean checkpoint) throws IOException {
		if (fileSystem instanceof DLFSLocal local) {
			// Preserve persisted cells by identity and checkpoint only at chunk boundaries.
			return DLFSNode.getData(local.updateFileData(path,edit,time,checkpoint)).count();
		}
		// A projection can render fresh cells on every lookup. Compare their value
		// inside the component update and reapply the slice if another edit won.
		while (true) {
			ABlob before=getData();
			ABlob after=edit.apply(before);
			if (Utils.equals(before,after)) return before.count();
			try {
				fileSystem.install(path,after,node -> DLFSNode.isRegularFile(node) && Utils.equals(before,DLFSNode.getData(node)));
				return after.count();
			} catch (ConditionFailedException e) {
				if (e.wasAbsent()) throw new NoSuchFileException(path.toString());
			}
		}
	}

	@Override
	public synchronized long position() throws IOException {
		checkOpen();
		return position;
	}

	@Override
	public synchronized SeekableByteChannel position(long newPosition) throws IOException {
		checkOpen();
		if (newPosition<0) throw new IllegalArgumentException("Negative position");
		position=newPosition;
		return this;
	}

	@Override
	public long size() throws IOException {
		checkOpen();
		ABlob data=getData();
		return data.count();
	}

	private void checkOpen() throws ClosedChannelException {
		if (!isOpen()) {
			throw new ClosedChannelException();
		}
	}

	private ABlob getData() throws IOException {
		if (snapshot!=null) return snapshot;
		ABlob data=lookup(path);
		if (data==null) throw new NoSuchFileException(path.toString());
		return data;
	}

	@Override
	public SeekableByteChannel truncate(long size) throws IOException {
		checkOpen();
		if (!writable) throw new NonWritableChannelException();
		if (size<0) throw new IllegalArgumentException("Negative size");

		synchronized(this) {
			update(data -> data.slice(0,Math.min(size,data.count())),operationTime(),false);
			position=Math.min(position,size);
		}
		return this;
	}
}
