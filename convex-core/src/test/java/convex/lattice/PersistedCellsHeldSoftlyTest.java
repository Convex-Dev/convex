package convex.lattice;

import static convex.test.HeldCells.assertHeldSoftly;
import static convex.test.HeldCells.assertOnlyStrongAround;
import static convex.test.HeldCells.assertReadableFrom;
import static convex.test.HeldCells.strongCells;
import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import convex.core.crypto.AKeyPair;
import convex.core.data.ABlob;
import convex.core.data.ABlobLike;
import convex.core.data.Blob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Blobs;
import convex.core.data.Cells;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.RefSoft;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.store.MemoryStore;
import convex.core.store.Persister;
import convex.etch.EtchStore;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.BoundaryCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.Root;
import convex.lattice.cursor.SignedCursor;
import convex.lattice.cursor.Transactions;
import convex.lattice.generic.FunctionLattice;
import convex.lattice.generic.MapLattice;
import convex.test.Persisters;
import convex.test.Samples;

/**
 * Saved data leaves memory only once whoever holds it has switched to the persisted
 * cells, so each test checks what is held at one named stage. References are
 * inspected directly, which says what the collector may reclaim without running it.
 * Races are injected through the callbacks each stage already takes.
 */
public class PersistedCellsHeldSoftlyTest {

	private static final CVMLong GROUP=CVMLong.create(0);
	private static final Keyword SIGNED=Keyword.intern("signed");
	private static final Keyword CHILD=Keyword.intern("child");
	private static final AKeyPair SIGNER=AKeyPair.createSeeded(1234);

	private EtchStore store=Samples.TEST_STORE;

