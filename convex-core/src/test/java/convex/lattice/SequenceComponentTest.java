package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AList;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Lists;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.VectorArray;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.MissingValueException;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;

class SequenceComponentTest {
	private static final AString TASKS=Strings.intern("tasks");
	private static final AString TODO=Strings.intern("todo");
	private static final AString DONE=Strings.intern("done");

	private static final class Task extends ALatticeComponent<AString> {
		Task(AForkableCursor<AString> cursor) { super(cursor); }
		void complete() { cursor().set(DONE); }
	}

	private static final class Project extends MapComponent<AString,ACell> {
		Project(AForkableCursor<AHashMap<AString,ACell>> cursor) { super(cursor); }

		VectorComponent<AString,Task> tasks() {
			return new VectorComponent<>(entry(TASKS),Task::new);
		}
	}

	@Test void embeddedCollectionGrowsOnlyOnAnExplicitEdit() {
		var project=new Project(new Root<>());
		var tasks=project.tasks();
		var first=tasks.get(0);
		assertFalse(first.exists());
		assertThrows(MissingValueException.class,first::value);
		assertThrows(PathWriteException.class,first::complete);
		assertTrue(tasks.isEmpty());
		tasks.clear();
		assertNull(project.get());

		project.put(TODO,DONE);
		assertEquals(0,tasks.append(null));
		assertTrue(first.exists());
		assertNull(first.value());
		first.complete();
		assertEquals(DONE,project.tasks().get(0).value());
		assertEquals(DONE,project.get(TODO));
		assertThrows(PathWriteException.class,() -> tasks.get(1).complete());
		assertEquals(1,tasks.size());
	}

	private static final class Tasks extends AVectorComponent<AString,Task>
			implements TransactionalComponent<AVector<AString>,Tasks> {
		Tasks(AForkableCursor<AVector<AString>> cursor) { super(cursor); }
		@Override public Task get(long index) { return new Task(entry(index)); }
		@Override public Tasks rebind(AForkableCursor<AVector<AString>> cursor) { return new Tasks(cursor); }
		long addTask() { return append(TODO); }
		void completeAll() { execute(draft -> draft.forEach(Task::complete)); }
	}

	@Test void domainSubclassControlsStructuralEdits() {
		var tasks=new Tasks(new Root<>());
		assertEquals(0,tasks.addTask());
		assertEquals(1,tasks.addTask());
		tasks.completeAll();
		assertEquals(Vectors.of(DONE,DONE),tasks.value());
	}

	@Test void appendReturnsThePositionWonOnRetry() {
		var root=new Root<AVector<AString>>(Vectors.empty()) {
			@Override protected boolean install(AVector<AString> held,AVector<AString> next) {
				if (held.isEmpty()) set(held.append(DONE));
				return super.install(held,next);
			}
		};
		var tasks=new Tasks(root);
		assertEquals(1,tasks.addTask());
		assertEquals(Vectors.of(DONE,TODO),tasks.value());
	}

	@Test void removalRespectsTheOffsetOfASlicedArray() {
		var slice=VectorArray.<AString>of(TASKS,TODO,DONE,TODO).slice(1,4);
		var tasks=new VectorComponent<>(Root.create(slice),Task::new);
		assertEquals(DONE,tasks.remove(1));
		assertEquals(Vectors.of(TODO,TODO),tasks.value());
	}

	private static final class Assignment extends AVectorComponent<ACell,ALatticeComponent<?>> {
		Assignment(AForkableCursor<AVector<ACell>> cursor) { super(cursor); }
		Task task() { return new Task(entry(0)); }
		SetComponent<AString> owners() { return new SetComponent<>(entry(1)); }
		@Override public ALatticeComponent<?> get(long index) {
			if (index==0) return task();
			if (index==1) return owners();
			throw new IndexOutOfBoundsException(index);
		}
	}

	@Test void mixedChildrenShareTheSameVector() {
		var assignment=new Assignment(Root.create(Vectors.of(TODO,Sets.empty())));
		assignment.owners().add(TASKS);
		assignment.task().complete();
		assertEquals(DONE,assignment.get(0).value());
		assertEquals(Sets.of(TASKS),assignment.get(1).value());
	}

