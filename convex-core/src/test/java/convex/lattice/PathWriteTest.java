package convex.lattice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.util.Utils;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.PathCursor;
import convex.lattice.cursor.Root;
import convex.lattice.generic.IndexLattice;
import convex.lattice.generic.JSONLattice;
import convex.lattice.generic.KeyedLattice;
import convex.lattice.generic.LWWLattice;
import convex.lattice.generic.MapLattice;

/**
 * Path writes: {@link PathCursor#assocExisting} never invents a container and never
 * replaces one that cannot hold its key, and {@link LatticeComponent#assocIn} also
 * creates an absent base from the {@link ALattice} it is given. Typed intermediates come
 * from the component that owns each level, through its entry view.
 */
public class PathWriteTest {

	static final Keyword KEY_A = Keyword.intern("a");
	static final Keyword KEY_B = Keyword.intern("b");

	@SuppressWarnings("unchecked")
	@Test
	public void testNullRootWithKeyedLattice() {
		// KeyedLattice.zero() -> Index.EMPTY
		KeyedLattice kl = KeyedLattice.create("a", LWWLattice.INSTANCE);

		ACell result = LatticeComponent.assocIn(null, CVMLong.create(42), kl, KEY_A);

		assertNotNull(result);
		assertTrue(result instanceof Index, "Root should be Index, got " + result.getClass().getSimpleName());
		Index<Keyword, ACell> idx = (Index<Keyword, ACell>) result;
		assertEquals(CVMLong.create(42), idx.get(KEY_A));
	}

	@SuppressWarnings("unchecked")
	@Test
	public void testNullRootWithMapLattice() {
		// MapLattice.zero() -> Maps.empty()
		MapLattice<Keyword, ACell> ml = MapLattice.create(LWWLattice.INSTANCE);

		ACell result = LatticeComponent.assocIn(null, CVMLong.create(7), ml, KEY_A);

		assertNotNull(result);
		assertTrue(result instanceof AHashMap, "Root should be AHashMap, got " + result.getClass().getSimpleName());
		AHashMap<Keyword, ACell> map = (AHashMap<Keyword, ACell>) result;
		assertEquals(CVMLong.create(7), map.get(KEY_A));
	}

	/**
	 * The engine knows only the lattice of the base. An absent intermediate below it has
	 * no declared type here, so a deep write through it fails rather than guessing;
	 * the component owning each level writes through its entry view, and the same write
	 * then creates every container with its correct type.
	 */
	@SuppressWarnings("unchecked")
	@Test
	public void testDeepPathWithMissingIntermediate() {
		// KeyedLattice(:a -> KeyedLattice(:b -> LWW))
		KeyedLattice inner = KeyedLattice.create("b", LWWLattice.INSTANCE);
		KeyedLattice outer = KeyedLattice.create("a", inner);

		assertThrows(IllegalStateException.class,
			() -> LatticeComponent.assocIn(null, CVMLong.create(99), outer, KEY_A, KEY_B));

		Root<Index<Keyword, ACell>> root = Cursors.root((Index<Keyword, ACell>) null);
		new IndexComponent<Keyword,ACell>(new IndexComponent<Keyword,ACell>(root).<Index<Keyword,ACell>>entry(KEY_A))
			.entry(KEY_B).set(CVMLong.create(99));

		Index<Keyword, ACell> outerIdx = root.get();
		assertNotNull(outerIdx);
		ACell innerVal = outerIdx.get(KEY_A);
		assertTrue(innerVal instanceof Index, ()->"Inner should be Index, got " + Utils.getClassName(innerVal));
		Index<Keyword, ACell> innerIdx = (Index<Keyword, ACell>) innerVal;
		assertEquals(CVMLong.create(99), innerIdx.get(KEY_B));
	}

	/** A navigable JSON lattice does not specify missing container types. */
	@Test
	public void testJSONRequiresExplicitContainers() {
		assertThrows(IllegalStateException.class,
			() -> LatticeComponent.assocIn(null, CVMLong.create(3), JSONLattice.INSTANCE,
				Strings.create("a"), Strings.create("b")));
	}

	@Test
	public void testNullLatticeAndNullDataThrows() {
		// No lattice + null root -> should throw
		assertThrows(IllegalStateException.class, () -> {
			LatticeComponent.assocIn(null, CVMLong.create(1), null, KEY_A);
		});
	}

