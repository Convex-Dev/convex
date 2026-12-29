package convex.core.data;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.cvm.CVMEncoder;
import convex.core.data.prim.CVMLong;

class VectorComparatorTest {
	private static final Comparator<CVMLong> IDS=Comparator.comparingLong(CVMLong::longValue);
	private static final Comparator<AString> NAMES=Comparator.comparing(AString::toString,String.CASE_INSENSITIVE_ORDER);
	private static final VectorComparator ORDER=VectorComparator.of(Comparator.nullsLast(NAMES),IDS.reversed());

	@Test void keyOrderKeepsPrefixesDistinct() {
		var shortKey=Vectors.of("Ada");
		var full=Vectors.of("ada",1L);
		assertTrue(ORDER.compare(shortKey,full)<0);
		assertTrue(ORDER.compare(full,shortKey)>0);
		assertEquals(0,ORDER.compare(full,Vectors.of("ADA",1L)));
		assertTrue(ORDER.compare(Vectors.of("Ada",2L),full)<0);
		assertTrue(ORDER.compare(Vectors.of("Ben",2L),full)>0);
		assertTrue(ORDER.compare(Vectors.of(null,2L),full)>0);
		assertThrows(IllegalArgumentException.class,()->ORDER.compare(full,Vectors.of("Z",1L,0L)));
		assertThrows(IllegalArgumentException.class,VectorComparator::of);
	}

	@Test void prefixRunsIncludeShortKeysAndUseColumnEquivalence() {
		BTree<AVector<ACell>,CVMLong> tree=BTree.empty(ORDER);
		tree=tree.assoc(Vectors.of("Ada",1L),CVMLong.ONE).assoc(Vectors.of("ADA",2L),CVMLong.TWO)
			.assoc(Vectors.of("Ada"),CVMLong.ZERO).assoc(Vectors.of("Ben",3L),null)
			.assoc(Vectors.of(null,4L),CVMLong.create(4));
		assertEquals(5,tree.count());
		assertEquals(CVMLong.ZERO,tree.get(Vectors.of("ada")));
		assertEquals(CVMLong.ONE,tree.get(Vectors.of("ADA",1L)));
		assertIterableEquals(Vectors.of(0,2,1),values(tree,Lists.of("aDa")));
		assertIterableEquals(Vectors.of(1),values(tree,Vectors.of("ada",1L)));
		assertIterableEquals(Vectors.of((Object)null),values(tree,Vectors.of("BEN")));
		assertIterableEquals(Vectors.of(4),values(tree,Vectors.of((Object)null)));
		assertIterableEquals(Vectors.of(0,2,1,null,4),values(tree,Vectors.empty()));
		assertTrue(values(tree,Vectors.of("Amy")).isEmpty());
		var snapshot=tree;
		assertThrows(IllegalArgumentException.class,()->values(snapshot,Vectors.of("Ada",2,3)));
		assertThrows(IllegalArgumentException.class,()->values(BTree.empty(ORDER.reversed()),Vectors.of("Ada")));
	}

	private static ArrayList<CVMLong> values(BTree<AVector<ACell>,CVMLong> tree,ASequence<?> prefix) {
		var values=new ArrayList<CVMLong>();
		VectorComparator.forEachPrefix(tree,prefix,(k,v)->values.add(v));
		return values;
	}

	@Test void multiLevelSearchSkipsUnrelatedKeysAfterDecoding() throws Exception {
		var comparisons=new AtomicInteger();
		Comparator<CVMLong> groups=(a,b)->{
			comparisons.incrementAndGet();
			return IDS.compare(a,b);
		};
		var order=VectorComparator.of(groups,IDS.reversed());
		BTree<AVector<ACell>,CVMLong> tree=BTree.empty(order);
		for (int group=0;group<10;group++) {
			for (int i=511;i>=0;i--) tree=tree.assoc(Vectors.of(group,i),CVMLong.create(i));
		}
		var bytes=Format.encodeMultiCell(tree.getData(),true);
		var decoded=(AVector<?>)CVMEncoder.INSTANCE.decodeMultiCell(bytes);
		BTree<AVector<ACell>,CVMLong> reopened=BTree.wrap(decoded,order);
		reopened.validate();
		for (int group=-1;group<=10;group++) {
			comparisons.set(0);
			var found=values(reopened,Vectors.of(group));
			assertTrue(comparisons.get()<100,"Bound searches should skip unrelated subtrees");
			assertEquals(group<0 || group>=10 ? 0 : 512,found.size());
			for (int i=0;i<found.size();i++) assertEquals(CVMLong.create(511-i),found.get(i));
		}
	}
}