	/** Host sync owns the retained root; plain cursor persistence can use the shared store. */
	private EtchStore hostStore() {
		if (store==Samples.TEST_STORE) {
			try {
				store=EtchStore.createTemp("persisted-cells-held-softly");
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
		return store;
	}

	@AfterEach void closeStore() {
		if (store!=Samples.TEST_STORE) store.close();
	}

	// ===== Data =====

	/** Large enough to be stored under its own hash rather than embedded. */
	private static ABlob blob(long seed) {
		return Blobs.createRandom(new Random(seed),1000);
	}

	/** Nested maps of branch cells, big enough that each map is itself a tree of nodes. */
	private static AHashMap<ACell,ACell> tree() {
		AHashMap<ACell,ACell> root=Maps.empty();
		for (long group=0;group<3;group++) {
			AHashMap<ACell,ACell> entries=Maps.empty();
			for (long i=0;i<40;i++) entries=entries.assoc(CVMLong.create(i),blob(group*100+i));
			root=root.assoc(CVMLong.create(group),entries);
		}
		return root;
	}

	/** Adds a nested entry, rebuilding only the cells on its path. */
	@SuppressWarnings("unchecked")
	private static AHashMap<ACell,ACell> with(AHashMap<ACell,ACell> root,long seed) {
		AHashMap<ACell,ACell> entries=(AHashMap<ACell,ACell>)root.get(GROUP);
		return root.assoc(GROUP,entries.assoc(CVMLong.create(seed),blob(seed)));
	}

	@SuppressWarnings("unchecked")
	private static boolean holds(AHashMap<ACell,ACell> root,long seed) {
		AHashMap<ACell,ACell> entries=(AHashMap<ACell,ACell>)root.get(GROUP);
		return blob(seed).equals(entries.get(CVMLong.create(seed)));
	}

	private LatticeHost<AHashMap<ACell,ACell>> savedHost() {
		var host=LatticeHost.create(tree(),hostStore());
		host.sync();
		return host;
	}

	private static void write(LatticeHost<AHashMap<ACell,ACell>> host,long seed) {
		host.cursor().updateAndGet(root -> with(root,seed));
	}

	private static <T> T result(Future<T> work) {
		try { return work.get(10,TimeUnit.SECONDS); }
		catch (Exception e) { throw new AssertionError(e); }
	}

	// ===== Cursors under test =====

	private void persist(AForkableCursor<?> cursor) {
		try { cursor.persist(store); }
		catch (IOException e) { throw new UncheckedIOException(e); }
	}

	/** A root holding the saved cells of {@link #tree()}. */
	private Root<AHashMap<ACell,ACell>> savedRoot() {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());
		persist(root);
		return root;
	}

	/** Runs the action the first time only, since the callbacks it is injected into may repeat. */
	private static Runnable once(Runnable action) {
		var done=new AtomicBoolean();
		return () -> { if (done.compareAndSet(false,true)) action.run(); };
	}

	private static final Runnable NOTHING=() -> {};

	/** One way of making a local edit, with a point part-way through at which something else can land. */
	private interface EditAction {
		void apply(AForkableCursor<AHashMap<ACell,ACell>> cursor,long seed,Runnable during);
	}

	private record Edit(String name,EditAction action) {
		void apply(AForkableCursor<AHashMap<ACell,ACell>> cursor,long seed,Runnable during) {
			action.apply(cursor,seed,during);
		}
		@Override public String toString() { return name; }
	}

	/** Edits made by a function the cursor runs, and runs again on the cells it then holds. */
	static Stream<Edit> updateFunctions() {
		return Stream.of(
			new Edit("update function",(cursor,seed,during) -> cursor.updateAndGet(root -> {
				during.run();
				return with(root,seed);
			})),
			new Edit("update through a path",(cursor,seed,during) -> cursor.<AHashMap<ACell,ACell>>path(GROUP).updateAndGet(entries -> {
				during.run();
				return entries.assoc(CVMLong.create(seed),blob(seed));
			})));
	}

	/** Every edit, including those that hand the cursor a finished value built from the cells they read. */
	static Stream<Edit> edits() {
		return Stream.concat(updateFunctions(),Stream.of(
			new Edit("compare and set",(cursor,seed,during) -> {
				var read=cursor.get();
				during.run();
				if (!cursor.compareAndSet(read,with(read,seed))) {
					var saved=cursor.get();
					assertNotSame(read,saved);
					assertEquals(read,saved);
					assertTrue(cursor.compareAndSet(saved,with(saved,seed)));
				}
			}),
			new Edit("transaction",(cursor,seed,during) -> Transactions.execute(cursor,draft -> {
				during.run();
				draft.updateAndGet(root -> with(root,seed));
			})),
			new Edit("exclusive transaction",(cursor,seed,during) -> Transactions.executeExclusively(cursor,draft -> {
				during.run();
				draft.updateAndGet(root -> with(root,seed));
			}))));
	}

	/** One way of binding a component to storage: sharing it, or over a working copy of its own. */
	private record Binding(String name,boolean ownCopy,Function<LatticeHost<AHashMap<ACell,ACell>>,Working> bind) {
		@Override public String toString() { return name; }
	}

	static Stream<Binding> bindings() {
		return Stream.of(
			new Binding("live over the host root",false,host -> new Working(host.cursor())),
			new Binding("over a path",false,host -> new Working(host.cursor().path(CHILD))),
			new Binding("over a map entry",false,host -> new Working(new MapComponent<>(host.cursor()).entry(CHILD))),
			new Binding("over a signed view",false,host -> new Working(signed(host))),
			new Binding("over a root of its own",true,host -> new Working(Cursors.root(host.cursor().get()))),
			new Binding("over a fork",true,host -> new Working(host.cursor().fork())),
			new Binding("over a fork of a path",true,host -> new Working(host.cursor().<AHashMap<ACell,ACell>>path(CHILD).fork())),
			new Binding("over a fork of a fork",true,host -> new Working(host.cursor().fork().fork())),
			new Binding("over a fork of a signed view",true,host -> new Working(signed(host).fork())),
			new Binding("made by fork()",true,host -> new Working(host.cursor()).fork()),
			new Binding("made by fork() of a forked component",true,host -> new Working(host.cursor().fork()).fork()));
	}

	/** A signing view of the value in the host's signed slot. */
	private static AForkableCursor<AHashMap<ACell,ACell>> signed(LatticeHost<AHashMap<ACell,ACell>> host) {
		AForkableCursor<SignedData<AHashMap<ACell,ACell>>> slot=new MapComponent<>(host.cursor()).entry(SIGNED);
		return SignedCursor.create(slot,SIGNER);
	}

	/** One way of writing a whole value. */
	private record Write(String name,boolean replaceEqual,BiConsumer<AForkableCursor<AHashMap<ACell,ACell>>,AHashMap<ACell,ACell>> action) {
		@Override public String toString() { return name; }
	}

	static Stream<Write> writes() {
		return Stream.of(
			new Write("set",true,(cursor,value) -> cursor.set(value)),
			new Write("getAndSet",true,(cursor,value) -> cursor.getAndSet(value)),
			new Write("update function",true,(cursor,value) -> cursor.updateAndGet(current -> value)),
			new Write("compare and set",true,(cursor,value) -> assertTrue(cursor.compareAndSet(cursor.get(),value))),
			new Write("transaction",false,(cursor,value) -> Transactions.execute(cursor,draft -> draft.set(value))),
			new Write("exclusive transaction",false,(cursor,value) -> Transactions.executeExclusively(cursor,draft -> draft.set(value))));
	}

	// ===== Components under test =====

	private static class Working extends ALatticeComponent<AHashMap<ACell,ACell>> {
		AHashMap<ACell,ACell> mergedBase;
		AHashMap<ACell,ACell> mergedOwn;

		Working(AForkableCursor<AHashMap<ACell,ACell>> cursor) {
			super(cursor);
		}

		@Override public Working rebind(AForkableCursor<AHashMap<ACell,ACell>> cursor) { return new Working(cursor); }

		@Override public Working fork() { return rebind(storage.fork()); }

		void edit(long seed) {
			cursor().updateAndGet(root -> with(root,seed));
		}

		AHashMap<ACell,ACell> held() {
			return storage().get();
		}

		@Override protected AHashMap<ACell,ACell> reconcile(
				AHashMap<ACell,ACell> base,AHashMap<ACell,ACell> own,AHashMap<ACell,ACell> other) {
			mergedBase=base;
			mergedOwn=own;
			return super.reconcile(base,own,other);
		}

		/** Entries are written once, so each side's additions combine. */
		@Override protected AHashMap<ACell,ACell> reconcile(AHashMap<ACell,ACell> own,AHashMap<ACell,ACell> other) {
			return LatticeComponent.reconcile(NESTED,LatticeContext.EMPTY,own,other);
		}
	}

	/** A private copy of the root with a child publishing its own subtree through its own fork of the host. */
	private static class Application extends ALatticeApplication<AHashMap<ACell,ACell>> {
		final Working child;

		Application(LatticeHost<AHashMap<ACell,ACell>> host) {
			super(host.cursor().fork());
			AForkableCursor<AHashMap<ACell,ACell>> subtree=host.cursor().path(CHILD);
			child=new Working(subtree.fork());
		}

		void edit(long seed) {
			cursor().updateAndGet(root -> with(root,seed));
		}

		AHashMap<ACell,ACell> held() {
			return storage().get();
		}

		@Override public AHashMap<ACell,ACell> merge(ACell incoming) {
			return cursor().get();
		}

		@Override protected void syncChildren() {
			child.sync();
		}

		@Override protected void persistChildren(Persister persister) throws IOException {
			child.persist(persister);
		}

		/** Top-level keys are regions, each published by one side, so they combine key by key. */
		@Override protected AHashMap<ACell,ACell> reconcile(
				AHashMap<ACell,ACell> base,AHashMap<ACell,ACell> own,AHashMap<ACell,ACell> other) {
			AHashMap<ACell,ACell> result=other;
			for (AHashMap<ACell,ACell> side:List.of(base,own)) {
				for (ACell key:side.keySet()) {
					ACell mine=own.get(key);
					ACell before=base.get(key);
					if (Cells.equals(mine,before)) continue;
					ACell held=other.get(key);
					if (!Cells.equals(held,before)) throw new MergeConflictException();
					result=own.containsKey(key)?result.assoc(key,mine):result.dissoc(key);
				}
			}
			return result;
		}
	}

	/** A component that keeps the default reconciliation. */
	private static class Plain extends ALatticeComponent<AHashMap<ACell,ACell>> {
		Plain(AForkableCursor<AHashMap<ACell,ACell>> cursor) {
			super(cursor);
		}
	}

	/** Nested maps whose entries keep this side's value where both sides changed one. */
	@SuppressWarnings({"unchecked","rawtypes"})
	private static final ALattice<AHashMap<ACell,ACell>> NESTED=(ALattice)MapLattice.create(MapLattice.create(FunctionLattice.create((a,b) -> a)));

	// ===== The checks themselves =====

	@Test void aFreshWriteIsHeldStrongly() {
		AHashMap<ACell,ACell> value=tree();
		assertFalse(strongCells(value).isEmpty());
		assertThrows(AssertionError.class,() -> assertHeldSoftly(store,value),"The check must reject strong cells");
	}

	// ===== Host save =====

	@Test void aQuietSaveLeavesTheRootHeldSoftly() {
		var host=LatticeHost.create(tree(),hostStore());
		var published=host.sync();
		assertSame(published,host.cursor().get(),"The root holds the persisted value");
		assertHeldSoftly(store,host.cursor().get());
		assertEquals(tree(),host.cursor().get());
	}

	@Test void aWriteDuringASaveStillLeavesTheRootHeldSoftly() throws IOException {
		var host=LatticeHost.create(tree(),hostStore());
		var retained=host.retained();
		var snapshot=host.cursor().get();
		var published=host.sync(persisted -> {
			write(host,9000);
			return persisted;
		});
		var root=host.cursor().get();
		assertHeldSoftly(store,root);
		assertTrue(holds(root,9000),"The write is kept");
		assertEquals(snapshot,published,"The sync published the snapshot it took");
		assertEquals(snapshot,retained.value());
		assertHeldSoftly(store,retained.value());
		assertEquals(snapshot,store.getRootData(),"The write is not published until the next sync");
		host.flush();
		assertEquals(snapshot,host.durable().value());
		assertHeldSoftly(store,host.durable().value());
	}

	@Test void aWriteDuringEverySaveNeverLeavesCellsStrong() {
		var host=savedHost();
		for (long cycle=0;cycle<10;cycle++) {
			long racing=9000+cycle;
			write(host,8000+cycle);
			host.sync(persisted -> {
				write(host,racing);
				return persisted;
			});
			assertHeldSoftly(store,host.cursor().get());
			assertTrue(holds(host.cursor().get(),racing));
		}
	}

	@Test void aSaveWithAWriteLandingElsewhereDoesNotWaitForABoundaryClaim() throws Exception {
		var host=LatticeHost.create(tree(),hostStore());
		AForkableCursor<AHashMap<ACell,ACell>> claimed=BoundaryCursor.over(host.cursor().<AHashMap<ACell,ACell>>path(CVMLong.create(1)));
		var during=new AtomicReference<AHashMap<ACell,ACell>>();
		try (var other=Executors.newVirtualThreadPerTaskExecutor()) {
			Transactions.executeExclusively(claimed,draft -> {
				result(other.submit(() -> host.sync(persisted -> {
					write(host,9000);
					return persisted;
				})));
				during.set(host.cursor().get());
			});
		}
		assertHeldSoftly(store,during.get());
		assertTrue(holds(during.get(),9000));
	}

	@Test void aHostWithNoStoreKeepsTheRootItHolds() {
		var host=LatticeHost.<AHashMap<ACell,ACell>>create(tree(),null);
		var written=new AtomicReference<AHashMap<ACell,ACell>>();
		host.sync(persisted -> {
			written.set(host.cursor().updateAndGet(root -> with(root,9000)));
			return persisted;
		});
		assertSame(written.get(),host.cursor().get());
	}

	@Test void savedDataIsReadableFromAReopenedStore() throws IOException {
		var host=LatticeHost.create(tree(),hostStore());
		write(host,8000);
		var saved=host.checkpoint();
		File file=store.getFile();
		store.close();
		store=EtchStore.create(file);
		AHashMap<ACell,ACell> reopened=store.getRootData();
		assertEquals(saved,reopened);
		assertTrue(holds(reopened,8000));
		assertHeldSoftly(store,reopened);
	}

	// ===== Forks and persist =====

	@Test void aHostSaveLeavesAForkOnItsOwnCells() {
		var host=LatticeHost.create(tree(),hostStore());
		var fork=host.cursor().fork();
		var held=fork.updateAndGet(root -> with(root,9000));
		host.sync();
		assertSame(held,fork.get());
		assertFalse(strongCells(fork.get()).isEmpty());
	}

	@Test void writesThatNeverStopCannotHoldUpAPersist() throws IOException {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());
		List<Long> written=new ArrayList<>();
		root.persist(Persisters.after(value -> {
			assertTrue(written.size()<3,"Still persisting after three attempts");
			long seed=9000+written.size();
			written.add(seed);
			root.updateAndGet(current -> with(current,seed));
		},store));
		assertEquals(List.of(9000L,9001L,9002L),written,"Three attempts, then it stops");
		for (long seed:written) assertTrue(holds(root.get(),seed),"Every write is kept");
	}

