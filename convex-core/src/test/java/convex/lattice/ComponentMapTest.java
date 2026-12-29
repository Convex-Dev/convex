package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;

class ComponentMapTest {
	private static final AString A=Strings.intern("a"), B=Strings.intern("b");

	private static final class Counter extends ALatticeComponent<CVMLong> {
		final ABlobLike<?> name;

		Counter(ABlobLike<?> name,AForkableCursor<CVMLong> cursor) {
			super(cursor);
			this.name=name;
		}

		void increment() {
			cursor().update(n -> n==null?CVMLong.ONE:CVMLong.create(n.longValue()+1));
		}
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void lazyChildrenShareStorageAndRespectTheirBinding(boolean indexed) {
		var root=new Root<ACell>();
		ComponentMap<AString,CVMLong,Counter> counters=indexed
			?ComponentMap.index(root.path(),Counter::new)
			:ComponentMap.hashMap(root.path(),Counter::new);
		Counter a=counters.get(A);
		assertSame(A,a.name);
		assertFalse(a.exists());
		assertTrue(counters.isEmpty());
		assertNull(root.get());
		a.increment();
		assertEquals(indexed,root.get() instanceof Index<?,?>);
		assertEquals(CVMLong.ONE,counters.get(A).value());

		var visited=new ArrayList<AString>();
		counters.forEach((key,counter) -> {
			visited.add(key);
			assertSame(key,counter.name);
			counter.increment();
			counters.get(B).increment();
		});
		assertEquals(java.util.List.of(A),visited);
		assertEquals(CVMLong.TWO,a.value());
		assertEquals(CVMLong.ONE,counters.get(B).value());
		assertEquals(2,counters.size());

		root.set(indexed?Maps.empty():Index.none());
		assertThrows(IllegalStateException.class,a::increment);
		assertThrows(IllegalStateException.class,counters::size);
	}

	@Test void hashMapPreservesNilKeysAndStoredNil() {
		var root=new Root<AHashMap<AString,CVMLong>>(Maps.of(null,null));
		var counters=ComponentMap.hashMap(root,Counter::new);
		assertTrue(counters.containsKey(null));
		assertNull(counters.get(null).value());
		var fixed=ComponentMap.hashMap(root.snapshot(),Counter::new);
		counters.get(null).increment();
		assertNull(fixed.get(null).value());
		assertThrows(ReadOnlyCursorException.class,fixed.get(null)::increment);
		assertEquals(CVMLong.ONE,counters.get(null).value());
	}

	@Test void indexBindsTheRequestedKeyAndSharesEquivalentLocations() {
		var root=new Root<Index<ABlobLike<?>,CVMLong>>();
		var counters=ComponentMap.index(root,Counter::new);
		assertThrows(IllegalArgumentException.class,() -> counters.get(null));
		counters.get(A).increment();
		var keyword=Keyword.intern("a");
		assertSame(keyword,counters.get(keyword).name);
		counters.get(keyword).increment();
		assertEquals(1,counters.size());
		assertEquals(CVMLong.TWO,counters.get(A).value());
	}
}
