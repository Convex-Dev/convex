package convex.lattice;

import java.lang.ref.Cleaner;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** The caller owns the callback. The source sees only a weak link to that owner. */
final class WeakWatch<T> implements Watch {
	private static final Cleaner cleaner=Cleaner.create();

	// A live source retains this listener, so cleanup can still find the registration
	// on an idle root. A strong cleaner -> registration link could instead keep the
	// entire source alive, including a handle held by the source itself.
	private static final class Listener<T> extends WeakReference<WeakWatch<T>> implements BiConsumer<T,T> {
		private Watch registration;

		Listener(WeakWatch<T> handle) { super(handle); }

		@Override public void accept(T before,T after) {
			var handle=get();
			if (handle==null) return;
			var callback=handle.callback;
			if (callback!=null) callback.accept(before,after);
		}
	}

	// The receiver of the registration method can be a temporary cursor chain.
	// Keep it callable for the lifetime of the handle, never via the listener.
	private Object source;
	private volatile BiConsumer<? super T,? super T> callback;
	private final Listener<T> listener;
	private final Cleaner.Cleanable cleanup;

	WeakWatch(Function<BiConsumer<T,T>,Watch> register,BiConsumer<? super T,? super T> callback) {
		source=register;
		this.callback=Objects.requireNonNull(callback);
		listener=new Listener<>(this);
		listener.registration=register.apply(listener);
		var target=new WeakReference<>(listener);
		cleanup=cleaner.register(this,() -> {
			var active=target.get();
			if (active==null) return;
			var registration=active.registration;
			active.registration=null;
			registration.close();
		});
	}

	@Override public void close() {
		callback=null;
		source=null;
		cleanup.clean();
		Reference.reachabilityFence(this);
	}
}
