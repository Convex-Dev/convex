package convex.git;

import java.io.IOException;
import java.io.UncheckedIOException;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.lattice.fs.DLFSSnapshot;

/** Carry one budget through the standard iterative DLFS materialiser. */
record GitExport(DLFSSnapshot source,GitBudget budget,int depth) implements DLFSSnapshot {
	static AVector<ACell> render(DLFSSnapshot root) {
		return new GitExport(root,new GitBudget(),0).toNode();
	}

	@Override public ACell metadata() { return source.metadata(); }
	@Override public Iterable<AString> names() { return source.names(); }

	@Override public ABlob data() {
		if (source.isDirectory()) return null;
		try { budget.data(source.size()); }
		catch (IOException e) { throw new UncheckedIOException(e); }
		return source.data();
	}

	@Override public DLFSSnapshot child(AString name) {
		try {
			GitBudget.depth(depth+1);
			budget.visit(1);
			budget.path(name.size());
		} catch (IOException e) { throw new UncheckedIOException(e); }
		return new GitExport(source.child(name),budget,depth+1);
	}
}
