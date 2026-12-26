package convex.lattice.cursor;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.store.Persister;
import convex.core.util.ConsumerDispatcher;
import convex.core.util.Utils;
import convex.lattice.Watch;

/**
 * Atomic value storage with optional synchronous observation after installation.
 * Publication belongs to the component or host that owns it.
 *
 * <p>Writes are optimistic and take no lock. A root is the outermost transactional
 * boundary: it can hold one {@link Claim} at a time, which reserves its whole value
 * for one thread, so another thread's write that would change the value waits for
 * the release. Reads never wait.</p>
 *
 * <p>Compare-and-set matches the exact reference read. Atomic updates retry on
 * fresh cells if the reference changes before installation, including when
 * persistence replaces the object with an equal one.</p>
 *
 * @param <V> Value type
 */
public class Root<V extends ACell> extends AForkableCursor<V> {

	/** The current value, or a {@link Claimed} pairing it with the root's one claim. */
	private final AtomicReference<Object> state;

	private record Change(ACell before,ACell after) {}
	// A flat list for now. Each watch projects both sides of an installation
	// through its own cursor chain, without reading the live root again.
	private volatile ConsumerDispatcher<Change> observers;

	@Override synchronized Watch onChange(BiConsumer<Object,Object> callback) {
		if (observers==null) observers=new ConsumerDispatcher<>(System.Logger.Level.WARNING);
		ConsumerDispatcher<Change> dispatcher=observers;
		Consumer<Change> listener=change -> callback.accept(change.before,change.after);
		dispatcher.add(listener);
		return () -> dispatcher.remove(listener);
	}

	private void changed(V before,V after) {
		var dispatcher=observers;
		if (dispatcher!=null && before!=after && !dispatcher.isEmpty()) {
			dispatcher.accept(new Change(before,after));
		}
	}

	public Root() {
		this((V) null);
	}

	public Root(V initialValue) {
		this.state = new AtomicReference<>(initialValue);
	}

	/**
	 * Create a new Root cursor with the given initial value
	 * @param <V> Type of cursor values
	 * @param value Initial value for cursor
	 * @return Root cursor instance
	 */
	public static <V extends ACell> Root<V> create(V value) {
		return new Root<V>(value);
	}

	// ===== Standard cursor operations =====

	@Override
	public V get() {
		return valueOf(state.get());
	}

	@Override
	public void set(V newValue) {
		getAndSet(newValue);
	}

	@Override
	public V getAndSet(V newValue) {
		for (;;) {
			Object current=state.get();
			V held=valueOf(current);
			if (held==newValue) return held;
			if (current instanceof Claimed claimed) {
				if (!installClaimed(claimed,newValue)) continue;
			} else if (!state.compareAndSet(current,newValue)) continue;
			changed(held,newValue);
			return held;
		}
	}

	/** A blocked writer must retry against the state after release. */
	private boolean installClaimed(Claimed current,V next) {
		if (current.claim.blocks(current.value,next)) {
			current.claim.awaitRelease();
			return false;
		}
		return state.compareAndSet(current,current.value==next?current:new Claimed(next,current.claim));
	}

	/**
	 * Installs the supplied object only if the root still holds the exact reference
	 * read by the caller. A claim can wrap that reference without changing it.
	 *
	 * @param held Object the caller read
	 * @param next Object to hold in its place
	 * @return false if this root no longer holds that object
	 */
	protected boolean install(V held,V next) {
		for (;;) {
			Object current=state.compareAndExchange(held,next);
			if (current==held) break;
			// Taking a claim wraps the same object. Only a change of object fails the CAS.
			if (!(current instanceof Claimed claimed) || claimed.value!=held) return false;
			if (installClaimed(claimed,next)) break;
		}
		changed(held,next);
		return true;
	}

	@Override
	public boolean compareAndSet(V expected,V newValue) {
		return install(expected,newValue);
	}

	@Override
	public V getAndUpdate(UnaryOperator<V> updateFunction) {
		for (;;) {
			V held=get();
			V next=updateFunction.apply(held);
			if (held==next || install(held,next)) return held;
		}
	}

	@Override
	public V updateAndGet(UnaryOperator<V> updateFunction) {
		for (;;) {
			V held=get();
			V next=updateFunction.apply(held);
			if (held==next || install(held,next)) return next;
		}
	}

	/**
	 * Installs the equal cells the persister returns, even during a claim.
	 * An edit landing meanwhile makes it persist the edited value instead.
	 */
	@Override
	public V persist(Persister persister) throws IOException {
		for (int attempt=0;attempt<PERSIST_ATTEMPTS;attempt++) {
			V held=get();
			if (held==null) return null;
			V persisted=persister.persist(held);
			if (persisted==held || install(held,persisted)) return persisted;
		}
		return get();
	}

	@Override
	public V getAndAccumulate(V x, BinaryOperator<V> accumulatorFunction) {
		return getAndUpdate(current -> accumulatorFunction.apply(current,x));
	}

	@Override
	public V accumulateAndGet(V x, BinaryOperator<V> accumulatorFunction) {
		return updateAndGet(current -> accumulatorFunction.apply(current,x));
	}

	// ===== Claims =====

	@Override
	protected Claim claim() {
		for (;;) {
			Object current=state.get();
			if (current instanceof Claimed claimed) {
				// The holder takes it again; closing this one leaves the claim to the one it took first
				if (claimed.claim.isOwnedByCaller()) return () -> {};
				claimed.claim.awaitRelease();
			} else {
				ActiveClaim claim=new ActiveClaim(state);
				if (state.compareAndSet(current,new Claimed(current,claim))) return claim;
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static <V> V valueOf(Object current) {
		return (V)((current instanceof Claimed claimed)?claimed.value:current);
	}

	/** The state of a root while a claim is active. */
	private record Claimed(Object value,ActiveClaim claim) {}

	private static final class ActiveClaim implements Claim {
		private final AtomicReference<Object> state;
		private final Thread owner=Thread.currentThread();
		/** Held by the owner until release, purely so that other threads can wait on it. */
		private final ReentrantLock released=new ReentrantLock();

		ActiveClaim(AtomicReference<Object> state) {
			this.state=state;
			released.lock();
		}

		boolean isOwnedByCaller() {
			return Thread.currentThread()==owner;
		}

		// A claim reserves the value. Equal replacements, including persistence,
		// can proceed even while another thread holds the claim.
		boolean blocks(Object held,Object next) {
			return !isOwnedByCaller() && !Utils.equals(held,next);
		}

		void awaitRelease() {
			released.lock();
			released.unlock();
		}

		@Override
		public void close() {
			for (;;) {
				Claimed current=(Claimed)state.get();
				if (state.compareAndSet(current,current.value)) break;
			}
			released.unlock();
		}
	}
}
