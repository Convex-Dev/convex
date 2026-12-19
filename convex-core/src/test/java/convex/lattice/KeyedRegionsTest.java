package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.MapEntry;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.store.MemoryStore;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;
import convex.lattice.generic.MapLattice;
import convex.lattice.generic.MaxLattice;
import convex.lattice.generic.OwnerKeyLattice;
import convex.lattice.generic.OwnerLattice;
import convex.lattice.generic.SetLattice;
import convex.lattice.generic.SignedLattice;
import convex.test.lattice.ComponentChecks;

/** Properties of composition: selection, isolation, convergence and shared state. */
class KeyedRegionsTest {
	private static final Keyword A=Keyword.intern("a");
	private static final Keyword B=Keyword.intern("b");
	private static final Keyword UNKNOWN=Keyword.intern("unknown");
	private static final Keyword NESTED=Keyword.intern("nested");

	private static class TestRegions extends Regions {
		TestRegions(LatticeHost<Index<Keyword,ACell>> host) { super(host.cursor()); }
		TestRegions(AForkableCursor<Index<Keyword,ACell>> cursor) { super(cursor); }
		Counter counter(Keyword key) { return create(key,(AForkableCursor<AInteger> cursor) -> new Counter(cursor).fork()); }
		Members members(Keyword key) { return create(key,(AForkableCursor<ASet<CVMLong>> cursor) -> new Members(cursor).fork()); }
		TestRegions nested(Keyword key) { return this.<Index<Keyword,ACell>,TestRegions>createRegion(key,TestRegions::new); }
	}

	private static class Counter extends LatticeComponent<AInteger> {
		Counter(AForkableCursor<AInteger> cursor) {
			super(MaxLattice.INSTANCE,cursor);
		}
		@Override public Counter rebind(AForkableCursor<AInteger> cursor) { return new Counter(cursor); }
		@Override public Counter fork() { return rebind(storage.fork()); }
	}

	private static class Members extends LatticeComponent<ASet<CVMLong>> {
		Members(AForkableCursor<ASet<CVMLong>> cursor) {
			super(SetLattice.create(),cursor);
		}
		@Override public Members rebind(AForkableCursor<ASet<CVMLong>> cursor) { return new Members(cursor); }
		@Override public Members fork() { return rebind(storage.fork()); }
	}

