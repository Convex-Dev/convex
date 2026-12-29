package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.math.BigInteger;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Hash;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBigInteger;
import convex.core.data.prim.CVMLong;
import convex.etch.EtchStore;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.MissingValueException;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;
import convex.lattice.cursor.Transactions;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.impl.DLFSDirectory;

class HistoryTest {
	private static final Keyword STATE=Keyword.create("state"), HISTORY=Keyword.create("history");
	private static final AString KEY=Strings.create("counter");
	private static final Keyword TIME=ATimestampedComponent.TIMESTAMP;

	private static AHashMap<Keyword,ACell> record(long time,long value) {
		return Maps.of(TIME,time,STATE,value);
	}

	@Test void asOfSelectsTheLastQualifyingAppendIncludingTies() {
		var history=History.create(ATimestampedComponent.mapOrder());
		assertFalse(history.asOf(0).exists());
		history.append(record(100,1));
		history.append(record(200,2));
		var beforeTie=history.asOf(200);
		history.append(record(200,3));
		history.append(record(400,4));
		assertFalse(history.asOf(99).exists());
		assertEquals(record(100,1),history.asOf(100).get());
		assertEquals(record(200,2),beforeTie.get());
		assertEquals(record(200,3),history.asOf(200).get());
		assertEquals(record(200,3),history.asOf(350).get());
		assertEquals(record(400,4),history.asOf(500).get());
		assertEquals(record(200,2),history.prefix(2).asOf(500).get());
		assertEquals(record(200,3),history.snapshot().asOf(200).get());
		assertThrows(ReadOnlyCursorException.class,() -> beforeTie.set(record(100,0)));
	}

	@Test void prefixAsOfTakesTheCutoffAndRecordsFromOneRead() {
		var reads=new AtomicInteger();
		var storage=new Root<AVector<CVMLong>>(Vectors.of(1,2,2,3)) {
			@Override public AVector<CVMLong> get() {
				reads.incrementAndGet();
				return super.get();
			}
		};
		var history=new History<>(storage,CVMLong::longValue);
		var past=history.prefixAsOf(2);
		assertEquals(1,reads.get());
		assertEquals(Vectors.of(1,2,2),past.value());
		assertThrows(ReadOnlyCursorException.class,() -> past.append(CVMLong.TWO));
		assertEquals(0,history.prefixAsOf(0).size());
		assertEquals(history.value(),history.prefixAsOf(Long.MAX_VALUE).value());
		assertEquals(CVMLong.ONE,past.asOf(1).get());
	}

	@Test void orderedAppendsAcceptTheFullLongRangeAndRejectInvalidTimesAtomically() {
		var history=History.create(ATimestampedComponent.mapOrder());
		assertThrows(IllegalArgumentException.class,() -> history.append(null));
		assertThrows(IllegalArgumentException.class,() -> history.append(Maps.empty()));
		assertEquals(0,history.append(record(Long.MIN_VALUE,0)));
		var one=record(1,1).assoc(TIME,CVMBigInteger.wrap(BigInteger.ONE));
		history.append(one);
		history.append(record(Long.MAX_VALUE,2));
		var before=history.value();
		var overflow=CVMBigInteger.wrap(BigInteger.ONE.shiftLeft(63));
		assertThrows(IllegalArgumentException.class,() -> history.append(Maps.of(TIME,overflow)));
		assertThrows(IllegalArgumentException.class,() -> history.append(record(0,3)));
		assertSame(before,history.value());
		history.validateOrder();
		assertEquals(record(Long.MIN_VALUE,0),history.asOf(Long.MIN_VALUE).get());
		assertEquals(one,history.asOf(1).get());
		assertEquals(record(Long.MAX_VALUE,2),history.asOf(Long.MAX_VALUE).get());
		var fork=history.fork();
		assertThrows(IllegalArgumentException.class,() -> fork.append(record(1,3)));
		fork.append(record(Long.MAX_VALUE,4));
		fork.sync();
		assertEquals(record(Long.MAX_VALUE,4),history.asOf(Long.MAX_VALUE).get());
	}

