package convex.lattice;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.SignedData;
import convex.core.store.Persister;
import convex.lattice.cursor.ACursor;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.generic.SignedLattice;

/**
 * A private signed draft with a typed component editing its unsigned value.
 * The factory binds the child directly to the supplied cursor. It runs once
 * per binding, including each fork and transaction attempt. Keep configuration
 * in the factory and working state in the supplied cursor.
 *
 * <p>The child supplies domain operations and three-way reconciliation. The
 * signed lattice still governs incoming envelopes as for {@link SignedComponent}.
 * Use {@link #merge} on the wrapper for delivery. The child is a local editing
 * capability and must not be exposed as an incoming path.</p>
 *
 * <p>Child edits and transactions stay unsigned. Child sync can gather work
 * within the draft. Only the wrapper publishes to its destination, signing
 * after reconciliation if needed. {@link #signedValue()} signs a snapshot
 * without publishing or collecting pending child forks.</p>
 *
 * @param <V> Unsigned payload
 * @param <C> Component bound to the payload
 */
public final class SignedWrapper<V extends ACell,C extends ALatticeComponent<V>>
		extends SignedComponent<V> implements TransactionalComponent<V,SignedWrapper<V,C>> {

	private final Function<AForkableCursor<V>,C> factory;
	private final C component;

	/** Opens an unsigned working copy over a signed destination. */
	public SignedWrapper(SignedLattice<V> rule,ACursor<SignedData<V>> destination,
			Function<V,SignedData<V>> signer,Function<AForkableCursor<V>,C> factory) {
		super(rule,destination,signer);
		this.factory=Objects.requireNonNull(factory);
		component=bind();
	}

	private SignedWrapper(SignedWrapper<V,C> source,AForkableCursor<V> cursor) {
		super(source,cursor);
		factory=source.factory;
		component=bind();
	}

	private C bind() {
		AForkableCursor<V> local=storage.workingView();
		C child=Objects.requireNonNull(factory.apply(local),"Missing signed payload component");
		if (child.storage()!=local) throw new IllegalArgumentException("Bind the component directly to the supplied cursor");
		return child;
	}

	/** Returns the same local editing component for this draft's lifetime. */
	public C component() {
		return component;
	}

	@Override public SignedWrapper<V,C> rebind(AForkableCursor<V> cursor) {
		return new SignedWrapper<>(this,cursor);
	}

	@Override public SignedWrapper<V,C> fork() {
		return rebind(storage.fork());
	}

	@Override protected V reconcile(V base,V own,V other) {
		return component.reconciler().merge(base,own,other);
	}

	@Override protected void syncChildren() {
		component.sync();
	}

	@Override protected void persistChildren(Persister persister) throws IOException {
		// The wrapper already persisted the shared working value.
		component.persistChildren(persister);
	}
}