	// ===== Component sync and explicit persistence =====

	@Test void afterExplicitPersistAComponentHoldsItsWorkingStateSoftly() throws IOException {
		var host=savedHost();
		var component=new Working(host.cursor().fork());
		var saved=store.getRootData();
		component.edit(9000);
		assertFalse(strongCells(component.held()).isEmpty(),"An unsynced edit is strong");

		component.sync();
		assertFalse(strongCells(component.held()).isEmpty(),"Sync does not persist the working copy");
		component.persist(host::persist);

		assertHeldSoftly(store,component.held());
		assertTrue(holds(component.held(),9000));
		assertTrue(holds(host.cursor().get(),9000),"Published");
		assertEquals(saved,store.getRootData(),"Before the host saves it");
	}

	@Test void explicitPersistHoldsTheReconciledBaselineSoftlyToo() throws IOException {
		var host=savedHost();
		var component=new Working(host.cursor().fork());
		component.edit(9000);
		component.sync();
		component.persist(host::persist);

		component.edit(9001);
		write(host,9002);
		component.sync();

		assertNotNull(component.mergedBase,"Both sides changed");
		assertHeldSoftly(store,component.mergedBase);
	}

	@Test void aForkTakenBeforeTheFirstSaveLeavesTheHostSoftAfterTheNextSave() {
		var host=LatticeHost.create(tree(),hostStore());
		var component=new Working(host.cursor().fork());
		host.sync();
		assertFalse(strongCells(component.held()).isEmpty(),"The fork still holds what it was given");

		component.edit(9000);
		component.sync();
		assertFalse(strongCells(component.held()).isEmpty());

		host.sync();
		assertHeldSoftly(store,host.cursor().get());
		assertTrue(holds(host.cursor().get(),9000));
	}

