package convex.core.data;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import convex.core.cvm.Address;
import convex.core.data.prim.CVMLong;

class PackedIndexTest {
	private static final CVMLong A=CVMLong.ZERO, B=CVMLong.ONE;

	private static void check(IIndex<ABlobLike<?>,CVMLong> index, ABlobLike<?>[] keys, CVMLong... expected) {
		var values=Arrays.asList(expected);
		var matches=index.getMatchesForKeys(keys);
		var visited=new ArrayList<CVMLong>();
		index.forEachMatchKeys(keys,visited::add);
		assertEquals(values,visited);
		AVector<ABlobLike<?>> vector=Vectors.create(keys);
		assertIterableEquals(values,index.getMatchesForKeys(vector));
		visited.clear();
		index.forEachMatchKeys(Lists.create(Arrays.asList(keys)),visited::add);
		assertEquals(values,visited);
		if (keys.length==1) {
			assertIterableEquals(values,index.getMatches(keys[0]));
			visited.clear();
			index.forEachMatch(keys[0],visited::add);
			assertEquals(values,visited);
		}
		Arrays.fill(keys,null);
		assertIterableEquals(values,matches);
	}

	@Test void packedPrefixes() {
		var a=Hash.fromHex("01".repeat(32));
		var b=Hash.fromHex("ff".repeat(32));
		var t=Address.create(1);
		var u=Address.create(2);
		Index<ABlob,CVMLong> data=Index.none();
		data=data.assoc(a.append(b).append(u.toBlob()),B)
				.assoc(a.append(b).append(t.toBlob()),null)
				.assoc(a.append(a).append(u.toBlob()),A)
				.assoc(b.append(b).append(t.toBlob()),B);
		int[] widths={32,32,8};
		var index=SegmentedIndex.create(data,widths);
		assertInstanceOf(IUniqueIndex.class,index);
		widths[0]=8;
		assertEquals(3,index.getArity());
		check(index,new ABlobLike<?>[0],A,null,B,B);
		check(index,new ABlobLike<?>[] {a},A,null,B);
		check(index,new ABlobLike<?>[] {a,b},null,B);
		check(index,new ABlobLike<?>[] {b,b},B);
		check(index,new ABlobLike<?>[] {a,b,t},(CVMLong)null);
		check(index,new ABlobLike<?>[] {a,a,t});
		check(index,new ABlobLike<?>[] {b,a});
		check(index,new ABlobLike<?>[] {a,t});
		check(index,new ABlobLike<?>[] {null});
		var child=index.getSubIndex(a);
		assertEquals(2,child.getArity());
		check(child,new ABlobLike<?>[] {b,u},B);
		check(child,new ABlobLike<?>[] {b},null,B);
		check(child.getSubIndex(b),new ABlobLike<?>[] {t},(CVMLong)null);
		assertNull(index.getSubIndex(b).getSubIndex(a));
		assertNull(index.getSubIndex(t));
		assertThrows(IllegalArgumentException.class,()->index.getMatchesForKeys(new ABlobLike<?>[4]));
		assertThrows(IllegalArgumentException.class,()->index.forEachMatchKeys(Vectors.of(a,b,t,u),v->{}));
	}

	@Test void onlyWholeKeysMatch() {
		var data=Index.create(Blob.fromHex("61"),A)
				.assoc(Blob.fromHex("6100"),B).assoc(Blob.fromHex("620000"),A);
		var index=SegmentedIndex.create(data,1,1);
		check(index,new ABlobLike<?>[0],B);
		check(index,new ABlobLike<?>[] {Strings.create("a")},B);
		check(index,new ABlobLike<?>[] {Strings.create("b")});
		assertNull(index.getSubIndex(Strings.create("b")));
		assertFalse(SegmentedIndex.create(data,1,2,3).getAllMatches().iterator().hasNext());
	}

	@Test void layoutBounds() {
		var key=Blob.wrap(new byte[255]);
		var data=Index.create(key,A);
		assertThrows(IllegalArgumentException.class,()->SegmentedIndex.create(data));
		assertThrows(IllegalArgumentException.class,()->SegmentedIndex.create(data,0));
		assertThrows(IllegalArgumentException.class,()->SegmentedIndex.create(data,-1));
		assertThrows(IllegalArgumentException.class,()->SegmentedIndex.create(data,1,Integer.MAX_VALUE));
		assertThrows(IllegalArgumentException.class,()->SegmentedIndex.create(data,128,128));
		check(SegmentedIndex.create(data,255),new ABlobLike<?>[] {key},A);
		var longer=Index.create(key.append(Blob.SINGLE_ONE),B);
		check(SegmentedIndex.create(longer,255),new ABlobLike<?>[] {key});
	}

	/** One outer key selects a physical index with its own two-component layout. */
	private record Nested(Index<ABlob,Index<ABlob,CVMLong>> outer) implements ISegmentedIndex<ABlobLike<?>,CVMLong> {
		@Override public int getArity() { return 3; }

		@Override public SegmentedIndex<CVMLong> getSubIndex(ABlobLike<?> key) {
			var inner=outer.get(key);
			return inner==null ? null : SegmentedIndex.create(inner,32,8);
		}

		@Override public Iterable<CVMLong> getMatches(ABlobLike<?> key) {
			var child=getSubIndex(key);
			return child==null ? java.util.List.of() : child.getAllMatches();
		}

		@Override public Iterable<CVMLong> getAllMatches() {
			var values=new ArrayList<CVMLong>();
			outer.forEach((k,v)->forEachMatch(k,values::add));
			return values;
		}
	}

	@Test void nestedKeysCanDifferAfterByte255() {
		ABlob prefix=Blob.wrap(new byte[224]);
		var a=Blob.wrap(new byte[32]);
		var b=Blob.fromHex("00".repeat(31)+"01");
		var t=Blob.wrap(new byte[8]);
		assertTrue(Index.keyMatch(prefix.append(a).append(t),prefix.append(b).append(t)));
		var inner=Index.create(a.append(t),A).assoc(b.append(t),B);
		var index=new Nested(Index.create(prefix,inner));
		check(index,new ABlobLike<?>[0],A,B);
		check(index,new ABlobLike<?>[] {prefix},A,B);
		check(index,new ABlobLike<?>[] {prefix,b},B);
		check(index,new ABlobLike<?>[] {prefix,a,t},A);
		check(index,new ABlobLike<?>[] {prefix,b,t},B);
	}
}
