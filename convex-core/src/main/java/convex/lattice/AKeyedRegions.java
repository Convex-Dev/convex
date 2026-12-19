package convex.lattice;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.BoundaryCursor;

/**
 * A component composed of named regions at a root or nested index.
 * An application can extend this component or hold one. See
 * {@code convex-core/docs/LATTICE_APPLICATIONS.md}.
 *
 * <p><strong>Delivery.</strong> Register children during construction,
 * before delivery or sync freezes registration. Registered children handle
 * their own incoming values and paths. An absent entry delivers nothing.
 * A present nil reaches the child. Unknown keys and regions added through
 * {@link #viewRegion} receive no deliveries here. Another application on
 * the host handles delivery for each viewed region.</p>
 *
 * <p><strong>Ownership.</strong> A factory receives a {@link BoundaryCursor}
 * at its region. Live edits reach the container immediately. A factory may
 * fork that cursor to stage edits. {@link #syncChildren()} syncs the children
 * made by factories, including viewed regions, in registration order before
 * the container publishes. If a later child fails, earlier syncs stand.</p>
 *
 * <p>Explicitly registered instances retain their binding and lifecycle.
 * Their owner syncs them. Shared instances must tolerate repeated and
 * concurrent deliveries. A rebound container cannot recreate an explicit
 * instance and refuses it when needed. It retains factories and nested
 * registrations, creating fresh children on demand. A factory must bind
 * only to the supplied cursor.</p>
 *
 * <p><strong>Transactions.</strong> A {@link TransactionalComponent}
 * transaction on this container commits its draft across regions atomically.
 * It sees each region's published state. Edits still pending in a child's
 * original fork stay there until that fork syncs. Exclusive transactions
 * on separate live regions can run concurrently. A container claim blocks
 * changes through both regions, while a region claim allows a parent write
 * to bypass it. A conflicting change under the claim can prevent commit.</p>
 *
 * <p><strong>Reconciliation.</strong> Fork sync and transaction commit use
 * {@link #reconcile(Index,Index,Index)}. The default combines edits to
 * distinct regions without checking which regions a callback read. When
 * an invariant spans regions, the enclosing component must preserve it
 * across the combined result or report a conflict.</p>
 */
public abstract class AKeyedRegions extends ALatticeComponent<Index<Keyword,ACell>> {

	private final Map<Keyword,Region> registrations=new LinkedHashMap<>();
	private volatile Map<Keyword,Region> regions;

	/** Constructs a container view without changing or publishing its destination. */
	protected AKeyedRegions(AForkableCursor<Index<Keyword,ACell>> cursor) {
		super(cursor);
	}

	/**
	 * Binds a container to new working storage with a source's regions, for a
	 * {@link #rebind}. No child is made until it is needed.
	 */
	protected AKeyedRegions(AForkableCursor<Index<Keyword,ACell>> cursor,AKeyedRegions source) {
		super(cursor);
		adoptRegions(source);
	}

	/**
	 * Creates an absent containing index for a changed write through a constructed
	 * child's region cursor. Return a non-null index, optionally with initial entries,
	 * or throw to require explicit initialisation. This hook must be pure because
	 * atomic writes may retry it. Construction and reads never call it. Every write
	 * through a region cursor calls it while the index is absent, including one that
	 * changes nothing, such as an unchanged region's sync, and is refused if it throws.
	 * Explicitly registered children retain their own storage and creation policy.
	 */
	protected Index<Keyword,ACell> createContainer() { return Index.none(); }

	/**
	 * Constructs a child with its region cursor, a {@link BoundaryCursor} over the
	 * region's place in the container. The stored value type can differ from the
	 * child's working type, as for signed components. A child over the cursor itself
	 * commits straight into the container; a child over a fork of it (for example
	 * {@code new Notes(cursor).fork()}) keeps its work until the container's sync
	 * publishes it.
	 */
	@FunctionalInterface
	public interface RegionFactory<V extends ACell,C extends ALatticeComponent<?>> {
		C create(AForkableCursor<V> cursor);
	}

	/** One registered child, and how this container makes it if it has none yet. */
	private final class Region {
		private final Keyword key;
		/** Makes the child on this container's cursor; null for an explicit child. */
		private final RegionFactory<?,?> factory;
		/** A container whose regions a child made here also takes, or null. */
		private final AKeyedRegions template;
		/** Whether incoming values are delivered to the child; false for a viewed region. */
		private final boolean delivered;
		private final AtomicReference<ALatticeComponent<?>> component=new AtomicReference<>();

		Region(Keyword key,ALatticeComponent<?> explicit) {
			this(key,null,null,true);
			component.set(explicit);
		}

		Region(Keyword key,RegionFactory<?,?> factory,boolean delivered) {
			this(key,factory,null,delivered);
		}