	/**
	 * A fork taken before the destination's save publishes a value built on the unsaved
	 * cells; the destination's next save finds what is already stored.
	 */
	@Test void aSyncWhereOnlyTheForkChangedIsHeldSoftlyAfterTheDestinationsNextSave() {
		var host=LatticeHost.create(tree(),hostStore());
		var component=new Plain(host.cursor().fork());
		host.sync();
		component.cursor().updateAndGet(root -> with(root,9000));
		component.sync();

		host.sync();

		assertTrue(holds(host.cursor().get(),9000));
		assertHeldSoftly(store,host.cursor().get());
	}

	/** A lattice join decides the value only; the destination's next save holds it softly. */
	@Test void aLatticeJoinIsHeldSoftlyAfterTheDestinationsNextSave() {
		var host=LatticeHost.create(tree(),hostStore());
		var component=new LatticeComponent<>(NESTED,host.cursor().fork());
		component.cursor().updateAndGet(root -> with(root,9000));
		write(host,9001);
		host.sync();
		component.sync();

		host.sync();

		assertTrue(holds(host.cursor().get(),9000));
		assertTrue(holds(host.cursor().get(),9001));
		assertHeldSoftly(store,host.cursor().get());
	}

	@Test void cellsBuiltByAMergeAreHeldSoftlyAfterExplicitPersist() throws IOException {
		var host=savedHost();
		var component=new Working(host.cursor().fork());
		component.edit(9000);
		write(host,9001);

		component.sync();
		component.persist(host::persist);

		assertNotNull(component.mergedOwn,"Both sides changed");
		assertHeldSoftly(store,component.held());
		assertTrue(holds(component.held(),9000));
		assertTrue(holds(component.held(),9001));
	}

	@Test void anEditDuringThePersistIsKeptAndHeldSoftly() throws IOException {
		var host=savedHost();
		var component=new Working(host.cursor().fork());
		var edited=new AtomicReference<Boolean>(false);
		component.edit(9000);

		component.sync();
		component.persist(Persisters.after(value -> {
			if (edited.compareAndSet(false,true)) component.edit(9001);
		},host::persist));

		assertHeldSoftly(store,component.held());
		assertTrue(holds(component.held(),9001),"The edit is kept");
		assertFalse(holds(host.cursor().get(),9001),"The edit came after the publication");
	}

	@Test void anEditAfterExplicitPersistIsTheOnlyPathHeldStrongly() throws IOException {
		var host=savedHost();
		var component=new Working(host.cursor().fork());
		component.edit(9000);
		component.sync();
		component.persist(host::persist);

		component.edit(9001);

		assertOnlyStrongAround(component.held(),blob(9001));
	}

	@Test void aSignedForkHoldsItsValueSoftlyInsideTheSignature() throws IOException {
		var key=AKeyPair.createSeeded(1234);
		var host=LatticeHost.<AHashMap<ACell,ACell>>create(Maps.empty(),hostStore());
		AForkableCursor<SignedData<AHashMap<ACell,ACell>>> slot=new MapComponent<>(host.cursor()).entry(SIGNED);
		var signed=SignedCursor.create(slot,key);
		signed.set(tree());
		host.sync();
		var component=new Working(signed.fork());
		component.edit(9000);

		component.sync();
		component.persist(host::persist);
		assertHeldSoftly(store,component.held());

		host.sync();
		assertHeldSoftly(store,host.cursor().get());
		@SuppressWarnings("unchecked")
		SignedData<AHashMap<ACell,ACell>> saved=(SignedData<AHashMap<ACell,ACell>>)(ACell)host.cursor().get().get(SIGNED);
		assertTrue(saved.checkSignature());
		assertEquals(component.held(),saved.getValue());
	}

	@Test void anApplicationAndItsChildrenAreHeldSoftlyAfterExplicitPersistence() throws IOException {
		AHashMap<ACell,ACell> start=tree().assoc(CHILD,tree());
		var host=LatticeHost.create(start,hostStore());
		host.sync();
		var application=new Application(host);
		application.edit(9000);
		application.child.edit(9001);

		application.sync();
		assertFalse(strongCells(application.held()).isEmpty());
		assertFalse(strongCells(application.child.held()).isEmpty());
		application.persist(host::persist);
		assertHeldSoftly(store,application.held());
		assertHeldSoftly(store,application.child.held());

		host.sync();
		assertHeldSoftly(store,host.cursor().get());
		assertTrue(holds(host.cursor().get(),9000));
		assertTrue(holds(application.child.held(),9001));
	}

