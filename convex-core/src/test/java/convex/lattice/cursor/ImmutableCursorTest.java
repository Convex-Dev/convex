package convex.lattice.cursor;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.test.Persisters;

class ImmutableCursorTest {
	private static final Keyword A=Keyword.intern("a");
	private static final Keyword B=Keyword.intern("b");

	@Test void snapshotPinsPresenceAsWellAsValue() {
		var source=Cursors.<AHashMap<Keyword,ACell>>root(Maps.of(A,null));
		var live=source.readOnly();
		assertFalse(source.isReadOnly());
		assertTrue(live.isReadOnly());
		assertTrue(BoundaryCursor.over(live).path(A).isReadOnly());
		assertFalse(BoundaryCursor.over(source).path(A).isReadOnly());
		var nil=live.<CVMLong>path(A).snapshot();
		var absent=source.<CVMLong>path(B).snapshot();
		source.set(Maps.of(B,CVMLong.ONE));

		assertFalse(live.path(A).exists());
		assertTrue(nil.exists());
		assertNull(nil.getOrDefault(CVMLong.TWO));
		assertNull(nil.get());
		assertTrue(Cursors.immutable(null).exists());
		assertFalse(absent.exists());
		assertSame(CVMLong.TWO,absent.getOrDefault(CVMLong.TWO));
		assertThrows(MissingValueException.class,absent::get);
		assertSame(absent,absent.snapshot());
	}

	@Test void deferredReadIsEvaluatedOnlyWhenRequested() {
		var count=new AtomicInteger();
		var view=ReadOnlyCursor.computed(() -> CVMLong.create(count.incrementAndGet()));
		assertThrows(ReadOnlyCursorException.class,() -> view.set(null));
		assertEquals(0,count.get());
		var frozen=view.snapshot();
		assertEquals(CVMLong.ONE,frozen.get());
		assertEquals(CVMLong.TWO,view.get());
		assertEquals(CVMLong.ONE,frozen.get());
		assertEquals(2,count.get());
	}

	@Test void selectedBranchesUseOneSourceReadAndNoClaim() {
		var reads=new AtomicInteger();
		var root=new Root<AHashMap<Keyword,ACell>>(Maps.of(A,CVMLong.ONE,B,CVMLong.TWO)) {
			@Override protected Claim claim() { throw new AssertionError("Claimed source"); }
			@Override protected Object readValue() {
				reads.incrementAndGet();
				return super.readValue();
			}
		};
		var a=Vectors.of(A);
		var b=Vectors.of(B);
		var frozen=root.paths(a,b).snapshot();
		root.set(Maps.empty());
		assertEquals(CVMLong.ONE,frozen.get(a));
		assertEquals(CVMLong.TWO,frozen.get(b));
		assertEquals(1,reads.get());
	}

	@Test void snapshotsShareCellsButHaveNoDestination() {
		AHashMap<Keyword,ACell> value=Maps.of(A,CVMLong.ONE);
		var frozen=Cursors.immutable(value);
		assertSame(value,frozen.get());
		assertSame(frozen,frozen.snapshot());
		assertSame(frozen,frozen.readOnly());
		assertThrows(ReadOnlyCursorException.class,() -> frozen.set(value));
		assertThrows(ReadOnlyCursorException.class,() -> frozen.update(old -> fail("Ran edit")));
		assertThrows(ReadOnlyCursorException.class,() -> frozen.compareAndSet(value,value));
		assertThrows(ReadOnlyCursorException.class,() -> frozen.persist(Persisters.UNCHANGED));
		assertThrows(ReadOnlyCursorException.class,() -> frozen.path(A).set(CVMLong.TWO));
		assertThrows(ReadOnlyCursorException.class,() -> frozen.reconcile((base,own,other) -> own));
		assertThrows(ReadOnlyCursorException.class,() -> Transactions.executeExclusively(frozen,draft -> fail("Ran draft")));
		var fork=frozen.fork();
		assertFalse(fork.isReadOnly());
		fork.path(A).set(CVMLong.TWO);
		assertThrows(ReadOnlyCursorException.class,() -> fork.reconcile((base,own,other) -> own));
		assertEquals(CVMLong.TWO,fork.get(A));
		assertSame(value,frozen.get());
	}
}
