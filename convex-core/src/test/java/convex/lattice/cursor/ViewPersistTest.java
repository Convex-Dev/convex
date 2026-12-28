package convex.lattice.cursor;

import static convex.test.HeldCells.assertHeldSoftly;
import static convex.test.HeldCells.strongCells;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.crypto.AKeyPair;
import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.Blob;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blobs;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.RefSoft;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.store.AStore;
import convex.core.store.MemoryStore;
import convex.core.store.Persister;
import convex.lattice.JSONValueComponent;
import convex.test.Persisters;
import convex.test.Samples;

/**
 * Persisting through a view persists the value at the view's own place: the cursor
 * holding that value switches to the persisted cells there and keeps its cells
 * everywhere else, and no value changes.
 */
public class ViewPersistTest {

	private static final Keyword FS=Keyword.intern("fs");
	private static final Keyword A=Keyword.intern("a");
	private static final Keyword B=Keyword.intern("b");
	private static final Keyword TIME=Keyword.intern("time");
	private static final AString BIG=Strings.create("big");
	private static final AString OTHER=Strings.create("other");
	private static final AKeyPair KEY=AKeyPair.createSeeded(4401);

	private final AStore store=Samples.TEST_STORE;
	private final List<ACell> inputs=new ArrayList<>();
	private final List<ACell> outputs=new ArrayList<>();

	/** Persists into the test store, recording what it was given and what it returned */
	private final Persister recording=new Persister() {
		@Override public <T extends ACell> T persist(T value) throws IOException {
			inputs.add(value);
			T persisted=store.persist(value);
			outputs.add(persisted);
			return persisted;
		}
	};

	/** Content of several cells, each too large to embed */
	private static AVector<ACell> drive(long seed) {
		AVector<ACell> drive=Vectors.empty();
		for (int i=0;i<5;i++) drive=drive.conj(Blobs.createRandom(new Random(seed*100+i),1000));
		return drive;
	}

	private static <T> T result(Future<T> work) {
		try { return work.get(10,TimeUnit.SECONDS); }
		catch (Exception e) { throw new AssertionError(e); }
	}

	/** Simulate collection of an intermediate map without relying on GC timing. */
	private static final class Evictable extends RefSoft<ACell> {
		Evictable(AStore store,ACell value) {
			super(store,value,value.getHash(),Ref.PERSISTED);
		}
		void evict() { softRef.clear(); }
	}

	private static AHashMap<ACell,ACell> branch() {
		AHashMap<ACell,ACell> branch=Maps.of(A,CVMLong.create(10000));
		for (int i=0;i<8;i++) branch=branch.assoc(CVMLong.create(i),Blobs.createRandom(new Random(i),512));
		return branch;
	}

	@ParameterizedTest
	@ValueSource(strings={"compareAndSet","getAndUpdate","getAndSet"})
	void clearingAnOldAncestorAfterTheSwapCannotChangeTheResult(String operation) throws IOException {
		var memory=new MemoryStore();
		var reloaded=memory.persist(branch());
		var original=branch();
		assertFalse(original.isEmbedded());
		assertEquals(original,reloaded);
		assertNotSame(original.get(A),reloaded.get(A));
		var ancestor=new Evictable(memory,original);
		AHashMap<ACell,ACell> top=Maps.of(B,original);
		top=top.updateRefs(ref -> ref.getValue()==original ? ancestor : ref);
		assertSame(ancestor,top.getEntry(B).getValueRef());

		var root=new Root<>(top) {
			@Override protected boolean install(AHashMap<ACell,ACell> held,AHashMap<ACell,ACell> next) {
				boolean installed=super.install(held,next);
				if (installed) ancestor.evict();
				return installed;
			}
		};
		var path=root.<CVMLong>path(B,A);
		var read=path.get();
		switch (operation) {
			case "compareAndSet" -> assertTrue(path.compareAndSet(read,CVMLong.ONE));
			case "getAndUpdate" -> assertSame(read,path.getAndUpdate(current -> CVMLong.ONE));
			case "getAndSet" -> assertSame(read,path.getAndSet(CVMLong.ONE));
			default -> throw new AssertionError(operation);
		}
		assertSame(CVMLong.ONE,path.get());
		assertNotSame(read,((AHashMap<?,?>)top.get(B)).get(A));
	}

	@Test void rebuildingAPathLeavesTheFinalLookupToTheContainer() {
		var original=branch();
		var counted=new RefSoft<ACell>(store,original,original.getHash(),Ref.PERSISTED) {
			int reads;
			@Override public ACell getValue() {
				reads++;
				return super.getValue();
			}
		};
		AHashMap<ACell,ACell> inner=Maps.of(A,original);
		inner=inner.updateRefs(ref -> ref.getValue()==original ? counted : ref);
		var root=Root.create(Maps.of(B,inner));

		counted.reads=0;
		root.assocIn(CVMLong.ONE,B,A);
		// MapEntry.withValue reads its old value once to check identity.
		assertEquals(1,counted.reads);
		assertSame(CVMLong.ONE,root.get(B,A));
	}

