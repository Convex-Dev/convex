package convex.lattice.fs;

import java.util.Objects;
import java.util.function.Consumer;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;

/**
 * Experimental. Change to an immediate child of a watched directory. A child directory
 * changes when its subtree changes. INVALIDATED means the directory ceased
 * to exist at that path. OVERFLOW asks the observer to list it again.
 * Both have a null name.
 */
public record DLFSChange(Kind kind, AString name) {
	public enum Kind { CREATE, MODIFY, DELETE, INVALIDATED, OVERFLOW }

	public static final DLFSChange INVALIDATED=new DLFSChange(Kind.INVALIDATED,null);
	public static final DLFSChange OVERFLOW=new DLFSChange(Kind.OVERFLOW,null);

	/** Compare only live child entries. A change to a deletion timestamp alone is silent. */
	public static void visitNodes(AVector<ACell> before, AVector<ACell> after, Consumer<DLFSChange> listener) {
		var left=DLFSNode.getDirectoryEntries(before);
		var right=DLFSNode.getDirectoryEntries(after);
		if (left==right) return;
		if (right==null) listener.accept(INVALIDATED);
		else if (left==null) listener.accept(OVERFLOW);
		else left.visitDifferences(right,(a,b)->{
			Kind kind=a==null?Kind.CREATE:b==null?Kind.DELETE:Kind.MODIFY;
			emit(listener,kind,(b==null?a:b).getKey());
		});
	}

	// Never turn a malformed stored key into a relative path with navigation or separators.
	private static void emit(Consumer<DLFSChange> listener,Kind kind,ACell key) {
		if (key instanceof AString name) {
			try { DLFSEntry.requireName(name); }
			catch (IllegalArgumentException e) { listener.accept(OVERFLOW); return; }
			listener.accept(new DLFSChange(kind,name));
		} else listener.accept(OVERFLOW);
	}

	// Virtual projections need no native tree. A projection may return equal
	// child snapshots to suppress conservative MODIFY notifications.
	static void visit(DLFSSnapshot before,DLFSSnapshot after,Consumer<DLFSChange> listener) {
		if (before==after) return;
		if (before instanceof NodeEntry a && after instanceof NodeEntry b) {
			visitNodes(a.node(),b.node(),listener);
			return;
		}
		boolean wasDirectory=before!=null && before.isDirectory();
		boolean isDirectory=after!=null && after.isDirectory();
		if (!wasDirectory || !isDirectory) {
			if (wasDirectory!=isDirectory) listener.accept(isDirectory?OVERFLOW:INVALIDATED);
			return;
		}
		for (AString name:before.names()) {
			var next=after.child(name);
			if (next==null) emit(listener,Kind.DELETE,name);
			else if (!Objects.equals(before.child(name),next)) emit(listener,Kind.MODIFY,name);
		}
		for (AString name:after.names()) {
			if (before.child(name)==null) emit(listener,Kind.CREATE,name);
		}
	}
}
