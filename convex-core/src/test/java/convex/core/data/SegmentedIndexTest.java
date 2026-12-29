package convex.core.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import convex.core.data.prim.CVMLong;
import convex.core.lang.impl.MapFn;

class SegmentedIndexTest {
	private static final CVMLong A=CVMLong.ZERO;
	private static final CVMLong B=CVMLong.ONE;

	/** Nested maps with a callable map as the last index. */
	private record Groups(int getArity, AMap<ACell,ACell> groups) implements ISegmentedIndex<ACell,ACell> {
		@Override
		public IIndex<ACell,ACell> getSubIndex(ACell key) {
			AMap<ACell,ACell> child=groups.getIn(key);
			if (child==null) return null;
			return getArity==2 ? MapFn.wrap(child) : new Groups(getArity-1,child);
		}

		@Override
		public Iterable<ACell> getMatches(ACell key) {
			AMap<ACell,ACell> child=groups.getIn(key);
			if (child==null) return Vectors.empty();
			return getArity==2 ? child.values() : new Groups(getArity-1,child).getAllMatches();
		}

		@Override
		public Iterable<ACell> getAllMatches() {
			var result=new ArrayList<ACell>();
			groups.forEach((key,child)->forEachMatch(key,result::add));
			return result;
		}
	}

	private static final Groups INDEX=new Groups(3,Maps.of(
			A,Maps.of(A,Maps.of(A,null),B,Maps.of(null,B)),
			B,Maps.of(B,Maps.of(A,B))));

	private static void check(ACell[] keys, ACell... expected) {
		assertTrue(INDEX.hasArity(keys.length));
		var visited=new ArrayList<ACell>();
		INDEX.forEachMatchKeys(keys,visited::add);
		var matches=INDEX.getMatchesForKeys(keys);
		var vector=Vectors.create(keys);
		var list=Lists.create(Arrays.asList(keys));
		for (ASequence<ACell> sequence:java.util.List.of(vector,list)) {
			assertIterableEquals(visited,INDEX.getMatchesForKeys(sequence));
			var fromSequence=new ArrayList<ACell>();
			INDEX.forEachMatchKeys(sequence,fromSequence::add);
			assertEquals(visited,fromSequence);
		}
		Arrays.fill(keys,null);
		assertIterableEquals(visited,matches);
		// Segment order is unspecified. Compare as a multiset, including nil.
		for (ACell value:expected) assertTrue(visited.remove(value));
		assertTrue(visited.isEmpty());
	}

	@Test
	void prefixes() {
		check(new ACell[0],null,B,B);
		check(new ACell[] {A},null,B);
		check(new ACell[] {A,A},(ACell)null);
		check(new ACell[] {A,B,null},B);
		check(new ACell[] {A,A,A},(ACell)null);
		check(new ACell[] {A,B,A});
		check(new ACell[] {B,A,B});
		check(new ACell[] {null,B});
		assertNull(INDEX.getSubIndex(null));
		assertIterableEquals(INDEX.getMatches(A),INDEX.getMatchesForKeys(new ACell[] {A}));
	}

	@Test
	void functionDefaultsAreNotKeys() {
		var child=INDEX.getSubIndex(A);
		assertEquals(2,child.getArity());
		assertIterableEquals(child.getMatchesForKeys(new ACell[] {B,null}),
				INDEX.getMatchesForKeys(new ACell[] {A,B,null}));
		assertFalse(INDEX.hasArity(-1));
		assertFalse(INDEX.hasArity(4));
		assertThrows(IllegalArgumentException.class,()->INDEX.getMatchesForKeys(new ACell[] {A,B,A,B}));
		assertThrows(IllegalArgumentException.class,()->INDEX.forEachMatchKeys(new ACell[4],v -> {}));
		assertThrows(IllegalArgumentException.class,()->INDEX.getMatchesForKeys(Vectors.of(A,B,A,B)));
		assertThrows(IllegalArgumentException.class,()->INDEX.forEachMatchKeys(Lists.of(A,B,A,B),v -> {}));
	}
}