	@Test void persistingAtAnIndexAliasPreservesTheStoredKeyAndSignature() throws IOException {
		var index=Index.<ABlobLike<?>,ACell>none().assoc(Blob.SINGLE_A,Maps.of(BIG,drive(1)));
		var before=KEY.signData(index);
		var root=Root.create(before);
		var view=SignedCursor.create(root,KEY);
		var alias=Strings.create("A");
		var persisted=view.path(alias,BIG).persist(store);

		assertEquals(before,root.get());
		assertTrue(root.get().checkSignature());
		assertSame(persisted,view.get(Blob.SINGLE_A,BIG));
		assertHeldSoftly(store,persisted);
	}

	@Test void persistingALazyIndexEntryPreservesBytesBeyondTheKeyLimit() throws IOException {
		byte[] bytes=new byte[256];
		bytes[255]=1;
		var key=Blob.wrap(new byte[256]);
		var index=Index.of(key,drive(2));
		var root=Root.create(index);
		var persisted=LazyCursor.create(root,Blob.wrap(bytes)).persist(store);
		assertEquals(index,root.get());
		assertSame(persisted,root.get().get(key));
		assertHeldSoftly(store,persisted);
	}

	@Test void aPathPersistsItsOwnPlaceAndTheRootKeepsItsCellsElsewhere() throws IOException {
		AHashMap<AString,AVector<ACell>> drives=Maps.of(BIG,drive(1),OTHER,drive(2));
		Root<Index<Keyword,ACell>> root=Root.create(Index.of(FS,drives));
		Index<Keyword,ACell> before=root.get();
		AVector<ACell> other=drives.get(OTHER);

		AVector<ACell> persisted=root.<AVector<ACell>>path(FS,BIG).persist(store);

		assertEquals(before,root.get());
		assertSame(persisted,RT.getIn(root.get(),FS,BIG));
		assertHeldSoftly(store,persisted);
		assertSame(other,RT.getIn(root.get(),FS,OTHER),"Nothing else is persisted or replaced");
		assertFalse(strongCells(other).isEmpty());
	}

	@Test void throughAForkAndASignedViewThePlaceIsPersistedInTheWorkingValueAndTheBaseline() throws IOException {
		AccountKey owner=KEY.getAccountKey();
		AHashMap<AString,AVector<ACell>> drives=Maps.of(BIG,drive(3),OTHER,drive(4));
		AHashMap<ACell,ACell> owners=Maps.of(owner,KEY.signData(drives));
		Root<Index<Keyword,ACell>> root=Root.create(Index.of(FS,owners));
		var fork=root.fork();
		var signings=new AtomicInteger();
		SignedCursor<AHashMap<AString,AVector<ACell>>> owned=SignedCursor.create(
			fork.<SignedData<AHashMap<AString,AVector<ACell>>>>path(FS,owner),
			value -> { signings.incrementAndGet(); return KEY.signData(value); });
		AForkableCursor<AVector<ACell>> big=owned.path(BIG);
		big.updateAndGet(drive -> drive.conj(Blobs.createRandom(new Random(77),1000)));
		fork.reconcile((base,own,theirs) -> own);
		AVector<ACell> other=owned.<AVector<ACell>>path(OTHER).get();
		Index<Keyword,ACell> before=fork.get();

		big.persist(recording);

		assertEquals(1,signings.get(),"Persisting signs nothing");
		assertEquals(2,inputs.size(),"The place in the working value, then in the baseline");
		assertSame(outputs.get(0),big.get());
		assertHeldSoftly(store,big.get());
		assertSame(other,owned.<AVector<ACell>>path(OTHER).get(),"Nothing else is persisted or replaced");
		assertEquals(before,fork.get());
		assertEquals(before,root.get(),"The destination is not written");
		assertTrue(fork.<SignedData<ACell>>path(FS,owner).get().checkSignature());

		big.persist(recording);
		assertSame(outputs.get(0),inputs.get(2),"The working value held the persisted cells");
		assertSame(outputs.get(1),inputs.get(3),"The baseline held the persisted cells");
	}

	@Test void aPlaceTheBaselineLacksIsPersistedInTheWorkingValueAlone() throws IOException {
		Root<AHashMap<AString,AVector<ACell>>> root=Root.create(Maps.empty());
		var fork=root.fork();
		fork.updateAndGet(drives -> drives.assoc(BIG,drive(5)));

		fork.<AVector<ACell>>path(BIG).persist(recording);

		assertEquals(1,inputs.size());
		assertHeldSoftly(store,fork.get().get(BIG));
		assertEquals(Maps.empty(),root.get());
	}

	@Test void aSignedViewKeepsItsSignatureAndCallsNoSigner() throws IOException {
		var root=new Root<SignedData<AVector<ACell>>>();
		var signed=new AtomicBoolean();
		SignedCursor<AVector<ACell>> view=SignedCursor.create(root,value -> {
			assertTrue(signed.compareAndSet(false,true),"Signed more than once");
			return KEY.signData(value);
		});
		view.set(drive(6));
		SignedData<AVector<ACell>> before=root.get();

		view.persist(store);

		assertEquals(before,root.get());
		assertNotSame(before,root.get());
		assertEquals(before.getSignature(),root.get().getSignature());
		assertTrue(root.get().checkSignature());
		assertHeldSoftly(store,view.get());
	}

