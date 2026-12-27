package convex.git;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.prim.CVMLong;
import convex.core.store.Persister;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.fs.ADLFSDrive;
import convex.lattice.fs.ConditionFailedException;
import convex.lattice.fs.DLFSCondition;
import convex.lattice.fs.DLPath;

/**
 * A private transactional working tree or immutable snapshot. Its lattice
 * value is [base commit ID, root entry]. Sync only reconciles with the parent
 * cursor. No edit, transaction or fork can publish a Git ref through this API.
 */
public final class GitDrive extends ADLFSDrive<AVector<ACell>>
		implements TransactionalComponent<AVector<ACell>,GitDrive> {
	final GitObjects objects;

	GitDrive(GitObjects objects,AForkableCursor<AVector<ACell>> cursor) {
		super(cursor,state -> new GitEntry(objects,root(state)));
		this.objects=objects;
	}

	@SuppressWarnings("unchecked")
	static AVector<ACell> root(AVector<ACell> state) { return (AVector<ACell>)state.get(1); }
	public ObjectId baseCommit() { return GitEntry.id(value().get(0)); }
	@Override public GitEntry entry() { return (GitEntry)super.entry(); }
	@Override public GitDrive rebind(AForkableCursor<AVector<ACell>> cursor) { return new GitDrive(objects,cursor); }
	@Override public GitDrive snapshot() { return rebind(storage.snapshot()); }
	@Override public GitDrive fork() { return rebind(storage.fork()); }
	@Override public boolean isReadOnly() { return storage.isReadOnly(); }
	@Override protected Persister contentPersister() { return objects.persister; }

	/** Inspect one immutable version without writing to Git or reading unchanged subtrees. */
	public List<GitChange> changes() throws IOException {
		var work=entry();
		var base=new GitEntry(objects,work.node.assoc(2,null));
		try { return GitChange.between(base,work,new GitBudget()); }
		catch (UncheckedIOException e) { throw e.getCause(); }
	}

	@FunctionalInterface
	private interface Edit {
		AVector<ACell> apply(GitEntry root,GitEntry existing) throws IOException;
	}

	private static void checkTarget(DLPath path) throws IOException {
		GitBudget.depth(path.getNameCount());
		if (path.getNameCount()==0) throw new FileSystemException("/",null,"Cannot replace the root");
		GitObjects.checkName(path.getCVMFileName());
	}

	private void edit(DLPath path,Edit change) throws IOException {
		checkTarget(path);
		objects.checkOpen();
		try {
			cursor().updateAndGet(state -> {
				var root=new GitEntry(objects,root(state));
				try {
					var old=root.resolveRemaining(path,0);
					return state.assoc(1,change.apply(root,old));
				} catch (IOException e) { throw new UncheckedIOException(e); }
			});
		} catch (UncheckedIOException e) { throw e.getCause(); }
	}

	private static void requireFile(GitEntry file,DLPath path) throws IOException {
		if (file==null) throw new NoSuchFileException(path.toString());
		if (file.mode()!=FileMode.REGULAR_FILE && file.mode()!=FileMode.EXECUTABLE_FILE) {
			throw new FileSystemException(path.toString(),null,"Expected a regular Git file");
		}
	}

	@Override protected AVector<ACell> install(DLPath path,ABlob bytes,DLFSCondition condition) throws IOException {
		GitBudget.blob(bytes.count());
		var data=objects.persister==null?bytes:objects.persister.persist(bytes);
		var previous=new AtomicReference<AVector<ACell>>();
		edit(path,(root,old) -> {
			// Known file conditions can fail without reading even one byte of
			// the old file or materialising a directory to test its type.
			if (old!=null && (condition==DLFSCondition.ABSENT || (old.isDirectory() &&
					(condition==DLFSCondition.REGULAR_FILE || condition==DLFSCondition.ABSENT_OR_REGULAR_FILE)))) {
				throw new ConditionFailedException(path.toString(),false);
			}
			if (old!=null && condition==DLFSCondition.ANY) requireFile(old,path);
			var node=old==null?null:old.toNode();
			if (!condition.test(node)) throw new ConditionFailedException(path.toString(),old==null);
			if (old!=null) requireFile(old,path);
			previous.set(node);
			var mode=old==null?FileMode.REGULAR_FILE:old.mode();
			return root.replace(path,GitEntry.node(mode,null,data));
		});
		return previous.get();
	}

	@Override protected void createDirectory(DLPath path) throws IOException {
		edit(path,(root,old) -> {
			if (old!=null) throw new FileAlreadyExistsException(path.toString());
			return root.replace(path,GitEntry.node(FileMode.TREE,null,null));
		});
	}

	@Override protected void delete(DLPath path) throws IOException {
		edit(path,(root,old) -> {
			if (old==null) throw new NoSuchFileException(path.toString());
			if (old.isDirectory() && !old.children().isEmpty()) throw new DirectoryNotEmptyException(path.toString());
			return root.replace(path,null);
		});
	}

	@Override protected void move(DLPath source,DLPath target,boolean replaceExisting) throws IOException {
		checkTarget(target);
		edit(source,(root,old) -> {
			if (old==null) throw new NoSuchFileException(source.toString());
			if (source.equals(target)) return root.node;
			if (target.startsWith(source)) throw new FileSystemException(source.toString(),target.toString(),"Move into itself");
			var existing=root.resolveRemaining(target,0);
			if (existing!=null) {
				if (!replaceExisting) throw new FileAlreadyExistsException(target.toString());
				if (existing.isDirectory() && !existing.children().isEmpty()) throw new DirectoryNotEmptyException(target.toString());
			}
			var removed=new GitEntry(objects,root.replace(source,null));
			return removed.replace(target,old.node);
		});
	}

	/** Change only the executable bit, retaining even an unloaded Git blob by ID. */
	public void setExecutable(String name,boolean executable) throws IOException {
		var path=resolve(name).path();
		edit(path,(root,old) -> {
			requireFile(old,path);
			var mode=executable?FileMode.EXECUTABLE_FILE:FileMode.REGULAR_FILE;
			if (mode==old.mode()) return root.node;
			return root.replace(path,old.node.assoc(0,CVMLong.create(mode.getBits())));
		});
	}
}