	@Test void rebindsChildrenOnDraftForkAndSnapshot() {
		var tasks=new VectorComponent<>(Root.create(Vectors.<AString>of(TODO,TODO)),Task::new);
		var snapshot=tasks.snapshot();
		var fork=tasks.fork();
		var changes=new ArrayList<AVector<AString>>();
		try (var watch=tasks.watch((before,after) -> changes.add(after.value()))) {
			assertThrows(IllegalStateException.class,() -> tasks.execute(draft -> {
				draft.get(0).complete();
				throw new IllegalStateException();
			}));
			fork.execute(draft -> {
				draft.get(0).complete();
				draft.get(1).complete();
			});
			fork.get(0).sync();
			assertTrue(changes.isEmpty());
			assertEquals(TODO,tasks.getValue(0));
			fork.sync();
			assertEquals(java.util.List.of(Vectors.of(DONE,DONE)),changes);
		}
		assertEquals(TODO,snapshot.get(0).value());
		assertThrows(ReadOnlyCursorException.class,snapshot.get(0)::complete);
		assertThrows(ReadOnlyCursorException.class,() -> snapshot.append(DONE));
	}

	@Test void iterationBindsLiveChildrenOnDemandOverTheInitialRange() {
		var calls=new AtomicInteger();
		var tasks=new ListComponent<>(Root.create(Lists.<AString>of(TODO,DONE)),cursor -> {
			calls.incrementAndGet();
			return new Task(cursor);
		});
		var it=tasks.iterator();
		assertEquals(0,calls.get());
		Task first=it.next();
		assertEquals(1,calls.get());
		var snapshot=tasks.snapshot();
		tasks.prepend(DONE);
		assertEquals(DONE,first.value());
		assertEquals(TODO,it.next().value());
		assertFalse(it.hasNext());
		assertThrows(NoSuchElementException.class,it::next);
		assertEquals(TODO,snapshot.iterator().next().value());
	}

	@Test void listEditsKeepListOrderAndRepresentation() {
		var tasks=new ListComponent<>(new Root<AList<AString>>(),Task::new);
		tasks.prepend(TODO);
		tasks.insert(1,DONE);
		tasks.insert(1,null);
		tasks.insert(0,DONE);
		assertEquals(Lists.of(DONE,TODO,null,DONE),tasks.value());
		assertNull(tasks.remove(2));
		assertEquals(DONE,tasks.remove(0));
		assertEquals(DONE,tasks.remove(1));
		var fork=tasks.fork();
		fork.execute(draft -> draft.get(0).complete());
		assertEquals(TODO,tasks.getValue(0));
		fork.sync();
		assertEquals(DONE,tasks.setValue(0,null));
		assertTrue(tasks.get(0).exists());
		tasks.clear();
		assertEquals(Lists.empty(),tasks.value());
	}

	@Test void watchFollowsAPositionThroughStructuralEdits() {
		var tasks=new VectorComponent<>(Root.create(Vectors.<AString>of(TODO,DONE)),Task::new);
		var seen=new ArrayList<AString>();
		var second=tasks.get(1);
		try (var watch=second.watch((before,after) -> seen.add(after.exists()?after.value():null))) {
			tasks.insert(0,DONE);
			assertEquals(TODO,second.value());
			assertEquals(TODO,tasks.setValue(1,DONE));
			assertEquals(DONE,tasks.remove(0));
			tasks.remove(1);
			assertFalse(second.exists());
			assertThrows(PathWriteException.class,second::complete);
			tasks.insert(1,TODO);
			assertEquals(TODO,second.value());
		}
		assertEquals(java.util.Arrays.asList(TODO,DONE,null,TODO),seen);
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void wrongContainerAndOutOfRangeEditsCannotCorruptStorage(boolean vector) {
		var root=new Root<ACell>();
		ASequenceComponent<AString,?,Task> tasks=vector
			?new VectorComponent<>(root.path(),Task::new)
			:new ListComponent<>(root.path(),Task::new);
		var child=tasks.get(0);
		assertThrows(IndexOutOfBoundsException.class,() -> tasks.get(-1));
		assertThrows(IndexOutOfBoundsException.class,() -> tasks.insert(1,TODO));
		assertThrows(IndexOutOfBoundsException.class,() -> tasks.remove(0));
		assertThrows(PathWriteException.class,() -> tasks.setValue(0,null));
		assertNull(root.get());
		tasks.insert(0,TODO);
		assertEquals(TODO,child.value());
		for (ACell other:new ACell[]{vector?Lists.of(TODO):Vectors.of(TODO),Maps.of(CVMLong.ZERO,TODO),TODO}) {
			root.set(other);
			assertFalse(child.exists());
			assertThrows(PathWriteException.class,child::complete);
			assertThrows(IllegalStateException.class,tasks::size);
			assertThrows(IllegalStateException.class,tasks::clear);
			assertThrows(IllegalStateException.class,() -> tasks.insert(0,DONE));
			assertSame(other,root.get());
		}
	}
}