	@ParameterizedTest(name="{0}")
	@MethodSource("bindings")
	void persistingAComponentStoresItsWholeStateHoweverItIsBound(Binding binding) throws IOException {
		var host=LatticeHost.create(tree().assoc(CHILD,tree()),hostStore());
		signed(host).set(tree());
		host.sync();
		var retained=store.getRootData();
		Working component=binding.bind().apply(host);
		component.edit(9000);
		var state=component.held();
		var destination=host.cursor().get();
		assertNull(store.refForHash(blob(9000).getHash()),"The edit is not yet in the store");

		component.persist(host::persist);

		assertEquals(state,component.held(),"The same state");
		assertHeldSoftly(store,component.held());
		if (binding.ownCopy()) assertSame(destination,host.cursor().get(),"Persisting a working copy publishes nothing");
		else assertEquals(destination,host.cursor().get(),"The shared storage keeps its value");
		assertEquals(retained,store.getRootData(),"Persisting retains no root");
		assertReadableAfterReopening(state);
	}

	/** Closes the store and reads the value back from its file alone. */
	private void assertReadableAfterReopening(ACell value) throws IOException {
		File file=store.getFile();
		store.close();
		store=EtchStore.create(file);
		assertReadableFrom(store,value);
	}

	@Test void onePersistReachesAnApplicationAndTheChildrenItManages() throws IOException {
		AHashMap<ACell,ACell> start=tree().assoc(CHILD,tree());
		var host=LatticeHost.create(start,hostStore());
		host.sync();
		var application=new Application(host);
		application.edit(9000);
		application.child.edit(9001);

		application.persist(host::persist);

		assertHeldSoftly(store,application.held());
		assertHeldSoftly(store,application.child.held());
		assertTrue(holds(application.child.held(),9001));
		assertFalse(holds(host.cursor().get(),9000),"Persisting publishes nothing");
	}

	@Test void aComponentOverAPathPersistsItsOwnPlaceAndNoOther() throws IOException {
		AHashMap<ACell,ACell> start=tree().assoc(CHILD,tree());
		var host=LatticeHost.create(start,hostStore());
		host.sync();
		var component=new Working(host.cursor().path(CHILD));
		component.edit(9000);
		write(host,9001);
		ACell elsewhere=host.cursor().get().get(GROUP);

		component.persist(host::persist);

		assertHeldSoftly(store,component.held());
		assertTrue(holds(component.held(),9000));
		assertSame(elsewhere,host.cursor().get().get(GROUP),"The rest of the root keeps its cells");
		assertFalse(strongCells(elsewhere).isEmpty());
	}

	@Test void aFailingChildFailsThePersistAfterTheParentIsPersisted() throws IOException {
		AHashMap<ACell,ACell> start=tree().assoc(CHILD,tree());
		var host=LatticeHost.create(start,hostStore());
		host.sync();
		var application=new Application(host);
		application.edit(9000);
		application.child.edit(9001);
		var failure=new IOException("store failed");
		ACell childHeld=application.child.held();

		// The parent is persisted first, then the child's working value fails
		var thrown=assertThrows(IOException.class,() -> application.persist(new Persister() {
			@Override public <T extends ACell> T persist(T value) throws IOException {
				if (value==childHeld) throw failure;
				return host.persist(value);
			}
		}));

		assertSame(failure,thrown);
		assertHeldSoftly(store,application.held());
		assertFalse(strongCells(application.child.held()).isEmpty());
	}

	@Test void aLongRunningComponentCanExplicitlyPersistItsWorkingState() throws IOException {
		var host=savedHost();
		var component=new Working(host.cursor().fork());
		for (long cycle=0;cycle<10;cycle++) {
			for (long write=0;write<10;write++) component.edit(1000+cycle*100+write);
			component.sync();
			component.persist(host::persist);
			assertHeldSoftly(store,component.held());
			host.sync();
			assertHeldSoftly(store,host.cursor().get());
			assertHeldSoftly(store,component.held());
		}
	}

	@Test void syncLeavesCellsAsTheyAre() {
		var host=savedHost();
		var component=new Working(host.cursor().fork());
		component.edit(9000);

		component.sync();

		assertFalse(strongCells(component.held()).isEmpty());
		assertNull(store.refForHash(blob(9000).getHash()),"Nothing was written to the store");
		assertTrue(holds(host.cursor().get(),9000),"The update reached its destination");
	}

	@Test void aFailingPersisterFailsThePersistAndLeavesTheWorkingCopyAndThePublication() {
		var host=savedHost();
		var failure=new IOException("store failed");
		var component=new Working(host.cursor().fork());
		component.edit(9000);
		var held=component.held();

		assertEquals(held,component.sync());
		var thrown=assertThrows(IOException.class,() -> component.persist(Persisters.failing(failure)));

		assertSame(failure,thrown);
		assertTrue(holds(host.cursor().get(),9000),"The publication stands");
		assertEquals(held,component.held());
	}

	// ===== Persist: the holder switches to the saved cells =====

	@Test void persistingTheHostStoresItsRootSwitchesItAndRetainsNothing() throws IOException {
		var host=LatticeHost.create(tree(),hostStore());
		var state=host.cursor().get();

		host.persist();

		assertEquals(state,host.cursor().get());
		assertHeldSoftly(store,host.cursor().get());
		assertNull(store.getRootData(),"Persisting retains no root");
		assertReadableAfterReopening(state);
	}

	@Test void persistingARootSwitchesItToTheSavedCells() throws IOException {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());
		var before=root.get();

		var saved=root.persist(store);