		/** The same region of another container, with no child made yet. */
		Region(Region source) {
			this(source.key,source.factory,
				source.component.get() instanceof AKeyedRegions container?container:source.template,source.delivered);
		}

		private Region(Keyword key,RegionFactory<?,?> factory,AKeyedRegions template,boolean delivered) {
			this.key=key;
			this.factory=factory;
			this.template=template;
			this.delivered=delivered;
		}

		/** Returns the child, making it on this container's cursor at the first need. */
		ALatticeComponent<?> child() {
			ALatticeComponent<?> made=component.get();
			if (made!=null) return made;
			if (factory==null) {
				throw new UnsupportedOperationException("Region "+key+" holds an explicit child, which cannot be made on new storage");
			}
			ALatticeComponent<?> created=create();
			// A factory only constructs, so the loser of a race is simply dropped
			ALatticeComponent<?> winner=component.compareAndExchange(null,created);
			return (winner==null)?created:winner;
		}

		/** Reconciles this region's stored values, changed on both sides, by its child. */
		ACell reconcile(ACell base,ACell own,ACell other) {
			if (factory==null && component.get()==null) {
				throw new MergeConflictException("Region "+key+" changed on both sides, and its explicit child is not here to reconcile it");
			}
			return child().reconcileStored(base,own,other);
		}

		@SuppressWarnings("unchecked")
		private ALatticeComponent<?> create() {
			var entries=new IndexComponent<Keyword,ACell>(cursor()) {
				@Override protected Index<Keyword,ACell> createContainer() {
					return AKeyedRegions.this.createContainer();
				}
			};
			ALatticeComponent<?> created=((RegionFactory<ACell,?>)factory).create(BoundaryCursor.over(entries.entry(key)));
			Objects.requireNonNull(created,"Region component must not be null");
			if (template!=null && created instanceof AKeyedRegions container) container.adoptRegions(template);
			return created;
		}
	}

	private void adoptRegions(AKeyedRegions source) {
		for (Region region:source.registrations.values()) registrations.putIfAbsent(region.key,new Region(region));
	}

	/**
	 * Registers an existing child, retaining the exact instance and its policy.
	 * The caller must supply a component bound to this region's intended destination;
	 * cursors do not expose enough binding information to verify this generally.
	 * Registration does not relocate the component or take exclusive ownership.
	 *
	 * <p>This container routes deliveries to the child but never syncs it, so a child
	 * over a fork of its own is published only when whoever made it syncs it. Nor can
	 * the container remake it, so a rebound or forked counterpart refuses it when it
	 * is needed. Use {@link #createRegion} for a region this container should manage.</p>
	 */
	protected final <C extends ALatticeComponent<?>> C region(Keyword key,C component) {
		checkRegistration(key);
		Objects.requireNonNull(component,"Region component must not be null");
		registrations.put(key,new Region(key,component));
		return component;
	}

	/**
	 * Constructs and registers a child at this key. The child's region cursor is
	 * bound through {@link #cursor()} when this runs, so its edits apply this
	 * component's editing policy; a subclass that overrides {@code cursor()}
	 * initialises its view before creating regions. A missing containing index is
	 * created through {@link #createContainer()} on the first changed write, never on
	 * construction or read. Access rejects incompatible containers. The factory binds
	 * any domain policy explicitly. This container manages the child: its sync syncs
	 * it, and a rebound or forked counterpart makes its own with the same factory.
	 */
	protected final <V extends ACell,C extends ALatticeComponent<?>> C createRegion(
			Keyword key,RegionFactory<V,C> factory) {
		return makeRegion(key,factory,true);
	}

	/**
	 * Constructs and registers a child viewing a region that another application on
	 * the host merges. The child is made, synced, rebound and reconciled as one made
	 * with {@link #createRegion}, but no incoming value is delivered to it.
	 */
	protected final <V extends ACell,C extends ALatticeComponent<?>> C viewRegion(
			Keyword key,RegionFactory<V,C> factory) {
		return makeRegion(key,factory,false);
	}

	@SuppressWarnings("unchecked")
	private <V extends ACell,C extends ALatticeComponent<?>> C makeRegion(
			Keyword key,RegionFactory<V,C> factory,boolean delivered) {
		checkRegistration(key);
		Objects.requireNonNull(factory,"Region factory must not be null");
		Region region=new Region(key,factory,delivered);
		C child=(C)region.child();
		checkRegistration(key);
		registrations.put(key,region);
		return child;
	}

	/** Returns the child registered at a key, making it at the first need. */
	@SuppressWarnings("unchecked")
	protected final <C extends ALatticeComponent<?>> C registered(Keyword key) {
		return (C)registrations.get(key).child();
	}

	private void checkRegistration(Keyword key) {
		Objects.requireNonNull(key,"Region key must not be null");
		if (regions!=null) throw new IllegalStateException("Region registrations are frozen");
		if (registrations.containsKey(key)) throw new IllegalArgumentException("Duplicate region: "+key);
	}

