package convex.core.data;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;

import org.junit.jupiter.api.Test;

import convex.core.data.prim.CVMLong;

class OrderedIndexTest {
	private static final CVMLong ZERO=CVMLong.ZERO, ONE=CVMLong.ONE, TWO=CVMLong.create(2);

	private static <K extends ACell,V extends ACell> java.util.List<MapEntry<K,V>> range(
			IOrderedIndex<K,V> index, K lower, K upper) {
		var result=new ArrayList<MapEntry<K,V>>();
		index.forEachRange(lower,upper,(k,v)->result.add(MapEntry.create(k,v)));
		return result;
	}

	@Test void sameKeysDifferentOrders() {
		var data=new HashMap<CVMLong,CVMLong>();
		data.put(ZERO,TWO);
		data.put(ONE,null);
		data.put(TWO,ZERO);
		Comparator<CVMLong> ascending=Comparator.comparingLong(CVMLong::longValue);
		var forward=OrderedIndex.create(data,ascending);
		var backward=OrderedIndex.create(data,ascending.reversed());
		data.clear();
		assertInstanceOf(IUniqueIndex.class,backward);
		assertSame(ascending,forward.comparator());
		assertEquals(Arrays.asList(MapEntry.create(ZERO,TWO),MapEntry.create(ONE,null)),range(forward,ZERO,TWO));
		assertEquals(Arrays.asList(MapEntry.create(TWO,ZERO),MapEntry.create(ONE,null)),range(backward,TWO,ZERO));
		assertTrue(range(backward,ONE,ONE).isEmpty());
		assertThrows(IllegalArgumentException.class,()->range(backward,ZERO,TWO));
		IIndexTest.checkSingle(backward,new CVMLong[] {ONE},(ACell)null);
		IIndexTest.checkSingle(backward,new CVMLong[] {CVMLong.create(3)});
		var error=new IllegalStateException();
		assertSame(error,assertThrows(IllegalStateException.class,
				()->backward.forEachRange(TWO,ZERO,(k,v)->{ throw error; })));
	}

	@Test void comparatorDefinesEquivalenceAndNilOrder() {
		var upper=Strings.create("A");
		var lower=Strings.create("a");
		var end=Strings.create("B");
		Comparator<AString> order=Comparator.nullsFirst(Comparator.comparing(AString::toString,String.CASE_INSENSITIVE_ORDER));
		AMap<AString,CVMLong> data=Maps.of(null,ZERO,upper,ONE,end,TWO);
		var index=OrderedIndex.create(data,order);
		IIndexTest.checkSingle(index,new AString[] {lower},ONE);
		IIndexTest.checkSingle(index,new AString[] {null},ZERO);
		assertEquals(Arrays.asList(MapEntry.create(null,ZERO),MapEntry.create(upper,ONE)),range(index,null,end));
		assertTrue(range(index,upper,lower).isEmpty());
		assertThrows(IllegalArgumentException.class,()->OrderedIndex.create(data.assoc(lower,null),order));
		assertFalse(data instanceof IOrderedIndex);
	}

	@Test void radixOrderUsesEffectiveBytes() {
		var a=Strings.create("a");
		var alias=Blob.fromHex("61");
		var prefix=Blob.wrap(new byte[255]);
		var longer=prefix.append(Blob.SINGLE_ONE);
		var high=Blob.fromHex("ff");
		Index<ABlobLike<?>,CVMLong> index=Index.none();
		index=index.assoc(a,ONE).assoc(longer,null).assoc(high,TWO);
		assertInstanceOf(IUniqueIndex.class,index);
		assertEquals(0,index.comparator().compare(a,alias));
		assertEquals(0,index.comparator().compare(prefix,longer));
		assertTrue(index.comparator().compare(alias,high)<0);
		assertEquals(Arrays.asList(MapEntry.create(longer,null),MapEntry.create(a,ONE)),range(index,prefix,high));
		assertTrue(range(index,a,alias).isEmpty());
		IOrderedIndex<ABlobLike<?>,CVMLong> ordered=index;
		assertThrows(IllegalArgumentException.class,()->range(ordered,high,a));
	}

	@Test void rangeAtEachSegment() {
		var a=Blob.fromHex("61");
		var b=Blob.fromHex("62");
		var c=Blob.fromHex("63");
		var data=Index.create(a.append(a),ZERO).assoc(a.append(b),null)
				.assoc(b.append(a),ONE).assoc(b,TWO).assoc(c.append(a),TWO);
		var index=SegmentedIndex.create(data,1,1);
		assertEquals(Arrays.asList(MapEntry.create(a,ZERO),MapEntry.create(a,null),MapEntry.create(b,ONE)),
				range(index,Strings.create("a"),c));
		assertEquals(Arrays.asList(MapEntry.create(b,null)),range(index.getSubIndex(a),b,c));
		assertThrows(IllegalArgumentException.class,()->range(index,c,b));
		assertThrows(IllegalArgumentException.class,()->range(index,Blob.EMPTY,b));
	}
}
