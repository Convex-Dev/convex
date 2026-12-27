package convex.lattice;

import static convex.test.HeldCells.assertHeldSoftly;
import static convex.test.HeldCells.strongCells;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AString;
import convex.core.data.Blobs;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.store.AStore;
import convex.core.store.MemoryStore;
import convex.core.store.NullStore;
import convex.etch.EtchStore;
import convex.lattice.cursor.MissingValueException;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.generic.SetLattice;
import convex.test.Samples;

/** Host persistence contracts for absent, discarding, volatile and durable stores. */
public class HostStoresTest {
	@Test
	public void testStorelessHostNeedsNoPersistenceResources() throws Exception {
		var host=LatticeHost.create();
		assertNull(host.store());
		assertTrue(host.cursor().get().isEmpty());
		var value=host.cursor().get().assoc(Keyword.intern("items"),Sets.of(1));
		host.cursor().set(value);
		assertSame(value,host.sync());
		assertSame(value,host.persist());
		assertSame(value,host.persist(value));
		assertNull(host.persist((ACell)null));
		host.flush();
		assertSame(value,host.cursor().get());
		assertNull(LatticeHost.create(null).store());
		assertTrue(LatticeHost.open(null).cursor().get().isEmpty());
		assertSame(value,LatticeHost.open(value,null).cursor().get());
		assertNull(LatticeHost.create((ACell)null,null).sync());
	}

	@Test
	public void testStorelessHostStillRunsPublicationPolicy() throws Exception {
		var host=LatticeHost.create(CVMLong.ONE,null);
		var published=new AtomicReference<CVMLong>();
		host.attachPublisher(value -> {
			published.set(value);
			return value;
		});
		assertSame(CVMLong.ONE,host.sync());
		assertSame(CVMLong.ONE,published.get());
	}


	private static final class FlushStore extends MemoryStore {
		private boolean flushed;

		@Override
		public void flush() {
			flushed=true;
		}
	}

	@Test
	public void testLocalStorePersistenceSwitchesTheRootToStoredCells() throws Exception {
		// This contract only adds cells: it does not need a private root or file.
		EtchStore store=Samples.TEST_STORE;
		LatticeHost<ASet<ACell>> root=LatticeHost.create(SetLattice.create().zero(),store);
		ABlob blob=Blobs.createRandom(new Random(1234),5000);
		root.cursor().updateAndGet(values->values.include(blob));
		ASet<ACell> before=root.cursor().get();
		assertFalse(strongCells(before).isEmpty(),"A fresh write is held in memory");

		ASet<ACell> persisted=root.persist();

		assertSame(persisted,root.cursor().get(),"The root holds the stored cells");
		assertEquals(before,persisted);
		assertHeldSoftly(store,root.cursor().get());
		assertSame(store,root.store());
	}

	/** One restore rule: open adopts, create refuses a retained root, replace discards it explicitly. */
	@Test
	public void testCreateRefusesAStoreThatHoldsARoot() throws Exception {
		try (MemoryStore store=new MemoryStore()) {
			LatticeHost<ASet<ACell>> first=LatticeHost.create(SetLattice.create().zero(),store);
			first.cursor().updateAndGet(values->values.include(CVMLong.ONE));
			first.sync();
			assertEquals(Sets.of(1),store.getRootData(),"the first host wrote its root on sync");
			assertThrows(IllegalStateException.class,
				() -> LatticeHost.create(SetLattice.create().zero(),store),
				"a host is never created over a retained root");
			assertThrows(IllegalStateException.class,() -> LatticeHost.create(store));
			assertEquals(Sets.of(1),LatticeHost.open(SetLattice.create().zero(),store).cursor().get(),
				"open adopts the retained root, from a memory store too");
		}
	}

	@Test
	public void testReplaceDiscardsTheRetainedRootAtOnce() throws Exception {
		try (MemoryStore store=new MemoryStore()) {
			LatticeHost<ASet<ACell>> first=LatticeHost.create(SetLattice.create().zero(),store);
			first.cursor().updateAndGet(values->values.include(CVMLong.ONE));
			first.sync();
			LatticeHost<ASet<CVMLong>> fresh=LatticeHost.replace(Sets.of(CVMLong.TWO),store);
			assertEquals(Sets.of(2),store.getRootData(),"replace writes the new root immediately");
			assertEquals(Sets.of(2),fresh.cursor().get());
			assertEquals(Sets.of(2),LatticeHost.open(SetLattice.create().zero(),store).cursor().get());
			assertThrows(NullPointerException.class,() -> LatticeHost.replace(null,store));
		}
	}

