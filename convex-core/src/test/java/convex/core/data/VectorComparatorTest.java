package convex.core.data;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Comparator;

import org.junit.jupiter.api.Test;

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

	@Test void sortsAJavaListAndComparesPrefixesIndependently() {
		var vectors=new ArrayList<AVector<ACell>>();
		vectors.add(Vectors.of("Ben",3));
		vectors.add(Vectors.of("Ada",1));
		vectors.add(Vectors.of("ADA",2));
		vectors.add(Vectors.of("ada"));
		vectors.sort(ORDER);
		assertIterableEquals(Vectors.of(Vectors.of("ada"),Vectors.of("ADA",2),
				Vectors.of("Ada",1),Vectors.of("Ben",3)),vectors);

		var prefix=Lists.of("Ada");
		assertEquals(0,ORDER.comparePrefix(vectors.get(1),prefix));
		assertTrue(ORDER.comparePrefix(vectors.get(3),prefix)>0);
		assertTrue(ORDER.comparePrefix(vectors.get(0),Vectors.of("Ada",1))<0);
		assertTrue(ORDER.comparePrefix(vectors.get(1),Vectors.of("ada",1))<0);
		assertEquals(0,ORDER.comparePrefix(vectors.get(3),Vectors.empty()));
		assertThrows(IllegalArgumentException.class,()->ORDER.comparePrefix(vectors.get(0),Vectors.of("Z",1,2)));
		assertThrows(IllegalArgumentException.class,()->ORDER.comparePrefix(Vectors.of("Z",1,2),prefix));
	}
}