	@SuppressWarnings("unchecked")
	@Test
	public void testNullLatticeWithNonNullDataSucceeds() {
		// Existing non-null structure -> no lattice needed
		Index<Keyword, ACell> existing = Index.<Keyword, ACell>none().assoc(KEY_A, CVMLong.create(1));

		ACell result = LatticeComponent.assocIn(existing, CVMLong.create(2), null, KEY_A);

		assertTrue(result instanceof Index);
		assertEquals(CVMLong.create(2), ((Index<Keyword, ACell>) result).get(KEY_A));
	}

	@SuppressWarnings("unchecked")
	@Test
	public void testExistingDataNotChangedByLattice() {
		// Even with a MapLattice, existing Index data stays Index
		Index<Keyword, ACell> existing = Index.<Keyword, ACell>none().assoc(KEY_A, CVMLong.create(1));
		MapLattice<Keyword, ACell> ml = MapLattice.create(LWWLattice.INSTANCE);

		ACell result = LatticeComponent.assocIn(existing, CVMLong.create(2), ml, KEY_A);

		assertTrue(result instanceof Index, "Existing Index should be preserved, not replaced by HashMap");
		assertEquals(CVMLong.create(2), ((Index<Keyword, ACell>) result).get(KEY_A));
	}

	@Test
	public void testLeafLatticeZeroNullThrows() {
		// LWWLattice.zero() returns null -> can't create container through it
		assertThrows(IllegalStateException.class, () -> {
			LatticeComponent.assocIn(null, CVMLong.create(1), LWWLattice.INSTANCE, KEY_A);
		});
	}

	@Test
	public void testMissingIntermediateWithNullDataThrows() {
		// The base is created from the lattice, but :a's lattice is not known to the engine
		KeyedLattice kl = KeyedLattice.create("a", LWWLattice.INSTANCE);

		assertThrows(IllegalStateException.class, () -> {
			LatticeComponent.assocIn(null, CVMLong.create(1), kl, KEY_A, KEY_B);
		});
	}

	@Test
	public void testEmptyPathReturnsValue() {
		// Zero-length path just returns the value
		ACell result = LatticeComponent.assocIn(CVMLong.create(1), CVMLong.create(2), null);
		assertEquals(CVMLong.create(2), result);
		assertEquals(CVMLong.TWO,PathCursor.assocExisting(null,CVMLong.TWO));
	}

	/** A container refuses a key it cannot hold; nothing is written in its place. */
	@Test
	public void testContainerThatCannotHoldItsKeyRefusesTheWrite() {
		AString list = Strings.create("list");
		ACell data = Maps.of(list, Vectors.of(1, 2));

		assertEquals(Maps.of(list, Vectors.of(1, 9)),
			PathCursor.assocExisting(data, CVMLong.create(9), list, CVMLong.ONE));
		PathWriteException named = assertThrows(PathWriteException.class,
			() -> PathCursor.assocExisting(data, CVMLong.ONE, list, Strings.create("x")));
		assertEquals(1, named.getIndex());
		assertEquals(Strings.create("x"), named.getKey());
		assertEquals(1, assertThrows(PathWriteException.class,
			() -> PathCursor.assocExisting(data, CVMLong.ONE, list, CVMLong.create(2))).getIndex());
		assertEquals(0, assertThrows(PathWriteException.class,
			() -> PathCursor.assocExisting(Index.none(), CVMLong.ONE, CVMLong.ONE)).getIndex());
	}

	/** A path cursor whose container cannot hold its key leaves the value as it was. */
	@Test
	public void testPathCursorKeepsAContainerThatRefusesItsKey() {
		AString list = Strings.create("list");
		ACell original = Maps.of(list, Vectors.of(1, 2));
		Root<ACell> root = Cursors.root(original);

		assertThrows(PathWriteException.class,
			() -> root.path(list, Strings.create("x")).set(CVMLong.ONE));
		assertSame(original, root.get());
	}

	@SuppressWarnings("unchecked")
	@Test
	public void testIndexLatticeCreatesIndex() {
		IndexLattice<Keyword, ACell> il = IndexLattice.create(LWWLattice.INSTANCE);

		ACell result = LatticeComponent.assocIn(null, CVMLong.create(5), il, KEY_A);

		assertTrue(result instanceof Index);
		assertEquals(CVMLong.create(5), ((Index<Keyword, ACell>) result).get(KEY_A));
	}
}