	private Map<Keyword,Region> regions() {
		Map<Keyword,Region> result=regions;
		if (result==null) {
			// Registration has finished, so threads that freeze together build equal maps
			result=Collections.unmodifiableMap(new LinkedHashMap<>(registrations));
			regions=result;
		}
		return result;
	}

	/**
	 * Delivers present registered entries, without publishing staged children. Each
	 * region judges its own entry; a value that is not an index changes nothing.
	 */
	@Override
	public Index<Keyword,ACell> merge(ACell incoming) {
		// Any delivery is a first use, which freezes registration, whatever it carries
		var selected=regions();
		if (incoming instanceof Index<?,?> index) {
			for (var entry:selected.entrySet()) {
				Keyword key=entry.getKey();
				Region region=entry.getValue();
				if (region.delivered && index.containsKey(key)) region.child().mergeAt(index.get(key));
			}
		}
		return cursor().getOrDefault(null);
	}

	/** Resolves keys with the same blob comparison as the underlying index. */
	@SuppressWarnings("unchecked")
	@Override
	protected <V extends ACell> ALatticeComponent<V> child(ACell key) {
		var selected=regions();
		if (!(key instanceof ABlobLike<?> blob)) return null;
		for (var entry:selected.entrySet()) {
			if (entry.getKey().toBlob().equals(blob.toBlob())) {
				Region region=entry.getValue();
				return region.delivered?(ALatticeComponent<V>)region.child():null;
			}
		}
		return null;
	}

	/** Routes through registered components only; an unknown path is a no-op. */
	@Override
	public Index<Keyword,ACell> mergeAt(ACell value,ACell... path) {
		if (path.length==0) return super.mergeAt(value,path);
		ALatticeComponent<?> component=child(path[0]);
		if (component!=null) component.mergeAt(value,Arrays.copyOfRange(path,1,path.length));
		return cursor().getOrDefault(null);
	}

	/**
	 * Freezes registrations, prepares, syncs the regions this container made, then
	 * reconciles its own storage with its destination.
	 */
	@Override
	public Index<Keyword,ACell> sync() {
		regions();
		beforeSync();
		return super.sync();
	}

	/**
	 * Prepares state after registrations freeze and before any region syncs.
	 * Failure prevents the sync. This hook can be called concurrently and
	 * must use thread-safe component APIs. A container that is itself a region also
	 * prepares within each attempt of a transaction on its parent, so the hook must
	 * be safe to repeat and must not depend on the attempt committing.
	 */
	protected void beforeSync() {
	}

	/**
	 * Syncs, in registration order, each region this container made from a factory.
	 * A region not yet made has nothing pending, and one made live has nothing to
	 * bring in. Explicit children are never synced here: they belong to whoever
	 * registered them.
	 */
	@Override
	protected void syncChildren() {
		for (Region region:regions().values()) {
			if (region.factory==null) continue;
			ALatticeComponent<?> made=region.component.get();
			if (made!=null) made.sync();
		}
	}

	/** Persists, in registration order, each region this container made from a factory. */
	@Override
	protected void persistChildren(Persister persister) throws IOException {
		for (Region region:regions().values()) {
			if (region.factory==null) continue;
			ALatticeComponent<?> made=region.component.get();
			if (made!=null) made.persist(persister);
		}
	}

	/**
	 * A one-sided change takes that side, including removal. When both sides
	 * changed an unserved key, keep the destination entry. For a served region,
	 * two removals leave it absent and removal against an edit conflicts.
	 * Two present entries go to the child's {@link ALatticeComponent#reconcileStored},
	 * even for equal values. If the child is unavailable, the edits conflict.
	 */
	@Override
	protected Index<Keyword,ACell> reconcile(Index<Keyword,ACell> base,Index<Keyword,ACell> own,Index<Keyword,ACell> other) {
		if (Utils.equals(other,base)) return own;
		return reconcileEntries(base,own,other,(was,mine,theirs) -> {
			if (mine==null && theirs==null) return null;
			var slot=theirs!=null?theirs:mine;
			// A string or blob may occupy a keyword's slot. Preserve the actual stored key.
			Region region=served((ABlobLike<?>)(ACell)slot.getKey());
			if (region==null) return theirs;
			if (mine==null || theirs==null) throw new MergeConflictException("Region "+region.key+" was removed and edited");
			return theirs.withValue(region.reconcile(was==null?null:was.getValue(),mine.getValue(),theirs.getValue()));
		});
	}

	/** Returns the region matching a stored key, by the index's blob comparison, or null. */
	private Region served(ABlobLike<?> key) {
		for (Map.Entry<Keyword,Region> entry:regions().entrySet()) {
			if (entry.getKey().toBlob().equals(key.toBlob())) return entry.getValue();
		}
		return null;
	}
}
