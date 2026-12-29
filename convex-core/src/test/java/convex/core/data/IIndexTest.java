package convex.core.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import convex.core.cpos.Block;
import convex.core.cvm.CVMTag;
import convex.core.cvm.Keywords;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;

class IIndexTest {

	static <K extends ACell,V extends ACell> void checkSingle(
			IIndex<K,V> index, K[] keys, ACell... expected) {
		assertEquals(1,index.getArity());
		assertTrue(index.hasArity(1));
		assertFalse(index.hasArity(0));
		assertFalse(index.hasArity(2));
		var matches=Arrays.asList(expected);
		assertIterableEquals(matches,index.getMatches(keys[0]));
		assertIterableEquals(matches,index.getMatchesForKeys(keys));
		AVector<K> vector=Vectors.create(keys);
		assertIterableEquals(matches,index.getMatchesForKeys(vector));
		AList<K> list=Lists.create(Arrays.asList(keys));
		assertIterableEquals(matches,index.getMatchesForKeys(list));
		var visited=new ArrayList<ACell>();
		index.forEachMatch(keys[0],visited::add);
		assertEquals(matches,visited);
		visited.clear();
		index.forEachMatchKeys(keys,visited::add);
		assertEquals(matches,visited);
		visited.clear();
		index.forEachMatchKeys(vector,visited::add);
		assertEquals(matches,visited);
		visited.clear();
		index.forEachMatchKeys(list,visited::add);
		assertEquals(matches,visited);
	}

	@Test
	void associativeValues() {
		AMap<ACell,ACell> map=Maps.of(null,false,1L,null);
		checkSingle(map,new ACell[] {null},CVMBool.FALSE);
		checkSingle(map,new ACell[] {CVMLong.ONE},(ACell)null);
		checkSingle(map,new ACell[] {CVMLong.ZERO});

		checkSingle(Vectors.of(1L,null),new CVMLong[] {CVMLong.ONE},(ACell)null);
		checkSingle(Lists.of(1L),new CVMLong[] {CVMLong.ZERO},CVMLong.ONE);
		checkSingle(Lists.of(1L),new CVMLong[] {CVMLong.ONE});
		checkSingle(Sets.of(1L),new CVMLong[] {CVMLong.ONE},CVMBool.TRUE);
		checkSingle(Sets.of(1L),new CVMLong[] {CVMLong.ZERO});
		checkSingle(Block.create(1L,Vectors.empty()),new Keyword[] {Keywords.TIMESTAMP},CVMLong.ONE);
	}

	@Test
	void rawRecordOrdinals() {
		// This field count does not describe a CVM account.
		var record=DenseRecord.create(CVMTag.ACCOUNT_STATUS,Vectors.of(null,false));
		checkSingle(record,new CVMLong[] {CVMLong.ZERO},(ACell)null);
		checkSingle(record,new CVMLong[] {CVMLong.ONE},CVMBool.FALSE);
		checkSingle(record,new CVMLong[] {CVMLong.create(-1)});
		assertNull(record.get(CVMLong.ZERO,Keywords.KEY));
		assertSame(Keywords.KEY,record.get(CVMLong.create(2),Keywords.KEY));
		assertFalse(record.containsKey(Keywords.KEY));
		assertNull(RT.ensureDataStructure(record));
		assertNull(RT.castFunction(record));
	}

	@Test
	void radixKeyEquivalence() {
		Index<ABlobLike<?>,CVMLong> index=Index.create(Strings.create("a"),CVMLong.ONE);
		checkSingle(index,new ABlobLike<?>[] {Blob.fromHex("61")},CVMLong.ONE);
	}

	@Test
	void vectorKeyOrComponents() {
		AVector<CVMLong> key=Vectors.of(1L);
		AMap<ACell,ACell> map=Maps.of(key,"vector",CVMLong.ONE,"number");
		assertIterableEquals(Vectors.of("vector"),map.getMatches(key));
		assertIterableEquals(Vectors.of("number"),map.getMatchesForKeys(key));
		assertIterableEquals(Vectors.of("vector"),map.getMatchesForKeys(Lists.of(key)));
	}

	@Test
	void multipleMatches() {
		AMap<CVMLong,AVector<ACell>> groups=Maps.create(CVMLong.ONE,Vectors.of(1L,null,1L));
		ISingleIndex<CVMLong,ACell> index=key -> groups.getOrDefault(key,Vectors.empty());
		assertFalse(index instanceof IUniqueIndex);
		checkSingle(index,new CVMLong[] {CVMLong.ONE},CVMLong.ONE,null,CVMLong.ONE);
		checkSingle(index,new CVMLong[] {CVMLong.ZERO});
		assertThrows(IllegalArgumentException.class,()->index.getMatchesForKeys(new CVMLong[0]));
		assertThrows(IllegalArgumentException.class,()->index.forEachMatchKeys(new CVMLong[2],v -> {}));
		assertThrows(IllegalArgumentException.class,()->index.getMatchesForKeys(Vectors.empty()));
		assertThrows(IllegalArgumentException.class,()->index.forEachMatchKeys(Lists.of(1L,2L),v -> {}));
		var failure=new IllegalStateException();
		assertSame(failure,assertThrows(IllegalStateException.class,
				()->index.forEachMatch(CVMLong.ONE,v -> { throw failure; })));
	}

	@Test
	void compositeLookup() {
		var key=Vectors.of("team",1L);
		AVector<CVMLong> values=Vectors.of(2L,3L);
		var groups=Maps.create(key,values);
		IIndex<ACell,CVMLong> index=new IIndex<>() {
			@Override public int getArity() { return 2; }

			@Override public Iterable<CVMLong> getMatchesForKeys(ASequence<? extends ACell> keys) {
				if (keys.count()!=getArity()) throw new IllegalArgumentException();
				return groups.getOrDefault(keys.toVector(),Vectors.empty());
			}
		};
		ACell[] keys=key.toCellArray();
		assertFalse(index.hasArity(1));
		assertTrue(index.hasArity(2));
		assertThrows(IllegalArgumentException.class,()->index.getMatchesForKeys(new ACell[1]));
		assertIterableEquals(values,index.getMatchesForKeys(key));
		var visited=new ArrayList<CVMLong>();
		index.forEachMatchKeys(Lists.of("team",1L),visited::add);
		assertIterableEquals(values,visited);
		visited.clear();
		index.forEachMatchKeys(keys,visited::add);
		assertIterableEquals(values,visited);
		var matches=index.getMatchesForKeys(keys);
		keys[1]=CVMLong.ZERO;
		assertIterableEquals(values,matches);
		assertIterableEquals(Vectors.empty(),index.getMatchesForKeys(keys));
		assertThrows(IllegalArgumentException.class,()->index.getMatches(keys[0]));
	}
}
