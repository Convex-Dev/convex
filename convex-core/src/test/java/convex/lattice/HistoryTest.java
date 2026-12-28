package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Hash;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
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

	@Test void directoryVersionCanBeForkedWithoutChangingHistoryOrTheLiveTree() throws Exception {
		var history=History.<AVector<ACell>>create();
		var root=Cursors.root(DLFSNode.createDirectory(CVMLong.ZERO));
		try (var dir=new DLFSDirectory(root,null,() -> CVMLong.ONE)) {
			dir.createFile("a");
			long i=history.capture(dir);
			assertSame(dir.value(),history.at(i).get());
			dir.createFile("b");
			try (var past=dir.rebind(history.at(i)); var draft=past.fork()) {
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
