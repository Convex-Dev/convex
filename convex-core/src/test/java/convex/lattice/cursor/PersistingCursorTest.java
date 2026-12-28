package convex.lattice.cursor;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.ASet;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.RefDirect;
import convex.core.data.RefSoft;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.exceptions.StoreException;
import convex.core.store.MemoryStore;
import convex.core.store.Persister;
import convex.test.Persisters;
import convex.test.Samples;

public class PersistingCursorTest {

	/** Persists into a store, counting the values it is given */
	private static final class Counting implements Persister {
		final Persister store;
		final AtomicInteger calls=new AtomicInteger();
		Counting(Persister store) { this.store=store; }
		@Override public <T extends ACell> T persist(T value) throws IOException {
			calls.incrementAndGet();
			return store.persist(value);
		}
	}

	private static ABlob blob(long seed) {
		return Blobs.createRandom(new Random(seed),1000);
	}

	/** An equal copy in new cells, so a test can tell which value is held */
	private static final Persister COPYING=Persisters.replacing((ABlob value) -> Blob.wrap(value.getBytes()));

	@Test void eachChangedWriteIsPersistedAndTheSourceHoldsTheStoredValue() {
		var store=new MemoryStore();
		var root=new Root<ASet<ACell>>(Sets.empty());
		var view=PersistingCursor.create(root,store);
		var value=blob(1);
		var returned=view.updateAndGet(set -> set.include(value));
		assertNotNull(store.refForHash(value.getHash()));
		assertSame(returned,root.get());

		var copies=new Root<ABlob>();
		var copying=PersistingCursor.create(copies,COPYING);
		var written=blob(2);
		copying.set(written);
		assertEquals(written,copies.get());
		assertNotSame(written,copies.get(),"The source holds what the persister returned");
		assertSame(copies.get(),copying.get());
	}

	@Test void aWriteThatChangesNothingPersistsNothing() {
		var persister=new Counting(new MemoryStore());
		var value=blob(3);
		var root=new Root<ABlob>(value);
		var view=PersistingCursor.create(root,persister);
		view.set(value);
		view.updateAndGet(current -> current);
		assertEquals(0,persister.calls.get());
		assertSame(value,root.get());
	}

	@Test void clearingWritesNullWithoutPersisting() {
		var persister=new Counting(new MemoryStore());
		var root=new Root<ABlob>(blob(4));
		var view=PersistingCursor.create(root,persister);
		view.set(null);
		assertNull(root.get());
		assertEquals(0,persister.calls.get());
	}

	@Test void beneathAForkItPersistsOnlyOnCommitAndTheForkHoldsTheStoredCells() {
		var persister=new Counting(COPYING);
		var root=new Root<ABlob>(blob(5));
		var fork=PersistingCursor.create(root,persister).fork();
		var edit=blob(6);
		fork.set(edit);
		assertEquals(0,persister.calls.get(),"Edits in the fork are not persisted");
		assertNotEquals(edit,root.get());

		fork.reconcile((base,own,other) -> own);
		assertEquals(1,persister.calls.get());
		assertEquals(edit,root.get());
		assertNotSame(edit,root.get());
		assertSame(root.get(),fork.get(),"The fork adopts the stored cells");
	}

	@Test void anEditLandingDuringThePersistIsPersistedToo() {
		var store=new MemoryStore();
		var root=new Root<ASet<ACell>>(Sets.empty());
		var a=blob(7);
		var b=blob(8);
		var edited=new AtomicBoolean();
		var view=PersistingCursor.create(root,Persisters.after(value -> {
			if (edited.compareAndSet(false,true)) root.updateAndGet(set -> set.include(b));
		},store));
		view.updateAndGet(set -> set.include(a));
		assertEquals(Sets.of(a,b),root.get());
		assertNotNull(store.refForHash(a.getHash()));
		assertNotNull(store.refForHash(b.getHash()),"The write retried on the edited value");
	}

	@Test void aFailedPersistFailsTheWriteAndChangesNothing() {
		var failure=new IOException("store failed");
		var held=blob(9);
		var root=new Root<ABlob>(held);
		var view=PersistingCursor.create(root,Persisters.failing(failure));
		var thrown=assertThrows(StoreException.class,() -> view.set(blob(10)));
		assertSame(failure,thrown.getCause());
		assertSame(held,root.get());

		var fork=view.fork();
		var edit=blob(11);
		fork.set(edit);
		assertThrows(StoreException.class,() -> fork.reconcile((base,own,other) -> own));
		assertSame(held,root.get(),"A failed commit publishes nothing");
		assertEquals(edit,fork.get(),"The fork keeps its edit for a later commit");
	}

	@Test void withAnEtchStoreTheSourceRefersToStoredCellsSoftly() {
		var root=new Root<ASet<ACell>>(Sets.empty());
		var direct=Sets.<ACell>of(blob(12));
		assertInstanceOf(RefDirect.class,direct.getRef(0));
		PersistingCursor.create(root,Samples.TEST_STORE).set(direct);
		assertEquals(direct,root.get());
		assertInstanceOf(RefSoft.class,root.get().getRef(0));
	}

	@Test void beneathASigningViewItPersistsTheEnvelope() {
		var store=new MemoryStore();
		var key=AKeyPair.createSeeded(7531);
		var root=new Root<SignedData<ASet<ACell>>>();
		var signed=SignedCursor.create(PersistingCursor.create(root,store),key);
		var value=blob(13);
		signed.set(Sets.of(value));
		assertTrue(root.get().checkSignature());
		assertNotNull(store.refForHash(root.get().getHash()));
		assertNotNull(store.refForHash(value.getHash()));
	}
}
