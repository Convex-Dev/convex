package convex.core.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import convex.core.cpos.Block;
import convex.core.cvm.Keywords;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;

class IIndexTest {

	private static <K extends ACell,V extends ACell> void checkSingle(
			IIndex<K,V> index, K[] keys, ACell... expected) {
		assertEquals(1,index.getArity());
		assertTrue(index.hasArity(1));
		assertFalse(index.hasArity(0));
		assertFalse(index.hasArity(2));
		var matches=Arrays.asList(expected);
		assertIterableEquals(matches,index.getMatches(keys[0]));
		assertIterableEquals(matches,index.getMatchesForKeys(keys));
		var visited=new ArrayList<ACell>();
		index.forEachMatch(keys[0],visited::add);
		assertEquals(matches,visited);
		visited.clear();
		index.forEachMatchKeys(keys,visited::add);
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
	void radixKeyEquivalence() {
		Index<ABlobLike<?>,CVMLong> index=Index.create(Strings.create("a"),CVMLong.ONE);
		checkSingle(index,new ABlobLike<?>[] {Blob.fromHex("61")},CVMLong.ONE);
	}

	@Test
	void multipleMatches() {
		AMap<CVMLong,AVector<ACell>> groups=Maps.create(CVMLong.ONE,Vectors.of(1L,null,1L));
		ISingleIndex<CVMLong,ACell> index=key -> groups.getOrDefault(key,Vectors.empty());
		checkSingle(index,new CVMLong[] {CVMLong.ONE},CVMLong.ONE,null,CVMLong.ONE);
		checkSingle(index,new CVMLong[] {CVMLong.ZERO});
		assertThrows(IllegalArgumentException.class,()->index.getMatchesForKeys(new CVMLong[0]));
		assertThrows(IllegalArgumentException.class,()->index.forEachMatchKeys(new CVMLong[2],v -> {}));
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

			@Override public Iterable<CVMLong> getMatchesForKeys(ACell[] keys) {
				if (!hasArity(keys.length)) throw new IllegalArgumentException();
				return groups.getOrDefault(Vectors.create(keys),Vectors.empty());
			}
		};
		ACell[] keys=key.toCellArray();
		assertFalse(index.hasArity(1));
		assertTrue(index.hasArity(2));
		assertThrows(IllegalArgumentException.class,()->index.getMatchesForKeys(new ACell[1]));
		var visited=new ArrayList<CVMLong>();
		index.forEachMatchKeys(keys,visited::add);
		assertIterableEquals(values,visited);
		var matches=index.getMatchesForKeys(keys);
		keys[1]=CVMLong.ZERO;
		assertIterableEquals(values,matches);
		assertIterableEquals(Vectors.empty(),index.getMatchesForKeys(keys));
		assertThrows(IllegalArgumentException.class,()->index.getMatches(keys[0]));
	}
}
