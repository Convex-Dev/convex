package convex.lattice.cursor;

import java.util.function.BiConsumer;

/** Built from the binding back to its working root, only when registering. */
sealed interface WatchRoute {
	record Listener(BiConsumer<Object,Object> callback) implements WatchRoute {}

	/** A null filter is a general projection. A null view is an ordinary path step. */
	record Step(ATransformCursor.WatchKey filter,ATransformCursor<?,?> view,WatchRoute next) implements WatchRoute {
		Object binding() { return filter==null?view:filter.binding(); }
	}
}
