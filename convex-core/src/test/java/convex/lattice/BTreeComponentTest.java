package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.BTree;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.OrderedTrees;
import convex.core.data.Strings;
import convex.core.data.VectorComparator;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;
import convex.lattice.cursor.Transactions;
import convex.test.Persisters;

class BTreeComponentTest {
	private static final AString A=Strings.create("Ada"), B=Strings.create("Ben");
	private static final Comparator<AString> NAMES=Comparator.comparing(AString::toString,String.CASE_INSENSITIVE_ORDER);
	private static final Comparator<CVMLong> IDS=Comparator.comparingLong(CVMLong::longValue);

	@Test void compositeKeysIndexRepeatedNamesWithNilValues() throws Exception {
		var order=VectorComparator.of(NAMES,IDS.reversed());
		var index=new BTreeComponent<AVector<ACell>,ACell>(new Root<>(),order);
		index.execute(draft -> {
			draft.put(Vectors.of("Ada",12),null);
			draft.put(Vectors.of("ADA",37),null);
			draft.put(Vectors.of("Ben",12),null);
		});
		assertTrue(index.containsKey(Vectors.of("ada",12)));
		assertFalse(index.containsKey(Vectors.of("ada")));
		var snapshot=index.tree();
		assertEquals(2,OrderedTrees.seekPrefix(snapshot,Vectors.of("Ben")));
		var first=OrderedTrees.firstEntryWithPrefix(snapshot,Vectors.of("ada"));
		assertEquals(Vectors.of("ADA",37),first.getKey());
		assertNull(first.getValue());
		var ids=new ArrayList<ACell>();
		OrderedTrees.forEachPrefix(index.tree(),Vectors.of("ada"),(key,value)->{
			assertNull(value);
			ids.add(key.get(1));
			index.remove(key);
		});
		assertIterableEquals(Vectors.of(37,12),ids);
		assertEquals(1,index.size());
		assertTrue(index.containsKey(Vectors.of("Ben",12)));
		index.tree().validate();
	}

	@Test void lazyChildDistinguishesMissingKeysAndStoredNil() {
		var root=new Root<Index<AString,ACell>>();
		var parent=new IndexComponent<>(root);
		var names=new BTreeComponent<AString,CVMLong>(parent.entry(A),NAMES);
		var alias=Strings.create("ADA");
		var child=names.entry(alias);
		assertFalse(child.exists());
		assertTrue(names.isEmpty());
		assertNull(names.remove(B));
		names.clear();
		child.set(null);
		assertNull(root.get());

		parent.put(B,CVMLong.TWO);
		assertNull(names.put(A,null));
		assertTrue(child.exists());
		assertTrue(names.containsKey(alias));
		var matches=names.getMatchesForKeys(Vectors.create(alias)).iterator();
		assertNull(matches.next());
		assertFalse(matches.hasNext());
		assertTrue(parent.get(A) instanceof AVector<?>);
		child.set(CVMLong.ONE);
		assertSame(A,names.tree().entryAt(0).getKey());
		assertEquals(CVMLong.ONE,names.remove(A));
		assertFalse(child.exists());
		assertEquals(Vectors.empty(),parent.get(A));
		assertSame(CVMLong.TWO,parent.get(B));
	}

	@Test void atomicBatchAndStableRangeRead() throws Exception {
		var root=new Root<AVector<ACell>>();
		var ids=new BTreeComponent<CVMLong,CVMLong>(root,IDS.reversed());
		var commits=new ArrayList<AVector<ACell>>();
		try (var watch=root.watch((before,after)->commits.add(after.get()))) {
			ids.execute(draft -> {
				for (int i=0;i<100;i++) draft.put(CVMLong.create(i),CVMLong.create(2*i));
			});
		}
		assertEquals(List.of(root.get()),commits);
		ids.tree().validate();
		var snapshot=ids.snapshot();
		var scan=ids.tree().listIterator(50);
		assertSame(ids.comparator(),snapshot.comparator());
		var visited=new ArrayList<CVMLong>();
		ids.forEachRange(CVMLong.create(3),CVMLong.ZERO,(k,v)->{
			visited.add(v);
			ids.clear();
		});
		assertEquals(List.of(CVMLong.create(6),CVMLong.create(4),CVMLong.TWO),visited);
		assertTrue(ids.isEmpty());
		assertEquals(CVMLong.create(49),scan.next().getKey());
		assertEquals(CVMLong.create(49),scan.previous().getKey());
		assertEquals(100,snapshot.size());
		assertThrows(ReadOnlyCursorException.class,snapshot::clear);
	}

	@Test void nestedTreeReopensFromTheOuterRoot() throws Exception {
		var outer=new BTreeComponent<AString,AVector<ACell>>(new Root<>(),NAMES);
		var inner=new BTreeComponent<CVMLong,AString>(outer.entry(A),IDS);
		inner.put(CVMLong.ONE,B);
		inner.put(CVMLong.TWO,A);
		assertEquals(1,outer.size());
		BTree<CVMLong,AString> reopened=BTree.wrap(outer.get(A),IDS);
		reopened.validate();
		assertEquals(B,reopened.get(CVMLong.ONE));
		assertEquals(2,inner.size());
	}

