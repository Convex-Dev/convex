package convex.core.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Random;

import org.junit.jupiter.api.Test;

import convex.core.data.prim.CVMLong;
import convex.core.store.MemoryStore;
import convex.etch.EtchStore;

/**
 * Which cells a hash map holds after an assoc. Only the identical value is no change;
 * an equal value in other cells replaces the cells held, so that a holder can switch
 * to a persisted copy of the same data. A key is matched by value and the map keeps
 * the key it holds.
 */
public class MapAssocCellsTest {

	/** Largest map tested: beyond the leaf size, so the map is a tree */
	private static final int MAX_SIZE=70;

	/** A value too large to embed, so that it is a cell of its own */
	private static ABlob value(long seed) {
		return Blobs.createRandom(new Random(seed),200).toFlatBlob();
	}

	private static AHashMap<ACell,ACell> map(int size) {
		AHashMap<ACell,ACell> map=Maps.empty();
		for (int i=0;i<size;i++) map=map.assoc(CVMLong.create(i),value(i));
		return map;
	}

	@Test void preferenceFollowsKeysAcrossSplitsAndPromotions() {
		for (int size=1;size<=MAX_SIZE;size++) {
			var small=map(size);
			var large=map(size+1);
			var added=Maps.preferRepresentation(small,large);
			var removed=Maps.preferRepresentation(large,small);
			assertEquals(large.getEncoding(),added.getEncoding());
			assertEquals(small.getEncoding(),removed.getEncoding());
			for (int i=0;i<size;i++) {
				ACell key=CVMLong.create(i);
				assertSame(small.get(key),added.get(key));
				assertSame(large.get(key),removed.get(key));
			}
			assertSame(added,Maps.preferRepresentation(small,added));
		}
	}

	@Test void multipleEditedPathsKeepOneSharedSiblingAndRestoreTheOthers() {
		var untouched=value(100);
		AHashMap<ACell,ACell> held=Maps.of(0,untouched);
		AHashMap<ACell,ACell> edit=held;
		for (int i=1;i<=4;i++) {
			AHashMap<ACell,ACell> before=Maps.of(0,value(i),1,0);
			AHashMap<ACell,ACell> after=Maps.of(0,value(i),1,i);
			for (int j=0;j<8;j++) {
				before=Maps.of(0,before,1,untouched);
				after=Maps.of(0,after,1,untouched);
			}
			held=held.assoc(CVMLong.create(i),before);
			edit=edit.assoc(CVMLong.create(i),after);
		}
		var result=Maps.preferRepresentation(held,edit);
		assertEquals(edit,result);
		assertSame(untouched,result.get(CVMLong.ZERO));
		for (int i=1;i<=4;i++) {
			AMap<?,?> before=(AMap<?,?>)held.get(CVMLong.create(i));
			AMap<?,?> after=(AMap<?,?>)result.get(CVMLong.create(i));
			for (int j=0;j<8;j++) {
				assertSame(before.get(CVMLong.ONE),after.get(CVMLong.ONE));
				before=(AMap<?,?>)before.get(CVMLong.ZERO);
				after=(AMap<?,?>)after.get(CVMLong.ZERO);
			}
			assertSame(before.get(CVMLong.ZERO),after.get(CVMLong.ZERO));
		}
		assertSame(result,Maps.preferRepresentation(held,result));
	}

	@Test void repeatedPathsInSavedGraphsStayShared() throws IOException {
		// Keep every map non-embedded. Each side has 41 distinct maps but
		// the changed leaf is reachable by 2^40 paths in both of them.
		var s=value(200);
		AHashMap<ACell,ACell> held=Maps.of(0,0,1,s,2,s,3,s,4,s,5,s);
		var target=held.assoc(CVMLong.ZERO,CVMLong.ONE);
		for (int i=0;i<40;i++) {
			held=Maps.of(0,held,1,held,2,s,3,s,4,s);
			target=Maps.of(0,target,1,target,2,s,3,s,4,s);
		}
		var store=new MemoryStore();
		var saved=store.persist(held);
		var edited=store.persist(target);
		assertSame(saved.get(CVMLong.ZERO),saved.get(CVMLong.ONE));
		assertSame(edited.get(CVMLong.ZERO),edited.get(CVMLong.ONE));
		assertSame(edited,Maps.preferRepresentation(saved,edited));
	}