	@Test
	public void testFlushDelegatesToStore() throws Exception {
		try (FlushStore store=new FlushStore()) {
			LatticeHost<ASet<ACell>> root=LatticeHost.create(SetLattice.create().zero(),store);

			root.flush();

			assertTrue(store.flushed);
		}
	}

	@Test
	public void testLocalSyncSelectsStoredRoot() throws Exception {
		try (MemoryStore store=new MemoryStore()) {
			LatticeHost<ASet<ACell>> root=LatticeHost.create(SetLattice.create().zero(),store);
			ABlob blob=Blobs.createRandom(new Random(5678),5000);
			root.cursor().updateAndGet(values->values.include(blob));

			assertNull(store.getRootData(),"Writing to the host cursor must not publish");
			root.sync();

			assertEquals(root.cursor().get(),store.getRootData());
		}
	}

	@Test
	public void testApplicationPublishesWorkingStateBeforeHostPersistence() throws Exception {
		try (MemoryStore store=new MemoryStore()) {
			LatticeHost<ASet<ACell>> root=LatticeHost.create(SetLattice.create().zero(),store);
			var application=new LatticeComponent<>(SetLattice.<ACell>create(),root.cursor().fork());
			ABlob blob=Blobs.createRandom(new Random(9012),5000);

			assertTrue(application.getLattice() instanceof SetLattice);
			application.cursor().updateAndGet(values->values.include(blob));
			assertTrue(root.cursor().get().isEmpty());
			application.sync();
			assertEquals(application.cursor().get(),root.cursor().get());
			assertNull(store.getRootData());
			root.sync();

			assertEquals(application.cursor().get(),store.getRootData());
		}
	}

	private enum StoreType {
		MEMORY, ETCH;

		AStore open() throws IOException {
			return this==MEMORY?new MemoryStore():EtchStore.createTemp("host-store");
		}
	}

	@ParameterizedTest
	@EnumSource(StoreType.class)
	void retainedComponentFollowsStoreCommitsOnly(StoreType type) throws Exception {
		try (var store=type.open()) {
			var host=LatticeHost.<AHashMap<AString,ACell>>create(Maps.empty(),store);
			var retained=host.retained();
			assertFalse(retained.exists());
			assertThrows(MissingValueException.class,retained::value);
			assertThrows(ReadOnlyCursorException.class,() -> retained.cursor().set(Maps.empty()));
			var name=Strings.create("name");
			var draft=new MapComponent<>(host.cursor().fork());
			var roots=new ArrayList<ACell>();
			var names=new ArrayList<ACell>();
			try (var all=retained.watch((before,after) -> roots.add(after.value()));
					var child=host.retained().resolve(name).watch((before,after) -> names.add(after.value()))) {
				draft.put(name,CVMLong.ONE);
				draft.sync();
				host.persist();
				host.flush();
				assertFalse(retained.exists());
				assertTrue(roots.isEmpty());
				host.sync();
				var first=retained.snapshot();
				assertEquals(host.value(),first.value());
				host.cursor().set(Maps.of(name,1));
				host.checkpoint();
				assertEquals(1,roots.size(),"Equal retention and flush are silent");
				host.cursor().update(m -> m.assoc(Strings.create("other"),CVMLong.TWO));
				host.checkpoint();
				assertEquals(2,roots.size());
				assertEquals(List.of(CVMLong.ONE),names);
				assertEquals(Maps.of(name,1),first.value());
				assertEquals(store.getRootData(),retained.value());
			}
			host.cursor().set(Maps.empty());
			host.sync();
			assertEquals(2,roots.size());
			assertTrue(retained.value().isEmpty());
		}
	}