	@Test void singleAndMultipleRegionsShareTheSameWorkspaceAndPolicy() {
		var host=LatticeHost.create();
		var single=SingleRegion.create(host.cursor(),A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor).fork());
		var shared=single.component();
		shared.setContext(LatticeContext.EMPTY.withSigningKey(AKeyPair.createSeeded(42)));
		var context=shared.getContext();
		var multiple=new Regions(host.cursor(),Map.of(A,shared));
		var another=new SingleRegion<>(host.cursor(),A,shared);
		assertSame(shared,another.component());
		assertSame(context,shared.getContext());
		host.addApplication(single);
		host.addApplication(multiple);
		host.addApplication(another);
		host.merge(Index.of(A,CVMLong.TWO,UNKNOWN,CVMLong.ONE));
		assertTrue(host.cursor().get().isEmpty());
		assertEquals(CVMLong.TWO,shared.cursor().get());
		assertSame(host.cursor().get(),multiple.sync(),"a container does not sync a child it did not make");
		assertSame(host.cursor().get(),another.sync());
		assertTrue(host.cursor().get().isEmpty());
		assertEquals(Index.of(A,CVMLong.TWO),single.sync(),"the container that made the child syncs it");
	}

	@Test void concreteRegionsComposeAtNestedPathsWithoutCreatingUnusedState() {
		var host=LatticeHost.create();
		var root=new Regions(host.cursor());
		var nested=root.<Index<Keyword,ACell>,Regions>create(NESTED,Regions::new);
		var child=nested.create(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor).fork());
		var alias=new Regions(nested.cursor());
		assertSame(child,alias.add(A,child));
		assertTrue(host.cursor().get().isEmpty());
		root.mergeAt(CVMLong.ONE,NESTED,A);
		assertTrue(host.cursor().get().isEmpty());
		alias.sync();
		assertEquals(Index.of(NESTED,Index.of(A,CVMLong.ONE)),root.sync());
		assertThrows(IllegalStateException.class,() -> root.add(B,child));
	}

	@Test void emptyApplicationIsIdentityForRootAndPathDeliveries() throws Exception {
		var store=new MemoryStore();
		var initial=Index.<Keyword,ACell>of(A,CVMLong.ONE,NESTED,Index.of(B,Strings.create("keep")));
		var host=LatticeHost.create(initial,store);
		var app=new Regions(host.cursor());
		host.addApplication(app);
		for (int i=0;i<12;i++) {
			var incoming=Index.<Keyword,ACell>of(A,CVMLong.create(i),UNKNOWN,Sets.of(i));
			assertSame(initial,host.merge(incoming));
			assertSame(initial,host.mergeAt(incoming));
			assertSame(initial,host.mergeAt(CVMLong.create(i),A));
			assertSame(initial,host.mergeAt(incoming,NESTED,B));
			assertSame(initial,app.sync());
		}
		assertSame(initial,host.merge(null));
		assertNull(store.getRootData(),"application sync never persists the host");
	}

	@Test void aContainerOverASuppliedForkPublishesItLikeAnyComponent() {
		for (boolean moved:List.of(false,true)) {
			var host=LatticeHost.create();
			var draft=host.cursor().fork();
			draft.assoc(B,CVMLong.ONE);
			var app=new Regions(draft);
			if (moved) host.cursor().assoc(UNKNOWN,CVMLong.TWO);
			var expected=moved?Index.of(B,CVMLong.ONE,UNKNOWN,CVMLong.TWO):Index.of(B,CVMLong.ONE);
			assertEquals(expected,app.sync());
			assertEquals(expected,host.cursor().get(),"a concurrent destination change is kept");
			assertEquals(expected,draft.get());
		}
	}

	/** A container that opts into transactions without any factory of its own. */
	private static final class TransactionalRegions extends Regions
			implements TransactionalComponent<Index<Keyword,ACell>,TransactionalRegions> {
		TransactionalRegions(AForkableCursor<Index<Keyword,ACell>> cursor) { super(cursor); }
		private TransactionalRegions(AForkableCursor<Index<Keyword,ACell>> cursor,TransactionalRegions source) { super(cursor,source); }
		@Override public TransactionalRegions rebind(AForkableCursor<Index<Keyword,ACell>> cursor) { return new TransactionalRegions(cursor,this); }
	}

	private static Root<Index<Keyword,ACell>> emptyRoot() { return new Root<>(Index.<Keyword,ACell>none()); }

	@Test void reboundContainerMakesEachChildOnItsOwnCursorWhenNeeded() {
		var root=emptyRoot();
		var made=new AtomicInteger();
		var app=new Regions(root);
		app.create(A,(AForkableCursor<AInteger> cursor) -> {
			made.incrementAndGet();
			return new Counter(cursor);
		});
		var draft=emptyRoot();
		var rebound=app.rebind(draft);
		rebound.sync();
		assertEquals(1,made.get(),"a child nothing needed is not made");
		rebound.mergeAt(CVMLong.ONE,A);
		rebound.mergeAt(CVMLong.TWO,A);
		assertEquals(2,made.get(),"made once, at the first need");
		assertEquals(Index.of(A,CVMLong.TWO),draft.get());
		assertTrue(root.get().isEmpty(),"the source's cursor is untouched");
	}

	@Test void reboundContainerKeepsRegionsAddedToANestedContainer() {
		var root=emptyRoot();
		var app=new Regions(root);
		var nested=app.<Index<Keyword,ACell>,Regions>create(NESTED,Regions::new);
		nested.create(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		var draft=emptyRoot();
		var rebound=app.rebind(draft);
		rebound.mergeAt(CVMLong.ONE,NESTED,A);
		assertEquals(Index.of(NESTED,Index.of(A,CVMLong.ONE)),draft.get());
		var unused=app.rebind(emptyRoot());
		for (var again:List.of(rebound,unused)) {
			var next=emptyRoot();
			again.rebind(next).mergeAt(CVMLong.TWO,NESTED,A);
			assertEquals(Index.of(NESTED,Index.of(A,CVMLong.TWO)),next.get(),"carried through a second rebind");
		}
		assertTrue(root.get().isEmpty());
	}

	@Test void reboundContainerRefusesAnExplicitChildOnlyWhenItIsNeeded() {
		var root=emptyRoot();
		var app=new Regions(root,Map.of(A,new Counter(root.path(A))));
		var draft=emptyRoot();
		var rebound=app.rebind(draft);
		assertSame(draft.get(),rebound.sync());
		assertThrows(UnsupportedOperationException.class,() -> rebound.mergeAt(CVMLong.ONE,A));
		assertTrue(root.get().isEmpty(),"nothing reached the live child");
		assertTrue(draft.get().isEmpty());
	}

	@Test void reboundSingleRegionHasItsOwnChild() {
		var root=emptyRoot();
		var app=SingleRegion.create(root,A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		var draft=emptyRoot();
		var rebound=app.rebind(draft);
		assertNotSame(app.component(),rebound.component());
		assertSame(rebound.component(),rebound.component());
		rebound.component().merge(CVMLong.ONE);
		assertEquals(Index.of(A,CVMLong.ONE),draft.get());
		assertTrue(root.get().isEmpty());
	}

	/** A viewed region takes no delivery, but its container syncs it and transactions span it. */
	@Test void viewedRegionTakesNoDeliveryButIsManagedByItsContainer() {
		var host=LatticeHost.create();
		var viewer=new TransactionalRegions(host.cursor());
		Counter seen=viewer.view(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor).fork());
		viewer.merge(Index.of(A,CVMLong.TWO));
		viewer.mergeAt(CVMLong.TWO,A);
		assertNull(host.cursor().get().get(A),"another application merges a viewed region");
		seen.cursor().set(CVMLong.ONE);
		assertNull(host.cursor().get().get(A),"the view keeps its working copy");
		viewer.sync();
		assertEquals(CVMLong.ONE,host.cursor().get().get(A),"its container syncs what it made");
		viewer.execute(app -> {
			Counter counter=app.registered(A);
			counter.cursor().set(CVMLong.create(3));
		});
		assertEquals(CVMLong.create(3),host.cursor().get().get(A),"a transaction spans the viewed region");
	}

	/** Entries of a map, reconciled three-way so that each side keeps what only it changed. */
	private static class Entries extends LatticeComponent<AHashMap<ACell,AInteger>> {
		Entries(AForkableCursor<AHashMap<ACell,AInteger>> cursor) {
			super(MapLattice.create(MaxLattice.INSTANCE),cursor);
		}
		@Override public Entries rebind(AForkableCursor<AHashMap<ACell,AInteger>> cursor) { return new Entries(cursor); }
		@Override public Entries fork() { return rebind(storage.fork()); }

		@Override protected AHashMap<ACell,AInteger> reconcile(AHashMap<ACell,AInteger> base,
				AHashMap<ACell,AInteger> own,AHashMap<ACell,AInteger> other) {
			return reconcileEntries(base,own,other,(key,was,mine,theirs) -> MapEntry.create(key,
				MaxLattice.INSTANCE.merge((mine==null)?null:mine.getValue(),(theirs==null)?null:theirs.getValue())));
		}
	}

	/** A view whose component reconciles three-way keeps the merging application's changes, removal included. */
	@Test void viewedRegionReconcilingThreeWayKeepsTheMergingApplicationsRemoval() {
		ACell first=Strings.create("first");
		ACell second=Strings.create("second");
		ACell third=Strings.create("third");
		var host=LatticeHost.create();
		host.cursor().set(Index.of(A,Maps.of(first,CVMLong.ONE,second,CVMLong.ONE)));
		var holder=new Regions(host.cursor());
		Entries held=holder.create(A,Entries::new);
		host.addApplication(holder);
		var viewer=new Regions(host.cursor().fork());
		Entries seen=viewer.view(A,Entries::new);
		seen.cursor().update(entries -> entries.assoc(first,CVMLong.TWO).assoc(third,CVMLong.ONE));
		held.cursor().update(entries -> entries.dissoc(second).assoc(first,CVMLong.create(3)));
		viewer.sync();
		assertEquals(Maps.of(first,CVMLong.create(3),third,CVMLong.ONE),host.cursor().get().get(A),
			"an entry changed on one side takes that side, and one changed on both is joined");
	}

	@Test void containerTransactsOnAnOrdinaryRoot() {
		var root=emptyRoot();
		var app=new TransactionalRegions(root);
		app.create(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		assertThrows(IllegalStateException.class,() -> app.execute(draft -> {
			draft.mergeAt(CVMLong.ONE,A);
			assertEquals(Index.of(A,CVMLong.ONE),draft.cursor().get());
			assertTrue(root.get().isEmpty(),"private until commit");
			throw new IllegalStateException();
		}));
		assertTrue(root.get().isEmpty(),"a failed attempt leaves nothing");
		app.execute(draft -> draft.mergeAt(CVMLong.TWO,A));
		assertEquals(Index.of(A,CVMLong.TWO),root.get());
		app.exclusive().execute(draft -> draft.mergeAt(CVMLong.create(3),A));
		assertEquals(Index.of(A,CVMLong.create(3)),root.get(),"exclusive use needs nothing special of the root");
	}

	@Test void containersKeepTheComponentMergeRules() {
		var app=new Regions(emptyRoot());
		app.create(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		app.create(B,(AForkableCursor<ASet<CVMLong>> cursor) -> new Members(cursor));
		assertNull(ComponentChecks.checkCommutingDeliveries(app,Index.<Keyword,ACell>of(A,CVMLong.create(300),B,Sets.of(1)),Index.<Keyword,ACell>of(A,CVMLong.create(500),B,Sets.of(2))));
		assertNull(ComponentChecks.checkRefusedDeliveries(app,Index.<Keyword,ACell>of(A,CVMLong.create(300)),Index.<Keyword,ACell>of(UNKNOWN,CVMLong.create(900)),
			CVMLong.ONE,Maps.of(A,CVMLong.create(900))));

		var single=SingleRegion.create(emptyRoot(),A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		assertNull(ComponentChecks.checkCommutingDeliveries(single,Index.<Keyword,ACell>of(A,CVMLong.create(300)),Index.<Keyword,ACell>of(A,CVMLong.create(500))));
	}

	@Test void eachRegionMergesItsOwnDeliveries() {
		var app=new Regions(Root.create(Index.<Keyword,ACell>of(A,CVMLong.create(300),B,Sets.of(1))));
		var counter=app.create(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		var members=app.create(B,(AForkableCursor<ASet<CVMLong>> cursor) -> new Members(cursor));
		// Regions of different types, each given values it takes and values it keeps its own over
		assertNull(ComponentChecks.checkChildDeliveries(app,A,counter,CVMLong.create(500),CVMLong.create(100),null));
		assertNull(ComponentChecks.checkChildDeliveries(app,B,members,Sets.of(2),Sets.of(1)));
	}

	@Test void childDeliveryCheckReportsAContainerThatChecksOrMergesForItsChild() {
		Index<Keyword,ACell> held=Index.of(A,CVMLong.create(300));
		var checking=new IndexOnlyRegions(Root.create(held));
		var checked=checking.create(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		assertNotNull(ComponentChecks.checkChildDeliveries(checking,A,checked,CVMLong.create(500)));

		var overwriting=new OverwritingRegions(Root.create(held));
		var bypassed=overwriting.create(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		assertNotNull(ComponentChecks.checkChildDeliveries(overwriting,A,bypassed,CVMLong.create(100)));
	}

	/** Regions that wrongly assume every region holds an index, dropping any other region value delivered whole. */
	private static class IndexOnlyRegions extends Regions {
		IndexOnlyRegions(AForkableCursor<Index<Keyword,ACell>> cursor) { super(cursor); }
		IndexOnlyRegions(AForkableCursor<Index<Keyword,ACell>> cursor,Regions source) { super(cursor,source); }
		@Override public IndexOnlyRegions rebind(AForkableCursor<Index<Keyword,ACell>> cursor) { return new IndexOnlyRegions(cursor,this); }
		@SuppressWarnings("unchecked")
		@Override public Index<Keyword,ACell> merge(ACell value) {
			Index<Keyword,ACell> incoming=(Index<Keyword,ACell>)value;
			Index<Keyword,ACell> checked=incoming;
			for (long i=0;incoming!=null && i<incoming.count();i++) {
				MapEntry<Keyword,ACell> entry=incoming.entryAt(i);
				if (!(entry.getValue() instanceof Index)) checked=checked.dissoc(entry.getKey());
			}
			return super.merge(checked);
		}
	}

	/** Regions that wrongly take each region value delivered whole as it is, without the region's merge. */
	private static class OverwritingRegions extends Regions {
		OverwritingRegions(AForkableCursor<Index<Keyword,ACell>> cursor) { super(cursor); }
		OverwritingRegions(AForkableCursor<Index<Keyword,ACell>> cursor,Regions source) { super(cursor,source); }
		@Override public OverwritingRegions rebind(AForkableCursor<Index<Keyword,ACell>> cursor) { return new OverwritingRegions(cursor,this); }
		@SuppressWarnings("unchecked")
		@Override public Index<Keyword,ACell> merge(ACell value) {
			Index<Keyword,ACell> incoming=(Index<Keyword,ACell>)value;
			if (incoming==null) return cursor().getOrDefault(null);
			return cursor().updateAndGet(own -> {
				Index<Keyword,ACell> result=(own==null)?Index.none():own;
				for (long i=0;i<incoming.count();i++) result=result.assoc(incoming.entryAt(i).getKey(),incoming.entryAt(i).getValue());
				return result;
			});
		}
	}

	@Test void containerForksLikeAnyComponentThatRebinds() {
		var root=emptyRoot();
		var app=new Regions(root);
		app.create(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		var fork=app.fork();
		fork.mergeAt(CVMLong.TWO,A);
		assertTrue(root.get().isEmpty(),"the fork's regions write into the fork");
		fork.sync();
		assertEquals(Index.of(A,CVMLong.TWO),root.get());
	}

	@Test void childrenAndASuppliedForkPublishTogether() {
		var host=LatticeHost.create();
		var draft=host.cursor().fork();
		AtomicInteger preparations=new AtomicInteger();
		var app=new TestRegions(draft) {
			@Override protected void beforeSync() { preparations.incrementAndGet(); }
		};
		var child=app.counter(A);
		child.cursor().set(CVMLong.ONE);
		draft.assoc(B,CVMLong.TWO);
		host.cursor().assoc(UNKNOWN,CVMLong.create(3));
		var expected=Index.of(A,CVMLong.ONE,B,CVMLong.TWO,UNKNOWN,CVMLong.create(3));
		assertEquals(expected,app.sync());
		assertEquals(1,preparations.get());
		assertEquals(expected,host.cursor().get(),"the region, the fork's own edit and the destination's change all survive");
		assertThrows(IllegalStateException.class,() -> app.counter(UNKNOWN));
	}

	@Test void emptyAndUnusedNestedApplicationsDoNotCreateContainers() {
		var host=LatticeHost.<Index<Keyword,ACell>>create(null,null);
		var app=new TestRegions(host);
		var nested=app.nested(NESTED);
		var counter=nested.counter(A);
		assertNull(host.cursor().get());
		assertNull(counter.cursor().get());
		app.merge(Index.of(UNKNOWN,CVMLong.ONE));
		app.mergeAt(CVMLong.ONE,NESTED,UNKNOWN);
		app.sync();
		assertNull(host.cursor().get(),"construction, reads and unchanged syncs are inert");
		app.mergeAt(CVMLong.TWO,NESTED,A);
		assertNull(host.cursor().get(),"incoming changes remain staged");
		assertEquals(CVMLong.TWO,counter.cursor().get());
		app.sync();
		assertEquals(Index.of(NESTED,Index.of(A,CVMLong.TWO)),host.cursor().get());
	}

	@Test void creationCanBeRefusedWithoutPreventingReadsOrLosingPendingEdits() {
		var root=new Root<Index<Keyword,ACell>>();
		var app=new TestRegions(root) {
			@Override protected Index<Keyword,ACell> createContainer() {
				throw new UnsupportedOperationException("Explicit initialisation required");
			}
		};
		var child=app.counter(A);
		assertNull(child.cursor().get());
		child.cursor().set(null);
		app.merge(Index.of(UNKNOWN,CVMLong.ONE));
		app.mergeAt(CVMLong.ONE,UNKNOWN);
		assertThrows(UnsupportedOperationException.class,app::sync,
			"an unchanged region's sync writes its place, which cannot be created");
		assertNull(root.get());
		app.mergeAt(CVMLong.TWO,A);
		assertThrows(UnsupportedOperationException.class,app::sync);
		assertNull(root.get());
		assertEquals(CVMLong.TWO,child.cursor().get(),"Failed publication retains the pending child value");
		root.set(Index.of(UNKNOWN,CVMLong.ONE));
		assertEquals(Index.of(A,CVMLong.TWO,UNKNOWN,CVMLong.ONE),app.sync());
	}

	@Test void nestedChildWritesPreserveBothContainersInitialEntries() {
		var root=new Root<Index<Keyword,ACell>>();
		var opaque=Strings.intern("future region");
		var app=new Regions(root) {
			@Override protected Index<Keyword,ACell> createContainer() {
				return Index.of(UNKNOWN,opaque);
			}
		};
		var nested=app.create(NESTED,(AForkableCursor<Index<Keyword,ACell>> cursor) -> new Regions(cursor) {
			@Override protected Index<Keyword,ACell> createContainer() {
				return Index.of(A,CVMLong.ONE,B,opaque);
			}
		});
		var child=nested.create(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		assertNull(root.get());
		assertFalse(child.cursor().exists());
		child.cursor().set(CVMLong.ONE); // Even an entry matching the initial value must retain its siblings.
		assertEquals(Index.of(UNKNOWN,opaque,NESTED,Index.of(A,CVMLong.ONE,B,opaque)),root.get());
		var before=root.get();
		child.cursor().set(CVMLong.ONE);
		assertSame(before,app.sync());
	}

	@Test void childAccessRejectsIncompatibleContainersWithoutReplacement() {
		var root=new Root<ACell>();
		var app=new Regions(root.path());
		var nested=app.<Index<Keyword,ACell>,Regions>create(NESTED,Regions::new);
		var child=nested.create(A,(AForkableCursor<AInteger> cursor) -> new Counter(cursor));
		for (ACell bad:List.of(CVMLong.ONE,Maps.empty(),Index.of(NESTED,CVMLong.ONE),Index.of(NESTED,Maps.empty()))) {
			root.set(bad);
			assertThrows(IllegalStateException.class,() -> child.cursor().get());
			assertThrows(IllegalStateException.class,() -> child.cursor().set(CVMLong.TWO));
			assertSame(bad,root.get());
		}
	}

	@Test void projectingIncomingDataToInterestsDoesNotChangeTheResult() {
		for (int i=0;i<8;i++) {
			var fullHost=LatticeHost.create();
			var projectedHost=LatticeHost.create();
			var full=new TestRegions(fullHost);
			var projected=new TestRegions(projectedHost);
			full.counter(A);
			full.members(B);
			projected.counter(A);
			projected.members(B);
			var incoming=Index.<Keyword,ACell>of(A,CVMLong.create(i),B,Sets.of(i));
			full.merge(incoming.assoc(UNKNOWN,Strings.create("unrelated")));
			projected.merge(incoming);
			assertEquals(incoming,full.sync());
			assertEquals(projected.sync(),fullHost.cursor().get());
		}
	}

	@Test void rootAndPathDeliveriesHaveTheSameMeaningIncludingRepeatedExchange() {
		var rootHost=LatticeHost.create();
		var pathHost=LatticeHost.create();
		var root=new TestRegions(rootHost);
		var paths=new TestRegions(pathHost);
		root.nested(NESTED).members(A);
		paths.nested(NESTED).members(A);
		rootHost.addApplication(root);
		pathHost.addApplication(paths);
		for (int i=0;i<8;i++) {
			var members=Sets.<CVMLong>of(i);
			var incoming=Index.<Keyword,ACell>of(NESTED,Index.of(A,members));
			rootHost.merge(incoming);
			rootHost.merge(incoming);
			// Index keys have blob equality, including string path aliases.
			pathHost.mergeAt(members,Strings.create("nested"),Strings.create("a"));
			assertEquals(root.sync(),paths.sync());
			var before=rootHost.cursor().get();
			rootHost.merge(incoming);
			assertEquals(before,root.sync(),"repeating an accepted value is idempotent");
		}
	}

	@Test void independentRegionsCommuteAndPreserveEveryUnregisteredValue() {
		for (boolean reverse:List.of(false,true)) {
			var opaque=Index.of(UNKNOWN,Strings.create("opaque"));
			var host=LatticeHost.create(Index.<Keyword,ACell>of(UNKNOWN,opaque),null);
			var first=new TestRegions(host);
			var second=new TestRegions(host);
			first.counter(A).cursor().set(CVMLong.TWO);
			second.members(B).cursor().set(Sets.of(1,2));
			if (reverse) { second.sync(); first.sync(); }
			else { first.sync(); second.sync(); }
			var expected=Index.of(UNKNOWN,opaque,A,CVMLong.TWO,B,Sets.of(1,2));
			assertEquals(expected,host.cursor().get());
			assertSame(opaque,host.cursor().get().get(UNKNOWN));
			assertEquals(expected,first.sync());
			assertEquals(expected,second.sync());
		}
	}

	@Test void nestedPublicationNeverRestoresAStaleSiblingOrADeletedRegion() {
		var host=LatticeHost.create(Index.<Keyword,ACell>of(NESTED,Index.of(A,CVMLong.ONE,B,CVMLong.ONE),
			UNKNOWN,Strings.create("removed later")),null);
		var app=new TestRegions(host);
		var nested=app.nested(NESTED);
		nested.counter(A).cursor().set(CVMLong.TWO);
		// Another application replaces B and removes an unrelated root region.
		host.cursor().set(Index.of(NESTED,Index.of(A,CVMLong.ONE,B,CVMLong.create(9))));
		assertEquals(Index.of(NESTED,Index.of(A,CVMLong.TWO,B,CVMLong.create(9))),app.sync());
		assertNull(host.cursor().get().get(UNKNOWN));
	}

	@Test void overlappingIndependentComponentsConvergeInEitherPublicationOrder() {
		for (boolean reverse:List.of(false,true)) {
			var host=LatticeHost.create();
			var first=new TestRegions(host);
			var second=new TestRegions(host);
			first.members(A).merge(Sets.of(1,2));
			second.members(A).merge(Sets.of(2,3));
			if (reverse) { second.sync(); first.sync(); }
			else { first.sync(); second.sync(); }
			assertEquals(Index.of(A,Sets.of(1,2,3)),host.cursor().get());
		}
	}

	@Test void publicationRetriesPreserveConcurrentUnregisteredWrites() {
		AtomicInteger attempts=new AtomicInteger();
		// Every changed write lands through install, allowing a race at the commit boundary.
		var root=new Root<>(Index.<Keyword,ACell>none()) {
			@Override protected boolean install(Index<Keyword,ACell> held,Index<Keyword,ACell> value) {
				if (attempts.incrementAndGet()==1) set(get().assoc(UNKNOWN,CVMLong.TWO));
				return super.install(held,value);
			}
		};
		var host=new LatticeHost<>(root,null);
		var app=new TestRegions(host);
		app.counter(A).cursor().set(CVMLong.ONE);
		assertEquals(Index.of(A,CVMLong.ONE,UNKNOWN,CVMLong.TWO),app.sync());
		assertEquals(2,attempts.get(),"the write was retried against the racing root");
	}

	@Test void sharedComponentsRetainWorkingStatePolicyAndDestination() {
		var host=LatticeHost.create();
		var first=new TestRegions(host);
		var shared=first.members(A);
		var policy=LatticeContext.create(null,AKeyPair.createSeeded(615));
		shared.setContext(policy);
		shared.merge(Sets.of(1));
		var second=new TestRegions(host);
		assertSame(shared,second.region(A,shared));
		assertSame(policy,shared.getContext(),"registration must not configure shared children");
		assertEquals(Sets.of(1),shared.cursor().get());
		host.addApplication(first);
		host.addApplication(second);
		host.merge(Index.of(A,Sets.of(2)));
		assertEquals(Sets.of(1,2),shared.cursor().get(),"duplicate delivery is harmless for a lattice merge");
		assertEquals(Index.none(),host.cursor().get());
		assertSame(host.cursor().get(),second.sync(),"a container does not publish a shared child it did not make");
		assertEquals(Index.of(A,Sets.of(1,2)),first.sync(),"the container that made it does");
		assertSame(host.cursor().get(),first.sync(),"repeated publication is a no-op");
		assertSame(policy,shared.getContext());
	}

	@Test void factoriesBindPolicyExplicitlyToTheirAdapters() {
		var host=LatticeHost.create();
		var policy=LatticeContext.create(null,AKeyPair.createSeeded(616));
		var app=new TestRegions(host);
		var child=app.nested(NESTED).create(A,(AForkableCursor<AInteger> cursor) -> {
			var counter=new Counter(cursor);
			counter.setContext(policy);
			return counter;
		});
		assertSame(policy,child.getContext());
		assertSame(LatticeContext.EMPTY,app.counter(B).getContext());
	}

	@Test void absenceDoesNotMeanNullAndCustomChildBehaviourIsUsedForBothRoutes() {
		var host=LatticeHost.create();
		var app=new TestRegions(host);
		AtomicInteger deliveries=new AtomicInteger();
		app.createRegion(A,(AForkableCursor<ACell> destination) -> new ALatticeComponent<ACell>(destination) {
			@Override public ACell merge(ACell incoming) {
				deliveries.incrementAndGet();
				// A domain rule, deliberately different from any inferred lattice merge.
				if (incoming==null || CVMLong.TWO.equals(incoming)) cursor().set(incoming);
				return cursor().getOrDefault(null);
			}
		});
		app.merge(Index.of(A,CVMLong.ONE));
		assertNull(host.cursor().get().get(A));
		app.mergeAt(CVMLong.TWO,A);
		assertEquals(CVMLong.TWO,host.cursor().get().get(A));
		app.merge(Index.none());
		assertEquals(2,deliveries.get());
		assertEquals(CVMLong.TWO,host.cursor().get().get(A));
		app.merge(Index.of(A,null));
		assertEquals(3,deliveries.get());
		assertNull(host.cursor().get().get(A),"explicit null reaches the custom child");
	}

	@Test void invalidRootIsRejectedBeforeAnyChildReceivesIt() {
		var host=LatticeHost.create();
		var app=new TestRegions(host);
		var child=app.counter(A);
		app.merge(CVMLong.ONE);
		app.mergeAt(CVMLong.ONE);
		app.mergeAt(Maps.of(A,CVMLong.ONE));
		assertNull(child.cursor().get());
		assertEquals(Index.none(),host.cursor().get());
	}

	@Test void configurationRejectsDuplicatesAndFreezesAtFirstUse() {
		for (int operation=0;operation<4;operation++) {
			var app=new TestRegions(LatticeHost.create());
			var child=app.counter(A);
			assertThrows(IllegalArgumentException.class,() -> app.region(A,child));
			switch (operation) {
				case 0 -> app.merge(null);
				case 1 -> app.mergeAt(CVMLong.ONE,UNKNOWN);
				case 2 -> app.mergeAt(CVMLong.ONE,CVMLong.ZERO);
				default -> app.sync();
			}
			assertThrows(IllegalStateException.class,() -> app.region(B,child));
			assertThrows(IllegalStateException.class,() -> app.counter(B));
			var other=new TestRegions(LatticeHost.create());
			assertSame(child,other.region(A,child),"freezing one registry does not freeze the shared child");
		}
	}

	@Test void signedRegionsRequireAuthorisedEnvelopesForBothDeliveryForms() {
		var owner=AKeyPair.createSeeded(617);
		var stranger=AKeyPair.createSeeded(618);
		var payload=Sets.<CVMLong>of(1);
		List<SignedLattice<ASet<CVMLong>>> rules=List.of(
			OwnerKeyLattice.create(SetLattice.<CVMLong>create()).signingFor(owner.getAccountKey()),
			OwnerLattice.create(SetLattice.<CVMLong>create()).signingFor(owner.getAccountKey()));
		for (var rule:rules) {
			var host=LatticeHost.create();
			var app=new TestRegions(host);
			var child=app.createRegion(A,(AForkableCursor<SignedData<ASet<CVMLong>>> region) -> new SignedComponent<>(rule,region,owner::signData));
			app.merge(Index.of(A,stranger.signData(payload)));
			app.mergeAt(stranger.signData(payload),A);
			assertNull(child.cursor().get());
			app.mergeAt(payload,A);
			app.mergeAt(payload,A,Keywords.VALUE);
			assertNull(child.cursor().get(),"delivery cannot cross a signature boundary");
			app.merge(Index.of(A,owner.signData(payload)));
			app.mergeAt(owner.signData(Sets.<CVMLong>of(2)),A);
			assertEquals(Sets.of(1,2),child.cursor().get());
			assertEquals(Index.none(),host.cursor().get());
			app.sync();
			SignedData<?> result=(SignedData<?>)host.cursor().get().get(A);
			assertEquals(Sets.of(1,2),result.getValue());
			assertEquals(owner.getAccountKey(),result.getAccountKey());
			assertTrue(result.checkSignature());
		}
	}

	@Test void applicationPublicationDoesNotImplyHostPersistence() throws Exception {
		var store=new MemoryStore();
		var host=LatticeHost.create(store);
		var app=new TestRegions(host);
		app.counter(A).merge(CVMLong.TWO);
		app.sync();
		assertNull(store.getRootData());
		host.sync();
		assertEquals(Index.of(A,CVMLong.TWO),store.getRootData());
	}

	@Test void persistingAContainerPersistsTheRegionsItMadeWithoutPublishingThem() throws Exception {
		var store=new MemoryStore();
		var host=LatticeHost.create(store);
		var app=new TestRegions(host);
		// Too large to embed, so the store holds it under its own hash
		ASet<CVMLong> members=Sets.empty();
		for (long i=0;i<200;i++) members=members.include(CVMLong.create(1000+i));
		var region=app.members(A);
		region.merge(members);
		assertNull(store.refForHash(members.getHash()));

		app.persist(host::persist);

		assertNotNull(store.refForHash(members.getHash()),"The region's working copy is in the store");
		assertEquals(members,region.value());
		assertTrue(host.cursor().get().isEmpty(),"Persisting publishes nothing");
	}

	@Test void mergeOrderAndPublicationFrequencyDoNotChangeConvergentResults() {
		int[][] orders={{1,2,3},{1,3,2},{2,1,3},{2,3,1},{3,1,2},{3,2,1}};
		for (var order:orders) {
			for (boolean publishEach:List.of(false,true)) {
				var host=LatticeHost.create();
				var app=new TestRegions(host);
				app.counter(A);
				app.members(B);
				for (int value:order) {
					app.merge(Index.of(A,CVMLong.create(value),B,Sets.of(value),UNKNOWN,CVMLong.ONE));
					if (publishEach) app.sync();
				}
				assertEquals(Index.of(A,CVMLong.create(3),B,Sets.of(1,2,3)),app.sync());
			}
		}
	}

	@Test void liveChildrenControlTheirOwnVisibility() {
		var host=LatticeHost.create();
		var app=new TestRegions(host);
		app.createRegion(A,(AForkableCursor<AInteger> destination) ->
			LatticeComponent.live(MaxLattice.INSTANCE,destination,LatticeContext.EMPTY));
		host.addApplication(app);
		host.merge(Index.of(A,CVMLong.TWO,UNKNOWN,CVMLong.ONE));
		assertEquals(Index.of(A,CVMLong.TWO),host.cursor().get());
		assertSame(host.cursor().get(),app.sync());
	}

	@Test void failedChildPublicationLeavesEarlierWorkAndLaterChildrenPending() {
		var host=LatticeHost.create();
		var app=new TestRegions(host);
		app.counter(A).cursor().set(CVMLong.ONE);
		app.createRegion(B,(AForkableCursor<ACell> destination) -> new ALatticeComponent<ACell>(destination) {
			@Override public ACell sync() { throw new IllegalStateException("publication failed"); }
		});
		var pending=app.counter(UNKNOWN);
		pending.cursor().set(CVMLong.TWO);
		assertThrows(IllegalStateException.class,app::sync);
		assertEquals(Index.of(A,CVMLong.ONE),host.cursor().get());
		assertEquals(CVMLong.TWO,pending.cursor().get());
	}

	/** Regions whose editing view refuses writes. */
	private static class ReadOnlyRegions extends Regions {
		private final AForkableCursor<Index<Keyword,ACell>> editing;
		final Counter constructed;
		final Counter added;

		ReadOnlyRegions(AForkableCursor<Index<Keyword,ACell>> cursor,Counter elsewhere) {
			super(cursor);
			editing=super.cursor().readOnly();
			constructed=create(A,(AForkableCursor<AInteger> region) -> new Counter(region));
			added=add(B,elsewhere);
		}

		@Override protected AForkableCursor<Index<Keyword,ACell>> cursor() { return editing; }
	}

	/** A constructed child edits through its parent's editing view; an added child keeps its own binding. */
	@Test void constructedChildrenEditThroughTheParentsEditingView() {
		var root=Root.<Index<Keyword,ACell>>create(null);
		var elsewhere=Root.<AInteger>create(null);
		var app=new ReadOnlyRegions(root,new Counter(elsewhere));
		assertThrows(ReadOnlyCursorException.class,() -> app.constructed.cursor().set(CVMLong.ONE));
		assertNull(root.get(),"the parent's editing view refused the child's edit");
		app.added.cursor().set(CVMLong.ONE);
		assertEquals(CVMLong.ONE,elsewhere.get());
	}
}
