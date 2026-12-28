package convex.lattice.fs.impl;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Index;
import convex.core.data.prim.CVMLong;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.Watch;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.fs.ADLFSDrive;
import convex.lattice.fs.ConditionFailedException;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSChange;
import convex.lattice.fs.DLFSCondition;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLFSLattice;
import convex.lattice.fs.DLFSLocation;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.DLFSSnapshot;
import convex.lattice.fs.DLFileSystem;
import convex.lattice.fs.DLPath;

/**
 * A CAD028 directory bound to its own cursor or to the root field of a drive.
 * Both entry components and the optional NIO adapter edit through this binding.
 * Paths supply logical names relative to this root. A single update checks the
 * parent and changes the entry and its ancestors, even on a transaction draft.
 */
public final class DLFSDirectory extends ADLFSDrive<AVector<ACell>> {
	private final Persister persister;
	private volatile Supplier<CVMLong> clock;

	public DLFSDirectory(AForkableCursor<AVector<ACell>> cursor) {
		this(cursor,null,Utils::getCurrentTimestampCell);
	}

	public DLFSDirectory(AForkableCursor<AVector<ACell>> cursor,Persister persister,Supplier<CVMLong> clock) {
		super(cursor,DLFSEntry::of);
		this.persister=persister;
		setClock(clock);
	}

	@Override public boolean isReadOnly() { return storage.isReadOnly(); }
	@Override public DLFSDirectory rebind(AForkableCursor<AVector<ACell>> cursor) {
		return new DLFSDirectory(cursor,persister,clock);
	}

	@Override protected AForkableCursor<AVector<ACell>> entryCursor(DLPath path) { return nodeCursor(cursor(),path); }
	@Override protected Watch watchDirectory(DLPath path,Consumer<DLFSChange> listener) {
		return entryCursor(path).watch((a,b)->DLFSChange.visitNodes(a.getOrDefault(null),b.getOrDefault(null),listener));
	}
	@Override protected DLFSSnapshot lookup(DLPath path) throws IOException {
		return DLFSEntry.of(DLFSNode.resolveNode(cursor().get(),path));
	}

	@Override protected DLFileSystem createFileSystem() {
		return new DLFSLocal(DLFS.provider(),null,this,DLFSLocation.at(cursor())) {
			@Override public void sync() { checkOpen(); DLFSDirectory.this.sync(); }
		};
	}

	@Override protected AVector<ACell> reconcile(AVector<ACell> own,AVector<ACell> other) {
		return DLFSLattice.INSTANCE.merge(own,other);
	}

	AForkableCursor<AVector<ACell>> rootCursor() { return cursor(); }
	@Override protected Persister contentPersister() { return persister; }

	/** Returns the supplier used for local mutation timestamps. */
	public Supplier<CVMLong> getClock() { return clock; }

	/**
	 * Supplies mutation time. Existing forks and clones retain their own supplier;
	 * a shared dynamic supplier must support concurrent use. Merge never reads it.
	 */
	public void setClock(Supplier<CVMLong> clock) {
		this.clock=java.util.Objects.requireNonNull(clock);
	}

	private CVMLong currentTimestamp() { return clock.get(); }

	@Override protected void setModified(DLPath target,CVMLong mtime) throws IOException {
		editAttributes(target,(node,time) -> DLFSNode.withMTime(node,mtime).assoc(DLFSNode.POS_UTIME,time));
	}

	@Override protected void setMetadata(DLPath path,ACell metadata) throws IOException {
		editAttributes(path,(node,time) -> DLFSNode.withMetadata(node,metadata,time));
	}

	private void editAttributes(DLPath target,BiFunction<AVector<ACell>,CVMLong,AVector<ACell>> edit) throws IOException {
		CVMLong operationTime=currentTimestamp();
		try {
			cursor().updateAndGet(root->{
				AVector<ACell> node=resolveValidUnchecked(root,target);
				if (node==null) throw new UncheckedIOException(new NoSuchFileException(target.toString()));
				AVector<ACell> updated=edit.apply(node,operationTime);
				return DLFSNode.updateNode(root,target,updated,operationTime);
			});
		} catch (UncheckedIOException e) { throw e.getCause(); }
	}