	@ParameterizedTest
	@EnumSource(StoreType.class)
	void retainedNilIsPresentEvenOnReopen(StoreType type) throws Exception {
		try (var store=type.open()) {
			var host=LatticeHost.create((ACell)null,store);
			var events=new ArrayList<Boolean>();
			try (var watch=host.retained().watch((before,after) -> {
				events.add(before.exists());
				events.add(after.exists());
			})) {
				host.sync();
				host.sync();
			}
			assertEquals(List.of(false,true),events);
			var reopened=LatticeHost.open(CVMLong.ONE,store);
			assertTrue(reopened.retained().exists());
			assertNull(reopened.retained().value());
		}
	}

	@Test void noRetainedValueWithoutRetention() throws Exception {
		for (AStore store:new AStore[]{null,NullStore.INSTANCE}) {
			var host=LatticeHost.create(CVMLong.ONE,store);
			var events=new ArrayList<CVMLong>();
			try (var watch=host.retained().watch((before,after) -> events.add(after.value()))) {
				host.checkpoint();
				assertTrue(events.isEmpty());
				assertFalse(host.retained().exists());
			}
		}
	}

	@ParameterizedTest
	@EnumSource(StoreType.class)
	void openReplacePersistAndSyncHaveDistinctEffects(StoreType type) throws Exception {
		try (var store=type.open()) {
			var initial=Sets.<ACell>of(CVMLong.ONE);
			var retained=Sets.<ACell>of(CVMLong.TWO);
			assertEquals(initial,LatticeHost.open(initial,store).cursor().get());
			assertNull(store.getRootData(),"Opening an empty store does not write a root");
			store.setRootData(retained);
			var restored=LatticeHost.open(initial,store);
			assertSame(store,restored.store());
			assertEquals(retained,restored.cursor().get(),"Open restores instead of using the fallback");

			assertThrows(IllegalStateException.class,() -> LatticeHost.create(initial,store),
				"Create refuses a store that already holds a root");
			var fresh=LatticeHost.replace(initial,store);
			assertEquals(initial,fresh.retained().value());
			assertEquals(initial,fresh.cursor().get());
			assertEquals(initial,store.getRootData(),"Replace writes the new root at once");
			var blob=Blobs.createRandom(new Random(7310),5000);
			var updated=initial.include(blob);
			fresh.cursor().set(updated);
			var persisted=fresh.persist();
			assertEquals(updated,persisted);
			assertSame(persisted,fresh.cursor().get(),"Persist switches the root to the stored cells");
			var branch=blob.getRef(0);
			assertEquals(branch.getValue(),store.refForHash(branch.getHash()).getValue());
			assertEquals(initial,store.getRootData(),"Persist stores cells without selecting the root");
			assertEquals(updated,fresh.sync());
			assertEquals(updated,store.getRootData());
			fresh.flush();
			assertEquals(updated,LatticeHost.open(initial,store).cursor().get());

			fresh.cursor().set(null);
			assertNull(fresh.sync());
			assertNull(store.getRootData(),"An explicit null root clears the retained value");
		}
	}

	@Test
	void etchReopensThePublishedTree() throws Exception {
		File file;
		var value=Blobs.createRandom(new Random(7311),5000);
		// Temporary stores allow deferred deletion on Windows when using the MBB backend.
		try (var store=EtchStore.createTemp("host-reopen")) {
			file=store.getFile();
			var host=LatticeHost.create(value,store);
			host.sync();
			host.flush();
		}
		try (var store=EtchStore.create(file)) {
			var restored=LatticeHost.open((ABlob)null,store);
			assertEquals(value,restored.retained().value());
			assertEquals(value,restored.cursor().get(),"All branches remain readable after reopening");
		}
	}

	@Test
	void explicitNullStoreDiscardsPublications() throws Exception {
		var store=NullStore.INSTANCE;
		var value=Blobs.createRandom(new Random(7312),5000);
		var host=LatticeHost.create(value,store);
		assertSame(store,host.store(),"An explicit NullStore is distinct from having no store");
		assertSame(value,host.persist());
		assertSame(value,host.sync());
		host.flush();
		assertSame(value,host.cursor().get());
		assertNull(store.getRootData());
		assertNull(store.refForHash(value.getHash()));
		assertNull(LatticeHost.open((ABlob)null,store).cursor().get());
	}

}