	@Test void customOrderIsIndependentOfTheRecordLayoutAndStorage() {
		var order=new TimestampOrder<AVector<ACell>>(v -> v.get(1));
		var history=History.<AVector<ACell>>create();
		history.append(Vectors.of("a",1));
		history.append(Vectors.of("b",2));
		assertThrows(IllegalStateException.class,() -> history.asOf(1));
		assertEquals(Vectors.of("a",1),history.asOf(1,order).get());
		history.append(Vectors.of("c",0));
		history.append(Vectors.of("d",3));
		var imported=new History<>(Cursors.immutable(history.value()),order);
		assertThrows(IllegalArgumentException.class,imported::validateOrder);
		assertSame(history.value(),imported.value());
	}

	@Test void aReaderCanOrderNilAndStillDistinguishItFromAbsence() {
		var history=History.<CVMLong>create(v -> v==null?0:v.longValue());
		history.append(null);
		history.append(CVMLong.ONE);
		assertFalse(history.asOf(-1).exists());
		assertTrue(history.asOf(0).exists());
		assertNull(history.asOf(0).get());
	}

	@Test void searchReadsOneSnapshotAndProbesLogarithmicallyManyEntries() {
		var reads=new AtomicInteger();
		var probes=new AtomicInteger();
		AVector<CVMLong> versions=Vectors.empty();
		for (int i=0;i<4096;i++) versions=versions.append(CVMLong.create(i));
		var storage=new Root<>(versions) {
			@Override public AVector<CVMLong> get() {
				reads.incrementAndGet();
				return super.get();
			}
		};
		var history=new History<>(storage,v -> {
			probes.incrementAndGet();
			return v.longValue();
		});
		assertEquals(CVMLong.create(2048),history.asOf(2048).get());
		assertEquals(1,reads.get());
		assertTrue(probes.get()<=13);
	}

	@Test void competingAppendCanMakeACaptureTooOldOnRetry() {
		var storage=new Root<AVector<CVMLong>>(Vectors.empty()) {
			@Override protected boolean install(AVector<CVMLong> held,AVector<CVMLong> next) {
				if (held.isEmpty()) set(held.append(CVMLong.TWO));
				return super.install(held,next);
			}
		};
		var history=new History<>(storage,CVMLong::longValue);
		var source=new ValueComponent<>(Cursors.root(CVMLong.ONE));
		assertThrows(IllegalArgumentException.class,() -> history.capture(source));
		assertEquals(Vectors.of(2),history.value());
		assertEquals(CVMLong.ONE,source.value());
	}

	@Test void positionsDistinguishRepeatedValuesAndNilButAbsenceIsNotAnEvent() {
		var history=History.<ACell>create();
		assertEquals(0,history.size());
		assertEquals(0,history.append(CVMLong.ONE));
		assertEquals(1,history.append(CVMLong.ONE));
		assertEquals(2,history.capture(new ValueComponent<>(Cursors.immutable(null))));
		assertTrue(history.at(2).exists());
		assertNull(history.at(2).get());
		assertThrows(MissingValueException.class,() -> history.capture(new ValueComponent<>(Cursors.absent())));
		assertEquals(Vectors.of(1,1,null),history.value());
		assertThrows(IndexOutOfBoundsException.class,() -> history.at(3));
		assertThrows(IndexOutOfBoundsException.class,() -> history.prefix(-1));
		assertThrows(IndexOutOfBoundsException.class,() -> history.prefix(4));
	}

	@Test void conflictingForkKeepsItsEditsAndCannotReorderTheDestination() {
		var history=History.<CVMLong>create();
		var draft=history.fork();
		draft.append(CVMLong.ZERO);
		draft.sync();
		var snapshot=history.snapshot();
		draft.append(CVMLong.ONE);
		history.append(CVMLong.TWO);
		assertThrows(MergeConflictException.class,draft::sync);
		assertEquals(Vectors.of(0,1),draft.value());
		assertEquals(Vectors.of(0,2),history.value());
		assertEquals(Vectors.of(0),snapshot.value());
		assertThrows(ReadOnlyCursorException.class,() -> snapshot.append(CVMLong.ONE));
		assertThrows(ReadOnlyCursorException.class,() -> history.prefix(1).append(CVMLong.ONE));
	}