	@Override protected AVector<ACell> install(DLPath target,ABlob content,DLFSCondition condition) throws IOException {
		if (target.getNameCount()==0) throw new FileSystemException(target.toString(),null,"Cannot install over the DLFS root");

		// Save before the update, so a retry under contention redoes only the install
		ABlob data=persister==null?content:persister.persist(content);
		CVMLong operationTime=currentTimestamp();
		// Set by every run of the update function, so it reflects the run that landed
		AtomicReference<AVector<ACell>> replaced=new AtomicReference<>();
		try {
			cursor().updateAndGet(root -> {
				var parent=requireParent(root,target);
				var existing=existingChild(parent,target);
				if (!condition.test(existing)) {
					throw new UncheckedIOException(new ConditionFailedException(target.toString(),existing==null));
				}
				if (DLFSNode.isDirectory(existing)) {
					throw new UncheckedIOException(new FileSystemException(target.toString(),null,"Is a directory"));
				}
				replaced.set(existing);
				AVector<ACell> updated=DLFSNode.withData(existing,data,operationTime);
				return DLFSNode.updateNode(root,target,updated,operationTime);
			});
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
		return replaced.get();
	}

	@Override protected void createDirectory(DLPath dir) throws IOException {
		CVMLong operationTime=currentTimestamp();
		createNode(dir,DLFSNode.createDirectory(operationTime),operationTime);
	}

	@Override protected AVector<ACell> createFile(DLPath path) throws IOException {
		CVMLong operationTime=currentTimestamp();
		AVector<ACell> newNode=DLFSNode.createEmptyFile(operationTime);
		createNode(path,newNode,operationTime);
		return newNode;
	}

	private void createNode(DLPath target, AVector<ACell> node, CVMLong operationTime) throws IOException {
		if (target.getNameCount()==0) throw new FileAlreadyExistsException(target.toString());
		try {
			cursor().updateAndGet(root -> {
				AVector<ACell> directory=requireParent(root,target);
				if (existingChild(directory,target)!=null) throw new UncheckedIOException(new FileAlreadyExistsException(target.toString()));
				return DLFSNode.updateNode(root,target,node,operationTime);
			});
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
	}

	@Override protected void delete(DLPath p) throws IOException {
		if (p.getNameCount()==0) {
			throw new IOException("Can't delete DLFS Root node");
		}

		CVMLong operationTime=currentTimestamp();
		try {
			cursor().updateAndGet(rootNode->{
				AVector<ACell> parent=requireParent(rootNode,p);
				ACell raw=DLFSNode.getRawEntry(DLFSNode.getDirectoryEntries(parent),p.getCVMFileName());
				if (raw==null) throw new UncheckedIOException(new NoSuchFileException(p.toString()));
				if (raw instanceof AVector<?> vector) {
					ACell contents=(vector.count()>DLFSNode.POS_DIR)?vector.get(DLFSNode.POS_DIR):null;
					if (contents instanceof Index<?,?> entries && !entries.isEmpty()) {
						throw new UncheckedIOException(new DirectoryNotEmptyException(p.toString()));
					}
				}
				return DLFSNode.deleteNode(rootNode,p,operationTime);
			});
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
	}

	@Override protected void move(DLPath src,DLPath dst,boolean replaceExisting) throws IOException {
		if (isReadOnly()) throw new ReadOnlyFileSystemException();
		if (src.getNameCount()==0) throw new FileSystemException(src.toString(),dst.toString(),"Cannot move the DLFS root");
		if (dst.getNameCount()==0) throw new FileAlreadyExistsException(dst.toString());

		CVMLong operationTime=currentTimestamp();
		try {
			cursor().updateAndGet(root->{
				AVector<ACell> sourceNode=resolveValidUnchecked(root,src);
				if (sourceNode==null) throw new UncheckedIOException(new NoSuchFileException(src.toString()));
				if (src.equals(dst)) return root;
				if (DLFSNode.isDirectory(sourceNode)&&dst.startsWith(src)) {
					throw new UncheckedIOException(new FileSystemException(src.toString(),dst.toString(),"Cannot move a directory into itself"));
				}
				checkTransferTarget(root,dst,replaceExisting);
				AVector<ACell> movedNode=copyTimes(sourceNode,operationTime,true);

				AVector<ACell> updated=DLFSNode.deleteNode(root,src,operationTime);
				return DLFSNode.updateEntry(updated,dst,movedNode,operationTime);
			});
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
	}

	static void checkTransferTarget(AVector<ACell> root,DLPath dst,boolean replaceExisting) {
		AVector<ACell> parent=requireParent(root,dst);
		AVector<ACell> existing=existingChild(parent,dst);
		if (existing==null) return;
		if (!replaceExisting) throw new UncheckedIOException(new FileAlreadyExistsException(dst.toString()));
		if (DLFSNode.isDirectory(existing) && !DLFSNode.isEmpty(existing)) {
			throw new UncheckedIOException(new DirectoryNotEmptyException(dst.toString()));
		}
	}

	static AVector<ACell> copyTimes(AVector<ACell> node,CVMLong time,boolean preserve) {
		return DLFSNode.withMTime(node,preserve?DLFSNode.getMTime(node):time).assoc(DLFSNode.POS_UTIME,time);
	}

	static AVector<ACell> requireParent(AVector<ACell> rootNode,DLPath path) {
		try {
			var node=DLFSNode.resolveValidPath(rootNode,path,path.getNameCount()-1);
			if (node==null) throw new NoSuchFileException(path.getParent().toString());
			if (!DLFSNode.isDirectory(node)) throw new NotDirectoryException(path.getParent().toString());
			return node;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** The parent was validated in this same atomic update. Only the final name remains. */
	private static AVector<ACell> existingChild(AVector<ACell> parent,DLPath path) {
		ACell value=DLFSNode.getRawEntry(DLFSNode.getDirectoryEntries(parent),path.getCVMFileName());
		try {
			return DLFSNode.checkedNode(value,path);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	static AVector<ACell> resolveValidUnchecked(AVector<ACell> root, DLPath path) {
		try {
			return DLFSNode.resolveValidPath(root,path);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
