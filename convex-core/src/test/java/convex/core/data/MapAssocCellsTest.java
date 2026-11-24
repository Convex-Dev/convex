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
