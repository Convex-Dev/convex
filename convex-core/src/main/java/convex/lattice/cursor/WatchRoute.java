package convex.lattice.cursor;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.function.BiConsumer;

import convex.core.data.ACell;

/** Built from the binding back to its working root, only when registering. */
sealed interface WatchRoute {
	record Listener(BiConsumer<Object,Object> callback) implements WatchRoute {}

	/** Each live subscription keeps the shared readers on its path callable. */
	final class Delivery implements BiConsumer<Object,Object> {
		private final BiConsumer<Object,Object> callback;
		private ArrayList<Reader> readers;

		Delivery(BiConsumer<Object,Object> callback) { this.callback=callback; }

		void retain(Reader reader) {
			if (readers==null) readers=new ArrayList<>(1);
			readers.add(reader);
		}

		@Override public void accept(Object before,Object after) { callback.accept(before,after); }
	}

	record Reader(Object binding,ATransformCursor<?,?> cursor) {}

	/** During registration a projection becomes a stable, owner-free removal token. */
	final class Projection {
		private Reader candidate;
		private WeakReference<Reader> token;

		Projection(Reader candidate) { this.candidate=candidate; }

		boolean matches(WeakReference<Reader> other,Delivery delivery) {
			if (delivery==null) return token==other;
			var reader=other==null?null:other.get();
			if (reader==null || reader.binding()!=candidate.binding()) return false;
			candidate=reader;
			token=other;
			return true;
		}

		WeakReference<Reader> token(Delivery delivery) {
			if (delivery==null) return token;
			delivery.retain(candidate);
			if (token==null) token=new WeakReference<>(candidate);
			candidate=null;
			return token;
		}
	}

	/** An unkeyed step is a general projection. A keyed step can select nil. */
	record Step(boolean keyed,ACell key,Projection projection,WatchRoute next) implements WatchRoute {
		static Step path(ACell key,WatchRoute next) {
			return new Step(true,key,null,next);
		}

		static Step project(ATransformCursor<?,?> view,WatchRoute next) {
			var filter=view.watchKey();
			var reader=new Reader(filter==null?view:filter.binding(),view);
			return new Step(filter!=null,filter==null?null:filter.key(),new Projection(reader),next);
		}
	}
}
