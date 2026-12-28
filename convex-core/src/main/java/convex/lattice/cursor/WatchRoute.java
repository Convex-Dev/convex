package convex.lattice.cursor;

import java.lang.ref.WeakReference;
import java.util.function.BiConsumer;

import convex.core.data.ACell;

/** Built from the binding back to its working root, only when registering. */
sealed interface WatchRoute {
	boolean weak();

	record Listener(BiConsumer<Object,Object> callback,boolean weak) implements WatchRoute {}

	/** A stable removal token even after the cursor itself has been collected. */
	final class WeakView extends WeakReference<ATransformCursor<?,?>> {
		WeakView(ATransformCursor<?,?> cursor) { super(cursor); }
	}

	/** An unkeyed step is a general projection. A keyed step can select nil. */
	record Step(boolean keyed,ACell key,Object binding,ATransformCursor<?,?> view,
			WatchRoute next,boolean weak) implements WatchRoute {
		static Step path(ACell key,WatchRoute next) {
			return new Step(true,key,PathCursor.class,null,next,next.weak());
		}

		static Step project(ATransformCursor<?,?> view,WatchRoute next) {
			var filter=view.watchKey();
			var key=filter==null?null:filter.key();
			// Neither a weak view nor its binding identity may retain the owner.
			if (next.weak()) return new Step(filter!=null,key,view.weakView(),null,next,true);
			return new Step(filter!=null,key,filter==null?view:filter.binding(),view,next,false);
		}
	}
}
