package convex.core.lang;

import static convex.test.Assertions.assertBoundsError;
import static convex.test.Assertions.assertCastError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBigInteger;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.impl.ADataFn;

class DataFnIndexTest extends ACVMTest {
	private static final Keyword FIELD=Keyword.create("field");

	/** Every match agrees with invocation. A miss has its own invocation semantics. */
	private ADataFn<?> check(ACell value, ACell key, Iterable<?> expected) {
		ADataFn<?> fn=assertInstanceOf(ADataFn.class,RT.castFunction(value));
		assertEquals(1,fn.getArity());
		assertTrue(fn.hasArity(1));
		assertIterableEquals(expected,fn.getMatches(key));
		ACell[] args={key};
		assertIterableEquals(expected,fn.getMatchesForKeys(args));
		assertIterableEquals(expected,fn.getMatchesForKeys(Vectors.create(args)));
		var visited=new ArrayList<ACell>();
		fn.forEachMatch(key,visited::add);
		assertIterableEquals(expected,visited);
		visited.clear();
		fn.forEachMatchKeys(args,visited::add);
		assertIterableEquals(expected,visited);
		if (!visited.isEmpty()) {
			assertEquals(1,visited.size());
			assertEquals(visited.get(0),fn.invoke(context(),args).getResult());
		}
		return fn;
	}

	@Test
	void maps() {
		var map=Maps.of(FIELD,null,null,false);
		check(map,FIELD,map.getMatches(FIELD));
		check(map,null,map.getMatches(null));
		ACell missing=CVMLong.ONE;
		var fn=check(map,missing,List.of());
		assertTrue(fn.hasArity(2));
		ACell[] args={missing,CVMLong.ZERO};
		assertThrows(IllegalArgumentException.class,()->fn.getMatchesForKeys(args));
		assertEquals(CVMLong.ZERO,fn.invoke(context(),args).getResult());

		var index=Index.create(Strings.create("a"),CVMLong.ONE);
		check(index,Blob.fromHex("61"),List.of(CVMLong.ONE));
	}

	@Test
	void sequences() {
		var vector=Vectors.of(42L,null);
		check(vector,CVMLong.ONE,vector.getMatches(CVMLong.ONE));
		var first=vector.getMatches(CVMLong.ZERO);
		check(vector,CVMLong.ZERO,first);
		check(vector,CVMBigInteger.wrap(BigInteger.ZERO),first);
		check(vector,CVMBigInteger.create(Blob.EMPTY),first);
		var fn=check(vector,CVMLong.create(2),List.of());
		assertBoundsError(fn.invoke(context(),new ACell[] {CVMLong.create(2)}));
		check(vector,FIELD,List.of());
		assertCastError(fn.invoke(context(),new ACell[] {FIELD}));
	}

	@Test
	void sets() {
		var set=Sets.of(FIELD);
		check(set,FIELD,set.getMatches(FIELD));
		var fn=check(set,CVMLong.ZERO,List.of());
		assertTrue(fn.hasArity(2));
		assertEquals(CVMBool.FALSE,fn.invoke(context(),new ACell[] {CVMLong.ZERO}).getResult());
		ACell[] args={CVMLong.ZERO,FIELD};
		assertEquals(FIELD,fn.invoke(context(),args).getResult());
		assertThrows(IllegalArgumentException.class,()->fn.getMatchesForKeys(args));
	}

	@Test
	void keywordProjection() {
		var map=Maps.create(FIELD,CVMBool.FALSE);
		check(FIELD,map,map.getMatches(FIELD));
		check(FIELD,Maps.create(FIELD,null),Vectors.of((ACell)null));
		check(FIELD,Sets.of(FIELD),List.of(CVMBool.TRUE));
		check(FIELD,Maps.empty(),List.of());
		check(FIELD,null,List.of());
		var fn=check(FIELD,CVMLong.ZERO,List.of());
		assertCastError(fn.invoke(context(),new ACell[] {CVMLong.ZERO}));
	}
}