	@Test void aStampedViewKeepsItsTimestamp() throws IOException {
		var time=new AtomicLong(1);
		var root=new Root<AHashMap<Keyword,ACell>>();
		StampedCursor<AHashMap<Keyword,ACell>> stamped=StampedCursor.create(root,
			() -> CVMLong.create(time.get()),(value,now) -> value.assoc(TIME,now));
		stamped.set(Maps.of(A,drive(7)));
		time.set(2);

		stamped.persist(store);

		assertEquals(CVMLong.ONE,root.get().get(TIME));
		assertHeldSoftly(store,root.get());
	}

	@Test void aPlaceThatDoesNotExistPersistsNothingAndIsNotConstructed() throws IOException {
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.empty());
		AHashMap<Keyword,ACell> before=root.get();
		LazyCursor.<AVector<ACell>>create(root,A,Vectors.empty()).persist(recording);
		assertSame(before,root.get());

		var absent=new Root<AVector<ACell>>();
		assertNull(DefaultCursor.create(absent,Vectors.<ACell>empty()).persist(recording));
		assertNull(absent.get());

		assertNull(root.<AVector<ACell>>path(A).persist(recording));
		assertSame(before,root.get());
		assertTrue(inputs.isEmpty());
	}

	@Test void lazyAndDefaultViewsPersistAPlaceThatExists() throws IOException {
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.of(A,drive(15),B,drive(16)));
		AHashMap<Keyword,ACell> before=root.get();
		ACell other=before.get(B);

		LazyCursor.<AVector<ACell>>create(root,A,Vectors.empty()).persist(store);

		assertEquals(before,root.get());
		assertHeldSoftly(store,root.get().get(A));
		assertSame(other,root.get().get(B),"Nothing else is persisted or replaced");

		Root<AVector<ACell>> held=Root.create(drive(17));
		AVector<ACell> value=held.get();
		DefaultCursor.create(held,Vectors.<ACell>empty()).persist(store);
		assertEquals(value,held.get());
		assertHeldSoftly(store,held.get());
	}

	@Test void aJSONPathPersistsItsOwnPlace() throws IOException {
		AString a=Strings.create("a");
		AString b=Strings.create("b");
		AHashMap<AString,ACell> document=Maps.of(a,Maps.of(b,drive(18)),OTHER,drive(19));
		Root<AHashMap<AString,ACell>> root=Root.create(document);
		ACell other=document.get(OTHER);

		new JSONValueComponent<>(root).resolve(a,b).persist(store);

		assertEquals(document,root.get());
		assertHeldSoftly(store,RT.getIn(root.get(),a,b));
		assertSame(other,root.get().get(OTHER),"Nothing else is persisted or replaced");
	}

	@Test void aPersistingViewPersistsThroughThePersisterGiven() throws IOException {
		var root=Root.create(Sets.<ACell>of(Blobs.createRandom(new Random(8),1000)));
		var view=PersistingCursor.create(root,Persisters.failing(new IOException("Not the persister given")));

		view.persist(store);

		assertHeldSoftly(store,root.get());
	}

	@Test void aProjectionStoresItsValueAndLeavesItsSource() throws IOException {
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.of(A,drive(9)));
		AHashMap<Keyword,ACell> before=root.get();
		var projection=ProjectionCursor.<AHashMap<Keyword,ACell>,ACell>create(root,
			map -> map.get(A),(map,value) -> map.assoc(A,value));

		projection.persist(recording);

		assertEquals(List.of(before.get(A)),inputs);
		assertSame(before,root.get());
	}

	@Test void anEditLandingDuringThePersistIsKept() throws IOException {
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.of(A,drive(10)));
		var edited=new AtomicBoolean();

		root.<AVector<ACell>>path(A).persist(Persisters.after(value -> {
			if (edited.compareAndSet(false,true)) root.updateAndGet(map -> map.assoc(B,CVMLong.ONE));
		},store));

		assertEquals(CVMLong.ONE,root.get().get(B));
		assertHeldSoftly(store,root.get().get(A));
	}

	@Test void persistingThroughAViewDoesNotWaitForAClaim() {
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.of(A,CVMLong.ZERO,B,drive(11)));
		try (var other=Executors.newVirtualThreadPerTaskExecutor()) {
			Transactions.executeExclusively(root.<CVMLong>path(A),draft -> {
				// Completes inside the callback, so it did not wait for the claim.
				assertNotNull(result(other.submit(() -> root.<AVector<ACell>>path(B).persist(store))));
				draft.set(CVMLong.ONE);
			});
		}
		assertEquals(CVMLong.ONE,root.get().get(A));
		assertHeldSoftly(store,root.get().get(B));
	}

	@Test void aViewOverAReadOnlyCursorRefuses() {
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.of(A,drive(12)));
		AHashMap<Keyword,ACell> before=root.get();

		assertThrows(ReadOnlyCursorException.class,() -> root.readOnly().<AVector<ACell>>path(A).persist(store));

		assertSame(before,root.get());
	}
}