	@Test void retryReturnsTheDisplacedValueAndPreservesConcurrentEdits() {
		var winner=BTree.<AString,CVMLong>empty(NAMES).assoc(A,CVMLong.ONE).assoc(B,CVMLong.TWO);
		var root=new Root<AVector<ACell>>() {
			@Override protected boolean install(AVector<ACell> held,AVector<ACell> next) {
				if (held==null) {
					assertTrue(super.install(null,winner.getData()));
					return false;
				}
				return super.install(held,next);
			}
		};
		var names=new BTreeComponent<AString,CVMLong>(root,NAMES);
		assertEquals(CVMLong.ONE,names.put(A,CVMLong.ZERO));
		assertEquals(CVMLong.ZERO,names.get(A));
		assertEquals(CVMLong.TWO,names.get(B));
	}

	@Test void entryWatchRespectsTheComparator() {
		var names=new BTreeComponent<AString,CVMLong>(new Root<>(),NAMES);
		var changes=new ArrayList<CVMLong>();
		var alias=names.<CVMLong>entry(Strings.create("ada"));
		try (var watch=alias.watch((before,after)->changes.add(after.get()))) {
			names.put(A,CVMLong.ONE);
			names.put(B,CVMLong.ZERO);
			names.put(A,CVMLong.TWO);
		}
		assertEquals(List.of(CVMLong.ONE,CVMLong.TWO),changes);
	}

	@Test void rowsAndSecondaryKeysCommitOrRollBackTogether() {
		Root<AHashMap<AString,ACell>> root=Root.create(Maps.empty());
		var rows=Strings.create("rows");
		var index=Strings.create("names");
		Transactions.execute(root,draft -> {
			var table=new MapComponent<>(draft);
			new MapComponent<CVMLong,AString>(table.entry(rows)).put(CVMLong.ONE,A);
			new BTreeComponent<AString,CVMLong>(table.entry(index),NAMES).put(A,CVMLong.ONE);
			assertTrue(root.get().isEmpty());
		});
		AHashMap<AString,ACell> before=root.get();
		assertThrows(IllegalStateException.class,()->Transactions.execute(root,draft -> {
			var table=new MapComponent<>(draft);
			new MapComponent<CVMLong,AString>(table.entry(rows)).put(CVMLong.TWO,B);
			var names=new BTreeComponent<AString,CVMLong>(table.entry(index),NAMES);
			names.put(B,CVMLong.TWO);
			throw new IllegalStateException("Abort");
		}));
		assertSame(before,root.get());
		var table=new MapComponent<>(root);
		assertEquals(A,new MapComponent<CVMLong,AString>(table.entry(rows)).get(CVMLong.ONE));
		var names=new BTreeComponent<AString,CVMLong>(table.entry(index),NAMES);
		assertEquals(CVMLong.ONE,names.get(A));
		assertFalse(names.containsKey(B));
	}

	@Test void persistenceKeepsStoredKeyAndReplacesEqualCells() throws Exception {
		var names=new BTreeComponent<AString,Blob>(new Root<>(),NAMES);
		var alias=Strings.create("ada");
		var held=Blob.wrap(new byte[]{1,2,3});
		var copy=Blob.wrap(new byte[]{1,2,3});
		names.put(A,held);
		var before=names.value();
		assertSame(held,names.put(alias,copy));
		assertSame(before,names.value());
		names.entry(alias).persist(Persisters.replacing(v->copy));
		assertSame(copy,names.get(A));
		assertSame(A,names.tree().entryAt(0).getKey());
		assertEquals(before,names.value());
	}

	@Test void forkOnlyPublishesUncontestedChanges() {
		var names=new BTreeComponent<AString,CVMLong>(new Root<>(),NAMES);
		var fork=names.fork();
		fork.put(A,CVMLong.ONE);
		assertTrue(names.isEmpty());
		fork.sync();
		assertEquals(CVMLong.ONE,names.get(A));
		fork.remove(A);
		names.put(B,CVMLong.TWO);
		assertThrows(MergeConflictException.class,fork::sync);
		assertEquals(2,names.size());
		assertThrows(UnsupportedOperationException.class,()->names.merge(Vectors.empty()));
	}

	@Test void incompatibleStorageIsNeverReplaced() {
		var root=Root.<ACell>create(CVMLong.ONE);
		var names=new BTreeComponent<AString,CVMLong>(root.path(),NAMES);
		assertThrows(IllegalStateException.class,names::tree);
		assertThrows(IllegalStateException.class,()->names.put(A,CVMLong.TWO));
		assertThrows(IllegalStateException.class,()->names.entry(A).set(null));
		assertThrows(IllegalStateException.class,names::clear);
		assertSame(CVMLong.ONE,root.get());
	}
}
