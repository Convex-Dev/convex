package convex.lattice.fs.impl;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.StandardOpenOption;
import java.util.Set;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.prim.CVMLong;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.DLFileSystem;
import convex.lattice.fs.DLPath;

public class DLFileChannel implements SeekableByteChannel {

	private volatile boolean isOpen=true;
	private boolean readOnly=true;
	// The channel's monitor guards its position and persist countdown. The drive's
	// state needs no lock: each chunk of a write installs by one atomic update.
	private long position=0;
	private int bytesUntilPersist=DLFileSystem.BLOB_PERSIST_INTERVAL;
	private DLPath path;
	private DLFSLocal fileSystem;
	private ABlob snapshot;

	/** A read-only channel over one immutable file version, tied to its mount. */
	public static DLFileChannel snapshot(DLPath path,ABlob data) {
		var channel=new DLFileChannel(null,path);
		channel.snapshot=java.util.Objects.requireNonNull(data);
		return channel;
	}
	
	private DLFileChannel(DLFSLocal fs, DLPath path) {
		this.fileSystem=fs;
		this.path=path;
	}
	
	static DLFileChannel create(DLFSLocal fs, Set<? extends OpenOption> options, DLPath path) throws IOException {
		AVector<ACell> node= fs.getNode(path);
		
		boolean append=false;
		boolean truncate=false;
		boolean readOnly=true;
		if (options!=null) {
			if (options.contains(StandardOpenOption.WRITE)) {
				readOnly=false;
			}
			if (options.contains(StandardOpenOption.CREATE_NEW)) {
				if (node!=null) {
					throw new FileAlreadyExistsException(path.toString());
				}
			}
			if (options.contains(StandardOpenOption.APPEND)) {
				append=true;
			}
			if (options.contains(StandardOpenOption.TRUNCATE_EXISTING)) {
				truncate=true;
			}
		}
		
		if (node==null) {
			if (readOnly) throw new NoSuchFileException(path.toString());
			node=fs.createFile(path);
		} else {
			if (DLFSNode.getData(node)==null) throw new NoSuchFileException(path.toString());
		}
		DLFileChannel fc=new DLFileChannel(fs,path);
		fc.readOnly=readOnly;
		if (truncate) fc.truncate(0);
		if (append) fc.position=DLFSNode.getData(node).count();
		
		return fc;
	}

	@Override
	public boolean isOpen() {
		return isOpen && path.getFileSystem().isOpen();
	}

	@Override
	public void close() throws IOException {
		isOpen=false;
	}

	@Override
	public int read(ByteBuffer dst) throws IOException {
		synchronized(this) {
			checkOpen();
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
			if (readOnly) throw new NonWritableChannelException();
			int written=src.remaining();
			CVMLong operationTime=fileSystem.currentTimestamp();
			while (src.hasRemaining()) {
				int n=Math.min(src.remaining(),bytesUntilPersist);
				ByteBuffer part=src.slice();
				part.limit(n);
				Blob blob=Blob.fromByteBuffer(part);

				long pos=position;
				boolean persist=(n==bytesUntilPersist);
				fileSystem.updateFileData(path,data -> {
					if (data.count()<pos) data=data.append(Blobs.createZero(pos-data.count()));
					return data.replaceSlice(pos,blob);
				},operationTime,persist);

				position=pos+n;
				src.position(src.position()+n);
				bytesUntilPersist=persist
					? DLFileSystem.BLOB_PERSIST_INTERVAL
					: bytesUntilPersist-n;
			}
			return written;
		}
	}

	protected AVector<ACell> updateNode(AVector<ACell> newNode) throws IOException {
		return updateNode(newNode,fileSystem.currentTimestamp());
	}

	private AVector<ACell> updateNode(AVector<ACell> newNode, CVMLong operationTime) throws IOException {
		if (readOnly) {
			throw new NonWritableChannelException();
		}
		return fileSystem.updateNode(path,newNode,operationTime);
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

	/**
	 * Gets data, or throws if not a data file
	 * @return
	 * @throws NoSuchFileException
	 */
	private ABlob getData() throws IOException {
		if (snapshot!=null) return snapshot;
		AVector<ACell> node=getNode();
		return DLFSNode.getData(node);
	}

	/**
	 * Gets a node, or throws if not an existent node
	 * @return
	 * @throws NoSuchFileException
	 */
	private AVector<ACell> getNode() throws IOException {
		AVector<ACell> node= fileSystem.getNode(path);
		if (node==null) throw new NoSuchFileException(path.toString());
		return node;
	}

	@Override
	public SeekableByteChannel truncate(long size) throws IOException {
		checkOpen();
		if (readOnly) throw new NonWritableChannelException();
		if (size<0) throw new IllegalArgumentException("Negative size");

		synchronized(this) {
			fileSystem.updateFileData(path,data -> data.slice(0,Math.min(size,data.count())),
				fileSystem.currentTimestamp(),false);
			position=Math.min(position,size);
		}
		return this;
	}



}