	@Test void retryKeepsTheOriginalSampleAndReturnsThePositionActuallyInstalled() {
		var source=Cursors.root(CVMLong.ONE);
		var storage=new Root<AVector<CVMLong>>(Vectors.empty()) {
			@Override protected boolean install(AVector<CVMLong> held,AVector<CVMLong> next) {
				if (held.isEmpty()) {
					// Another append wins and the source changes before our retry.
					set(held.append(CVMLong.ZERO));
					source.set(CVMLong.TWO);
				}
				return super.install(held,next);
			}
		};
		var history=new History<>(storage);
		assertEquals(1,history.capture(new ValueComponent<>(source)));
		assertEquals(Vectors.of(0,1),history.value());
	}

	@Test void typedVersionsBindOnDemandToOneReadOnlySnapshot() {
		var history=History.<AHashMap<AString,CVMLong>>create();
		history.append(Maps.of(KEY,CVMLong.ONE));
		history.append(Maps.of(KEY,CVMLong.TWO));
		var versions=history.versions(MapComponent::new);
		history.append(Maps.empty());

		assertEquals(2,versions.size());
		assertFalse(versions.get(2).exists());
		assertEquals(CVMLong.TWO,versions.get(1).get(KEY));
		assertThrows(ReadOnlyCursorException.class,() -> versions.get(0).put(KEY,CVMLong.ZERO));
		long total=0;
		for (var version:versions) total+=version.get(KEY).longValue();
		assertEquals(3,total);
	}

	@Test void directoryVersionCanBeForkedWithoutChangingHistoryOrTheLiveTree() throws Exception {
		var history=History.create(new TimestampOrder<>(DLFSNode::getUTime));
		var root=Cursors.root(DLFSNode.createDirectory(CVMLong.ZERO));
		var clock=new AtomicInteger();
		try (var dir=new DLFSDirectory(root,null,() -> CVMLong.create(clock.incrementAndGet()))) {
			dir.createFile("a");
			long i=history.capture(dir);
			assertSame(dir.value(),history.at(i).get());
			dir.createFile("b");
			history.capture(dir);
			try (var past=dir.rebind(history.asOf(1)); var draft=past.fork()) {
				assertTrue(past.isReadOnly());
				assertTrue(past.resolve("a").exists());
				assertFalse(past.resolve("b").exists());
				draft.createFile("c");
				assertThrows(ReadOnlyCursorException.class,draft::sync);
				assertTrue(draft.resolve("c").exists());
				assertFalse(past.resolve("c").exists());
				assertFalse(dir.resolve("c").exists());
			}
		}
	}

	@Test void transactionCanRecordTheOldStateAndEditItsSiblingTogether() {
		var root=Cursors.root(Maps.of(STATE,CVMLong.ONE,HISTORY,Vectors.empty()));
		Transactions.execute(root,draft -> {
			var history=new History<ACell>(draft.path(HISTORY));
			history.capture(new ValueComponent<>(draft.path(STATE)));
			draft.path(STATE).set(CVMLong.TWO);
			assertEquals(Vectors.empty(),root.path(HISTORY).get());
		});
		assertEquals(Maps.of(STATE,CVMLong.TWO,HISTORY,Vectors.of(1)),root.get());
	}

	@Test void flatVectorReconstructsPreAppendRootsAcrossTreeBoundariesAfterReopen() throws Exception {
		File file;
		Hash[] roots=new Hash[257];
		try (var store=EtchStore.createTemp("history")) {
			file=store.getFile();
			var history=History.<ACell>create();
			var state=Cursors.<ACell>root(Maps.empty());
			var app=new ValueComponent<>(state);
			for (int i=0;i<roots.length;i++) {
				state.set(Maps.of(KEY,i));
				roots[i]=Maps.of(STATE,app.value(),HISTORY,history.value()).getHash();
				assertEquals(i,history.capture(app));
			}
			store.setRootData(history.value());
			store.flush();
		}
		try (var store=EtchStore.create(file)) {
			AVector<ACell> versions=store.getRootData();
			var history=new History<>(Cursors.immutable(versions));
			assertEquals(roots.length,history.size());
			for (int i=0;i<roots.length;i++) {
				var app=new ValueComponent<>(history.at(i));
				assertEquals(Maps.of(KEY,i),app.value());
				assertEquals(CVMLong.create(i),app.resolve(KEY).value());
				var root=Maps.of(STATE,app.value(),HISTORY,history.prefix(i).value());
				assertEquals(roots[i],root.getHash());
			}
		}
	}
}