	@Test void aSharedEditKeepsTheSeniorCopyEvenAtDepth() {
		var original=value(1);
		AHashMap<ACell,ACell> held=Maps.of(0,original,1,0);
		AHashMap<ACell,ACell> target=Maps.of(0,value(1),1,1);
		// Two paths to the same child at each of 40 levels, then a deep chain.
		for (int i=0;i<2000;i++) {
			held=i<40 ? Maps.of(0,held,1,held) : Maps.of(0,held);
			target=i<40 ? Maps.of(0,target,1,target) : Maps.of(0,target);
		}
		AMap<?,?> result=Maps.preferRepresentation(held,target);
		assertEquals(target.getHash(),result.getHash());
		for (int i=0;i<2000;i++) result=(AMap<?,?>)result.get(CVMLong.ZERO);
		assertSame(original,result.get(CVMLong.ZERO));
	}

	@Test public void assocOfTheIdenticalValueReturnsTheSameMap() throws IOException {
		for (int size=0;size<=MAX_SIZE;size++) {
			AHashMap<ACell,ACell> map=map(size);
			AHashMap<ACell,ACell> persisted=new MemoryStore().persist(map);
			for (int i=0;i<size;i++) {
				ACell key=CVMLong.create(i);
				assertSame(map,map.assoc(key,map.get(key)));
				assertSame(persisted,persisted.assoc(key,persisted.get(key)));
			}
		}
	}

	/** A map read back from a store returns itself too, whatever reference the tree holds each child by */
	@Test public void assocOfTheIdenticalValueReturnsTheSameMapLoadedFromAStore() throws IOException {
		int[] sizes={1,MapLeaf.MAX_ENTRIES,MapLeaf.MAX_ENTRIES+1,MAX_SIZE};
		ArrayList<Hash> hashes=new ArrayList<>();
		File file;
		try (EtchStore store=EtchStore.createTemp("map-assoc-cells")) {
			file=store.getFile();
			for (int size:sizes) hashes.add(store.persist(map(size)).getHash());
			store.flush();
		}
		try (EtchStore store=EtchStore.create(file)) {
			for (int n=0;n<sizes.length;n++) {
				AHashMap<ACell,ACell> loaded=store.<AHashMap<ACell,ACell>>refForHash(hashes.get(n)).getValue();
				for (int i=0;i<sizes[n];i++) {
					ACell key=CVMLong.create(i);
					assertSame(loaded,loaded.assoc(key,loaded.get(key)),"size "+sizes[n]+" key "+i);
				}
			}
		}
	}

	@Test public void assocUnderAnEqualKeyInOtherCellsKeepsTheKeyHeld() {
		for (int size=1;size<=MAX_SIZE;size++) {
			AHashMap<ACell,ACell> map=Maps.empty();
			for (int i=0;i<size;i++) map=map.assoc(value(2000+i),value(i));
			for (int i=0;i<size;i++) {
				ACell held=map.getEntry(value(2000+i)).getKey();
				ACell copy=value(2000+i);
				assertNotSame(held,copy);

				// The identical value: no change, whichever object names the key
				assertSame(map,map.assoc(copy,map.get(held)));

				AHashMap<ACell,ACell> result=map.assoc(copy,value(3000+i));
				assertSame(held,result.getEntry(copy).getKey());
			}
		}
	}

	@Test public void assocOfAnEqualValueInOtherCellsHoldsTheCellsGiven() {
		for (int size=1;size<=MAX_SIZE;size++) {
			AHashMap<ACell,ACell> map=map(size);
			for (int i=0;i<size;i++) {
				ACell key=CVMLong.create(i);
				ACell copy=value(i);
				assertNotSame(map.get(key),copy);

				AHashMap<ACell,ACell> result=map.assoc(key,copy);

				assertSame(copy,result.get(key));
				assertEquals(map,result);
				assertEquals(map.getHash(),result.getHash());
				assertEquals(map.getEncoding(),result.getEncoding());
				for (int j=0;j<size;j++) {
					if (j!=i) assertSame(map.get(CVMLong.create(j)),result.get(CVMLong.create(j)));
				}
			}
		}
	}

	@Test public void assocOfADifferentValueReplacesIt() {
		for (int size=1;size<=MAX_SIZE;size++) {
			AHashMap<ACell,ACell> map=map(size);
			ACell key=CVMLong.create(size-1);
			ACell other=value(1000+size);

			AHashMap<ACell,ACell> result=map.assoc(key,other);

			assertSame(other,result.get(key));
			assertNotEquals(map,result);
			assertEquals(map.count(),result.count());
		}
	}
}
