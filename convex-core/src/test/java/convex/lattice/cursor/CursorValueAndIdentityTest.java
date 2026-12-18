package convex.lattice.cursor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Blobs;
import convex.core.data.Keyword;
import convex.core.data.Maps;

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
			new Storage("default view",false,value -> DefaultCursor.create(Root.create(value),blob(99))));
	}

	// ===== Ways of writing a value =====

	private record Writer(String name,boolean replaceEqual,BiConsumer<AForkableCursor<ABlob>,ABlob> write) {
		@Override public String toString() { return name; }
	}

	static Stream<Writer> writers() {
		return Stream.of(
			new Writer("set",false,(cursor,value) -> cursor.set(value)),
			new Writer("getAndSet",false,(cursor,value) -> cursor.getAndSet(value)),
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