		assertSame(saved,root.get());
		assertNotSame(before,root.get(),"The saved cells are other objects");
		assertEquals(before,root.get(),"With the same value");
		assertHeldSoftly(store,root.get());
	}

	@Test void persistingAForkSwitchesTheForkAndLeavesItsDestination() {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());
		var destination=root.get();
		var fork=root.fork();
		fork.updateAndGet(value -> with(value,9000));

		persist(fork);

		assertHeldSoftly(store,fork.get());
		assertTrue(holds(fork.get(),9000));
		assertSame(destination,root.get());
	}

	// ===== Local edits to saved data =====

	@ParameterizedTest(name="{0}")
	@MethodSource("edits")
	void anEditToSavedDataLeavesOnlyItsOwnPathStrong(Edit edit) {
		var root=savedRoot();

		edit.apply(root,9000,NOTHING);

		assertTrue(holds(root.get(),9000));
		assertOnlyStrongAround(root.get(),blob(9000));
	}

	@ParameterizedTest(name="{0}")
	@MethodSource("writes")
	void equalReplacementOnASavedRootDependsOnTheOperation(Write write) {
		var root=savedRoot();
		var saved=root.get();

		var supplied=tree();
		write.action.accept(root,supplied);

		assertSame(write.replaceEqual?supplied:saved,root.get());
	}

	@ParameterizedTest(name="{0}")
	@MethodSource("writes")
	void equalReplacementOnAForkOfSavedDataDependsOnTheOperation(Write write) {
		var fork=savedRoot().fork();
		var saved=fork.get();

		var supplied=tree();
		write.action.accept(fork,supplied);

		assertSame(write.replaceEqual?supplied:saved,fork.get());
	}

	// ===== An edit and a persist at the same moment =====

	@ParameterizedTest(name="{0}")
	@MethodSource("edits")
	void anEditLandingDuringAPersistIsKeptAndHeldSoftly(Edit edit) throws IOException {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());
		Runnable landing=once(() -> edit.apply(root,9000,NOTHING));

		root.persist(Persisters.after(value -> landing.run(),store));

		assertTrue(holds(root.get(),9000),"The edit is kept");
		assertHeldSoftly(store,root.get());
	}

	/** Every edit, including compare-and-set and transactions, leaves only its own path strong when a persist lands during it (#841). */
	@ParameterizedTest(name="{0}")
	@MethodSource("edits")
	void aPersistLandingDuringAnEditLeavesOnlyTheEditStrong(Edit edit) {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());

		edit.apply(root,9000,once(() -> persist(root)));

		assertTrue(holds(root.get(),9000),"The edit is kept");
		assertOnlyStrongAround(root.get(),blob(9000));
	}

	@ParameterizedTest(name="{0}")
	@MethodSource("edits")
	void afterAPersistLandsDuringAnEditTheNextPersistLeavesEverythingSoft(Edit edit) {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());
		edit.apply(root,9000,once(() -> persist(root)));

		persist(root);

		assertTrue(holds(root.get(),9000),"The edit is kept");
		assertHeldSoftly(store,root.get());
	}

	@Test void aPersistLandingDuringATransactionWithThreeWayMergeLeavesOnlyTheEditStrong() {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());

		Transactions.execute(root,draft -> {
			persist(root);
			draft.updateAndGet(current -> with(current,9000));
		},(base,own,other) -> LatticeComponent.reconcile(NESTED,LatticeContext.EMPTY,own,other));

		assertTrue(holds(root.get(),9000));
		assertOnlyStrongAround(root.get(),blob(9000));
	}

	private enum Commit { RETRIED_CAS, TRANSACTION, EXCLUSIVE, SAVED_TRANSACTION, SAVED_FORK }

	/** Compare both the value and the retained branches with an edit made after persistence. */
	private <T extends ACell> void check(Commit commit,T initial,UnaryOperator<T> edit) {
		var root=Cursors.root(initial);
		T expected=edit.apply(initial);
		switch (commit) {
			case RETRIED_CAS -> {
				persist(root);
				var saved=root.get();
				assertNotSame(initial,saved);
				assertFalse(root.compareAndSet(initial,expected));
				assertSame(saved,root.get());
				T fresh=edit.apply(saved);
				assertTrue(root.compareAndSet(saved,fresh));
				assertSame(fresh,root.get());
			}
			case SAVED_TRANSACTION -> {
				persist(root);
				Transactions.execute(root,draft -> draft.set(expected));
			}
			case SAVED_FORK -> {
				persist(root);
				var fork=root.fork();
				fork.set(expected);
				fork.reconcile((base,own,other) -> fail("Unchanged destination"));
				assertSame(root.get(),fork.get());
			}
			case TRANSACTION -> Transactions.execute(root,draft -> { persist(root); draft.set(expected); });
			case EXCLUSIVE -> Transactions.executeExclusively(root,draft -> { persist(root); draft.set(expected); });
		}
		assertEquals(expected,root.get());
		var control=Cursors.root(initial);
		persist(control);
		assertEquals(strongHashes(edit.apply(control.get())),strongHashes(root.get()));
	}

	private static Set<Hash> strongHashes(ACell value) {
		return strongCells(value).stream().map(ACell::getHash).collect(Collectors.toSet());
	}

	@ParameterizedTest @EnumSource(Commit.class)
	void reapplyingMapEditsDistinguishesNilFromAbsence(Commit commit) {
		var entries=tree();
		var key=CVMLong.create(9050);
		check(commit,entries,m -> m.assoc(key,null));
		check(commit,entries,m -> m.assoc(GROUP,null));
		check(commit,entries.assoc(key,null),m -> m.dissoc(key));
		check(commit,entries.assoc(key,null),m -> m.dissoc(GROUP));
		check(commit,entries,m -> m.assoc(GROUP,((AHashMap<?,?>)m.get(GROUP)).assoc(key,null)));
		check(commit,entries,m -> m.assoc(GROUP,((AHashMap<?,?>)m.get(GROUP)).dissoc(CVMLong.create(5))));
	}

	@ParameterizedTest @EnumSource(Commit.class)
	void reapplyingIndexEditsDistinguishesNilFromAbsence(Commit commit) {
		Index<ABlob,ACell> initial=Index.none();
		for (int i=0;i<60;i++) initial=initial.assoc(Blobs.createRandom(new Random(2000+i),16),blob(2000+i));
		ABlob key=Blobs.createRandom(new Random(9999),16);
		check(commit,initial,m -> m.assoc(key,blob(9999)));
		check(commit,initial,m -> m.assoc(key,null));
		check(commit,initial,m -> m.assoc(m.entryAt(5).getKey(),null));
		check(commit,initial.assoc(key,null),m -> m.dissoc(key));
	}

	@ParameterizedTest @EnumSource(Commit.class)
	@SuppressWarnings("unchecked")
	void preparedEditsKeepTheDestinationsEqualBranches(Commit commit) {
		check(commit,tree(),m -> with(m,9000));
		Index<ABlobLike<?>,ACell> index=Index.none();
		for (int i=0;i<60;i++) index=index.assoc(Blobs.createRandom(new Random(i),16),blob(i));
		var initial=index.assoc(Blob.SINGLE_A,tree());
		check(commit,initial,m -> m.assoc(Strings.create("A"),m.get(Blob.SINGLE_A)));
		check(commit,initial,m -> m.assoc(Strings.create("A"),with((AHashMap<ACell,ACell>)m.get(Blob.SINGLE_A),9000)));
	}

	@Test void anUnsavedDestinationIsStillSeniorToASavedFork() {
		var initial=tree();
		var root=Cursors.root(initial);
		var fork=root.fork();
		var mine=with(initial,9000);
		fork.set(mine);
		persist(fork);
		assertHeldSoftly(store,fork.get());

		assertEquals(mine,fork.reconcile((base,own,other) -> {
			assertEquals(base,other);
			assertSame(initial,other);
			return own;
		}));
		assertSame(initial.get(CVMLong.ONE),root.get().get(CVMLong.ONE));
		assertSame(root.get(),fork.get());
	}

	@Test void indexPreferenceFollowsCompressedPrefixesInBothDirections() {
		var a=Blob.fromHex("1234");
		var b=Blob.fromHex("1235");
		var c=Blob.fromHex("ff");
		Index<ABlob,ACell> small=Index.of(a,blob(1),b,blob(2));
		Index<ABlob,ACell> large=Index.of(a,blob(1),b,blob(2),c,blob(3));
		var split=Maps.preferRepresentation(small,large);
		var promoted=Maps.preferRepresentation(large,small);
		assertEquals(large,split);
		assertEquals(small,promoted);
		assertSame(small.get(a),split.get(a));
		assertSame(large.get(b),promoted.get(b));
		assertSame(large.get(c),split.get(c));
	}

	@Test void aTwoSidedMergeSelectsTheValueAndTheDestinationSuppliesUnchangedCells() {
		var initial=tree();
		var root=Cursors.root(initial);
		persist(root);
		var fork=root.fork();
		var mine=with(initial,9000);
		fork.set(mine);
		root.updateAndGet(m -> m.assoc(CHILD,blob(9001)));
		assertEquals(mine,fork.reconcile((base,own,other) -> own));
		assertSame(root.get(),fork.get());
		assertOnlyStrongAround(root.get(),blob(9000));
	}

	@Test void persistingAnIndexComponentEntryKeepsTheStoredKey() throws IOException {
		var initial=Index.<ABlobLike<?>,ACell>none().assoc(Blob.SINGLE_A,tree());
		var root=Cursors.root(initial);
		new IndexComponent<>(root).entry(Strings.create("A")).persist(store);
		assertEquals(initial,root.get());
		assertHeldSoftly(store,root.get().get(Blob.SINGLE_A));
	}

	/** A replacement at an existing key leaves every other ref identical at each level. */
	private static void assertSinglePath(ACell held,ACell installed,ACell replacement) {
		while (installed!=replacement) {
			assertEquals(held.getRefCount(),installed.getRefCount());
			int changed=-1;
			for (int i=0;i<held.getRefCount();i++) {
				var before=held.getRef(i);
				var after=installed.getRef(i);
				if (before.equals(after)) {
					assertSame(before,after,"Unchanged sibling "+i);
				} else {
					assertEquals(-1,changed,"Only one child may change");
					changed=i;
				}
			}
			assertTrue(changed>=0,"Expected the path to the replacement");
			held=held.getRef(changed).getValue();
			installed=installed.getRef(changed).getValue();
		}
	}

	@Test void oneChildEditSharesEverySiblingThroughIndexAndMapNodes() {
		Index<ABlob,ACell> initial=Index.none();
		for (int i=0;i<64;i++) initial=initial.assoc(Blob.wrap(new byte[] {(byte)i}),blob(i));
		var key=initial.entryAt(18).getKey();
		initial=initial.assoc(key,tree());
		var saved=Cursors.root(initial);
		persist(saved);
		var held=saved.get();
		var replacement=blob(9000);

		// Only the first edit already shares the destination refs all the way down.
		for (var source:List.of(held,initial)) {
			var root=Cursors.root(held);
			var groups=(AHashMap<?,?>)source.get(key);
			var entries=(AHashMap<?,?>)groups.get(GROUP);
			var edited=groups.assoc(GROUP,entries.assoc(CVMLong.ONE,replacement));
			var prepared=source.assoc(source.entryAt(18).getKey(),edited);
			Transactions.execute(root,draft -> draft.set(prepared));
			if (source==held) assertSame(prepared,root.get());
			assertSinglePath(held,root.get(),replacement);
			assertSame(root.get(),Maps.preferRepresentation(held,root.get()));
		}
	}

	@Test void aCallerCanChooseTheComparisonOnAnUpdateRetry() {
		var initial=tree();
		Root<AHashMap<ACell,ACell>> root=new Root<>(initial) {
			final Runnable save=once(() -> PersistedCellsHeldSoftlyTest.this.persist(this));
			@Override protected boolean install(AHashMap<ACell,ACell> held,AHashMap<ACell,ACell> next) {
				save.run();
				return super.install(held,next);
			}
		};

		var saved=root.updateAndGet(current -> current==initial ? with(current,9000) : current);
		assertNotSame(initial,saved);
		assertEquals(initial,saved);
		assertSame(saved,root.get());
		assertFalse(root.compareAndSet(initial,with(initial,9000)));
		assertSame(saved,root.getAndUpdate(current -> current.equals(initial) ? with(current,9000) : current));
		assertTrue(holds(root.get(),9000));
		assertOnlyStrongAround(root.get(),blob(9000));
	}

	@Test void aSinglePathCASFailsIfPersistenceWinsInstallation() {
		Runnable[] landing={NOTHING};
		Root<AHashMap<ACell,ACell>> root=new Root<>(tree()) {
			@Override protected boolean install(AHashMap<ACell,ACell> held,AHashMap<ACell,ACell> next) {
				landing[0].run();
				return super.install(held,next);
			}
		};
		var initial=root.get();
		var replacement=blob(9000);
		var entries=(AHashMap<?,?>)initial.get(GROUP);
		var prepared=initial.assoc(GROUP,entries.assoc(CVMLong.ONE,replacement));
		var saved=new AtomicReference<ACell>();
		landing[0]=once(() -> {
			persist(root);
			saved.set(root.get());
		});

		assertFalse(root.compareAndSet(initial,prepared));
		assertSame(saved.get(),root.get());
		var fresh=root.get();
		var freshEntries=(AHashMap<?,?>)fresh.get(GROUP);
		assertTrue(root.compareAndSet(fresh,fresh.assoc(GROUP,freshEntries.assoc(CVMLong.ONE,replacement))));
		assertSinglePath(saved.get(),root.get(),replacement);
	}

	@Test void equalSiblingRefsNeedNoStoreRead() {
		AHashMap<ACell,ACell> initial=Maps.of(GROUP,blob(99),CHILD,GROUP);
		var missing=new MemoryStore();
		AHashMap<ACell,ACell> held=initial.updateRefs(r -> r.isEmbedded()?r:RefSoft.createForHash(r.getHash(),missing));
		var root=Cursors.root(held);
		var expected=initial.assoc(CHILD,CVMLong.ONE);
		Transactions.execute(root,draft -> draft.set(expected));
		assertEquals(expected,root.get());
		assertSame(held.getEntry(GROUP).getValueRef(),root.get().getEntry(GROUP).getValueRef());
	}

	@Test void aPersistLandingDuringANonMapReplacementKeepsUnchangedSiblingsSoft() {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());
		ACell replacement=Vectors.of(blob(9100));

		Transactions.execute(root,draft -> {
			persist(root);
			draft.updateAndGet(cur -> cur.assoc(GROUP,replacement));
		});

		assertEquals(replacement,root.get().get(GROUP));
		assertOnlyStrongAround(root.get(),blob(9100));
	}

	@Test void aForkSyncOverlappingADestinationPersistLeavesOnlyTheEditStrong() {
		var host=LatticeHost.create(tree(),hostStore());
		var component=new Working(host.cursor().fork());
		// Destination persists while the fork still holds pre-persist cells
		host.sync();
		component.edit(9000);
		component.sync();

		assertTrue(holds(host.cursor().get(),9000));
		assertOnlyStrongAround(host.cursor().get(),blob(9000));
	}

	/** One way of handing a view a finished value for its own place. */
	private record ViewWrite(String name,BiConsumer<AForkableCursor<ABlob>,ABlob> action) {
		@Override public String toString() { return name; }
	}

	static Stream<ViewWrite> finishedValuesThroughAView() {
		return Stream.of(
			new ViewWrite("compare and set",(view,value) -> {
				var read=view.get();
				if (!view.compareAndSet(read,value)) {
					var saved=view.get();
					assertNotSame(read,saved);
					assertEquals(read,saved);
					assertTrue(view.compareAndSet(saved,value));
				}
			}),
			new ViewWrite("transaction",(view,value) -> Transactions.execute(view,draft -> draft.set(value))),
			new ViewWrite("exclusive transaction",(view,value) -> Transactions.executeExclusively(view,draft -> draft.set(value))));
	}

	/**
	 * A view holds no cells: the source around its value is built as the write lands,
	 * on the cells held then. So a persist landing after the view has read its source
	 * brings none of the saved cells back, whichever way the value was handed over.
	 */
	@ParameterizedTest(name="{0}")
	@MethodSource("finishedValuesThroughAView")
	void aPersistLandingAsAViewWritesLeavesOnlyTheNewValueStrong(ViewWrite write) {
		Runnable[] landing={NOTHING};
		Root<AHashMap<ACell,ACell>> root=new Root<>(tree()) {
			@Override protected boolean install(AHashMap<ACell,ACell> held,AHashMap<ACell,ACell> next) {
				landing[0].run();
				return super.install(held,next);
			}
		};
		AForkableCursor<ABlob> view=root.path(GROUP,CVMLong.create(5));
		landing[0]=once(() -> persist(root));

		write.action.accept(view,blob(9000));

		assertEquals(blob(9000),view.get());
		assertOnlyStrongAround(root.get(),blob(9000));
	}

	@Test void aPersistLandingDuringATransactionThatChangesNothingKeepsTheSavedCells() {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());

		Transactions.execute(root,draft -> {
			persist(root);
			draft.set(tree());
		});

		assertHeldSoftly(store,root.get());
	}

	@Test void aPersistLandingDuringAnExclusiveTransactionThatChangesNothingKeepsTheSavedCells() {
		Root<AHashMap<ACell,ACell>> root=Cursors.root(tree());

		Transactions.executeExclusively(root,draft -> {
			persist(root);
			draft.set(tree());
		});

		assertHeldSoftly(store,root.get());
	}
}
