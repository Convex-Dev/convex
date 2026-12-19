package convex.lattice.cursor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.Random;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.cvm.AccountStatus;
import convex.core.cvm.Keywords;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.Cells;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.lattice.JSONValueComponent;
import convex.test.Persisters;

/** Reference matching on storage, and value matching at a view or during reconciliation. */
public class CursorValueAndIdentityTest {

	private static final Keyword KEY=Keyword.intern("key");
	private static final Keyword OTHER=Keyword.intern("other");

	/** Equal for equal seeds, and a new object on every call. */
	private static ABlob blob(long seed) {
		return Blobs.createRandom(new Random(seed),1000);
	}

	// ===== Kinds of storage =====

	private record Storage(String name,boolean byIdentity,Function<ABlob,AForkableCursor<ABlob>> holding) {
		@Override public String toString() { return name; }
	}

	private static AForkableCursor<ABlob> pathOver(Function<Root<AHashMap<Keyword,ACell>>,AForkableCursor<AHashMap<Keyword,ACell>>> source,ABlob value) {
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.of(KEY,value));
		return source.apply(root).path(KEY);
	}

	static Stream<Storage> storage() {
		return Stream.of(
			new Storage("root",true,Root::create),
			new Storage("fork",true,value -> Root.create(value).fork()),
			new Storage("path",true,value -> pathOver(root -> root,value)),
			new Storage("path over a fork",true,value -> pathOver(Root::fork,value)),
			new Storage("path across a boundary",true,value -> pathOver(BoundaryCursor::over,value)),
			new Storage("path through a default view",false,value -> pathOver(root -> DefaultCursor.create(root,Maps.empty()),value)),
			new Storage("default view",false,value -> DefaultCursor.create(Root.create(value),blob(99))));
	}

	// ===== Ways of writing a value =====

	private record Writer(String name,boolean replaceEqual,BiConsumer<AForkableCursor<ABlob>,ABlob> write) {
		@Override public String toString() { return name; }
	}

	static Stream<Writer> writers() {
		return Stream.of(
			new Writer("set",true,(cursor,value) -> cursor.set(value)),
			new Writer("getAndSet",true,(cursor,value) -> cursor.getAndSet(value)),
			new Writer("getAndUpdate",true,(cursor,value) -> cursor.getAndUpdate(current -> value)),
			new Writer("updateAndGet",true,(cursor,value) -> cursor.updateAndGet(current -> value)),
			new Writer("getAndAccumulate",true,(cursor,value) -> cursor.getAndAccumulate(value,(current,x) -> x)),
			new Writer("accumulateAndGet",true,(cursor,value) -> cursor.accumulateAndGet(value,(current,x) -> x)),
			new Writer("compareAndSet",true,(cursor,value) -> assertTrue(cursor.compareAndSet(cursor.get(),value))),
			new Writer("transaction",false,(cursor,value) -> Transactions.execute(cursor,draft -> draft.set(value))),
			new Writer("exclusive transaction",false,(cursor,value) -> Transactions.executeExclusively(cursor,draft -> draft.set(value))));
	}

	static Stream<Arguments> storageAndWriters() {
		return storage().flatMap(storage -> writers().map(writer -> Arguments.of(storage,writer)));
	}

	// ===== Matching an expected value =====

	@ParameterizedTest(name="{0}")
	@MethodSource("storage")
	void onlyAValueViewMatchesAnEqualCopy(Storage storage) {
		ABlob held=blob(1);
		ABlob expected=blob(1);
		ABlob next=blob(2);
		var cursor=storage.holding.apply(held);
		assertNotSame(held,expected,"The test needs two objects with one value");

		if (storage.byIdentity) {
			assertFalse(cursor.compareAndSet(expected,next));
			assertSame(held,cursor.get());
			assertTrue(cursor.compareAndSet(held,next));
		} else {
			assertTrue(cursor.compareAndSet(expected,next));
		}
		assertSame(next,cursor.get());
	}

	@ParameterizedTest(name="{0}")
	@MethodSource("storage")
	void compareAndSetRefusesADifferentValue(Storage storage) {
		ABlob held=blob(1);
		var cursor=storage.holding.apply(held);

		assertFalse(cursor.compareAndSet(blob(3),blob(2)));
		assertSame(held,cursor.get());
	}

	// ===== Which object is held =====

	@ParameterizedTest(name="{0}, {1}")
	@MethodSource("storageAndWriters")
	void aChangedWriteHoldsTheObjectWritten(Storage storage,Writer writer) {
		ABlob next=blob(2);
		var cursor=storage.holding.apply(blob(1));

		writer.write.accept(cursor,next);

		assertSame(next,cursor.get());
	}

	@ParameterizedTest(name="{0}, {1}")
	@MethodSource("storageAndWriters")
	void anEqualReplacementFollowsTheOperationAndTheStorage(Storage storage,Writer writer) {
		ABlob held=blob(1);
		var cursor=storage.holding.apply(held);

		var copy=blob(1);
		writer.write.accept(cursor,copy);

		assertSame(storage.byIdentity && writer.replaceEqual ? copy : held,cursor.get());
	}

	// All 16 branches have 16 entries. Replacing an existing value keeps the shape.
	private static Index<Blob,CVMLong> branchingIndex() {
		Index<Blob,CVMLong> index=Index.none();
		for (int i=0;i<256;i++) index=index.assoc(Blob.wrap(new byte[]{(byte)i}),CVMLong.create(i));
		return index;
	}

	@Test void intermediateIndexWritesDoNotHashTheEditedBranch() {
		Transactions.execute(Root.create(branchingIndex()),CursorValueAndIdentityTest::editIndex);

		// A path can name the same entry with a fresh copy of the key.
		var root=Root.create(Index.of(Blob.SINGLE_A,branchingIndex()));
		Transactions.execute(root,draft -> editIndex(draft.path(Blob.wrap(new byte[]{0x41}))));
	}

	private static void editIndex(AForkableCursor<Index<Blob,CVMLong>> draft) {
		var held=draft.get();
		var copy=branchingIndex();
		assertSame(held,draft.getAndSet(copy));
		assertSame(copy,draft.get());
		assertNull(Cells.cachedHash(held));
		assertNull(Cells.cachedHash(copy));

		var first=copy.assoc(Blob.SINGLE_ONE,CVMLong.create(1001));
		draft.set(first);
		assertSame(first,draft.get());
		assertNull(Cells.cachedHash(first));
		assertNull(Cells.cachedHash(first.getRef(0).getValue()));

		var second=first.assoc(Blob.SINGLE_ONE,CVMLong.create(1002));
		assertSame(first,draft.getAndSet(second));
		assertSame(second,draft.get());
		assertNull(Cells.cachedHash(second));
		assertNull(Cells.cachedHash(second.getRef(0).getValue()));
	}

	@Test void anIndexEditInsideAHashMapLeavesBothRootsUnhashed() {
		var index=Index.of(Blob.SINGLE_ONE,CVMLong.ONE);
		AHashMap<CVMLong,ACell> map=Maps.empty();
		for (int i=0;i<256;i++) map=map.assoc(CVMLong.create(i),index);
		var cursor=Root.create(map);
		var edited=index.assoc(Blob.SINGLE_ONE,null);
		var next=map.assoc(CVMLong.ONE,edited);

		cursor.set(next);

		assertSame(next,cursor.get());
		assertNull(Cells.cachedHash(map));
		assertNull(Cells.cachedHash(next));
		assertNull(Cells.cachedHash(edited));
	}

	@Test void aDraftInstallsAnEqualCopyAndCommitKeepsTheDestination() {
		var held=blob(1);
		var copy=blob(1);
		var root=Root.create(held);

		Transactions.execute(root,draft -> {
			assertSame(held,draft.getAndSet(copy));
			assertSame(copy,draft.get());
			assertSame(held,root.get());
		});

		assertSame(held,root.get());
	}

	@Test void aSetterInvalidatesAnEarlierCASButForkSyncAdoptsTheDestination() {
		var held=blob(1);
		var root=Root.create(held);
		var fork=root.fork();
		var copy=blob(1);
		fork.set(copy);
		assertSame(copy,fork.get());
		assertFalse(fork.compareAndSet(held,null));

		assertSame(held,fork.reconcile((base,own,other) -> fail("Destination unchanged")));
		assertSame(held,fork.get());
		assertSame(held,root.get());
	}

	@Test void getAndUpdateReturnsTheObjectFromTheWinningAttempt() {
		var first=blob(1);
		var copy=blob(1);
		AHashMap<Keyword,ACell> initial=Maps.of(KEY,first);
		var root=new Root<>(initial) {
			@Override protected boolean install(AHashMap<Keyword,ACell> held,AHashMap<Keyword,ACell> next) {
				if (held==initial) assertTrue(super.install(held,held.assoc(KEY,copy)));
				return super.install(held,next);
			}
		};
		var path=root.<ABlob>path(KEY);
		var next=blob(2);
		assertSame(copy,path.getAndUpdate(current -> next));
		assertSame(next,path.get());
	}

	@ParameterizedTest
	@ValueSource(longs={1,256,10000})
	void genericRecordFieldsAreReadOnlyRegardlessOfNumberCaching(long amount) {
		var account=AccountStatus.create(0,amount,null);
		var root=Root.create(account);
		var field=root.<CVMLong>path(Keywords.BALANCE);
		var balance=field.get();
		assertEquals(amount,balance.longValue());
		assertThrows(ReadOnlyCursorException.class,() -> field.compareAndSet(balance,CVMLong.TWO));
		assertThrows(ReadOnlyCursorException.class,() -> field.compareAndSet(null,null));
		assertThrows(ReadOnlyCursorException.class,() -> field.getAndSet(balance));
		assertThrows(ReadOnlyCursorException.class,() -> field.updateAndGet(v -> fail("Read-only")));
		var never=Persisters.after(v -> fail("Read-only"),Persisters.UNCHANGED);
		assertThrows(ReadOnlyCursorException.class,() -> field.persist(never));
		assertThrows(ReadOnlyCursorException.class,() -> root.assoc(Keywords.BALANCE,CVMLong.TWO));
		var lazy=LazyCursor.<CVMLong>create(root,Keywords.BALANCE);
		assertEquals(balance,lazy.get());
		assertThrows(ReadOnlyCursorException.class,() -> lazy.compareAndSet(null,null));
		assertThrows(ReadOnlyCursorException.class,() -> lazy.set(CVMLong.TWO));
		assertThrows(ReadOnlyCursorException.class,() -> lazy.persist(never));
		assertSame(account,root.get());

		var typed=ProjectionCursor.create(root,a -> CVMLong.create(a.getBalance()),
			(a,value) -> a.withBalance(value.longValue()));
		assertTrue(typed.compareAndSet(balance,CVMLong.TWO));
		assertEquals(2,root.get().getBalance());
	}

	@Test void aRecordCanBeReplacedAsAWholeButNotEditedThroughAnEnclosingMap() {
		var account=AccountStatus.create(0,256,null);
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.of(KEY,account));
		assertThrows(ReadOnlyCursorException.class,() -> root.path(KEY,Keywords.BALANCE).set(CVMLong.ONE));
		assertThrows(ReadOnlyCursorException.class,() -> root.assocIn(CVMLong.ONE,KEY,Keywords.BALANCE));
		var json=new JSONValueComponent<>(root).resolve(Strings.create("key"),Strings.create("balance"));
		assertThrows(ReadOnlyCursorException.class,() -> json.persist(Persisters.UNCHANGED));
		var next=account.withBalance(42);
		assertTrue(root.path(KEY).compareAndSet(account,next));
		assertSame(next,root.get(KEY));
	}

	@Test void nestedPathCASChecksTheChildAfterASiblingEditAndAnEqualReplacement() {
		var held=blob(1);
		var sibling=blob(2);
		var copy=blob(1);
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.of(KEY,Maps.of(KEY,held),OTHER,blob(3)));
		var leaf=root.path(KEY).<ABlob>path(KEY);
		var read=leaf.get();
		root.path(OTHER).set(sibling);

		assertTrue(leaf.compareAndSet(read,copy));
		assertSame(copy,leaf.get());
		assertFalse(leaf.compareAndSet(read,null));
		assertSame(copy,leaf.getAndUpdate(v -> held));
		assertSame(held,leaf.get());
		assertSame(copy,leaf.updateAndGet(v -> copy));
		assertSame(copy,root.get(KEY,KEY));
		assertSame(sibling,root.get(OTHER));
	}

	@Test void anEditAtOnePathKeepsEveryOtherEntryAsTheObjectItWas() {
		ABlob untouched=blob(1);
		ABlob next=blob(3);
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.of(KEY,blob(2),OTHER,untouched));
		var before=root.get();

		root.path(KEY).set(next);

		assertNotSame(before,root.get(),"A changed value is a new object");
		assertSame(next,root.get().get(KEY));
		assertSame(untouched,root.get().get(OTHER));
	}

	@Test void aTransactionEditingOnePathKeepsEveryOtherEntryAsTheObjectItWas() {
		ABlob untouched=blob(1);
		ABlob next=blob(3);
		Root<AHashMap<Keyword,ACell>> root=Root.create(Maps.of(KEY,blob(2),OTHER,untouched));

		Transactions.execute(root,draft -> draft.path(KEY).set(next));

		assertSame(next,root.get().get(KEY));
		assertSame(untouched,root.get().get(OTHER));
	}
}
