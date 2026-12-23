package convex.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import convex.core.cpos.Belief;
import convex.core.cpos.Block;
import convex.core.cpos.Order;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.cvm.Symbols;
import convex.core.cvm.transactions.ATransaction;
import convex.core.cvm.transactions.Invoke;
import convex.core.cvm.transactions.Transfer;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.BlobTree;
import convex.core.data.Blobs;
import convex.core.data.Cells;
import convex.core.data.Format;
import convex.core.data.Hash;
import convex.core.data.Lists;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.Refs;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.BadFormatException;
import convex.core.init.InitTest;
import convex.core.util.Utils;
import convex.etch.EtchStore;
import convex.test.Samples;

public class EtchStoreTest {

	private static final Hash BAD_HASH = Samples.BAD_HASH;
	private static EtchStore store = Samples.TEST_STORE;

	@Test
	public void testPersistNewValue() throws IOException {
		assertNull(store.refForHash(BAD_HASH));

		// The store is shared with concurrent tests: use fresh, non-embedded data.
		Blob data = Blob.createRandom(new Random(),Format.MAX_EMBEDDED_LENGTH+1);
		Ref<Blob> goodRef = data.getRef();
		Hash goodHash = goodRef.getHash();
		assertNull(store.refForHash(goodHash));
		assertFalse(data.isEmbedded());

		goodRef.persist(store);

		Ref<Blob> recRef = store.refForHash(goodHash);
		assertNotNull(recRef);
		assertEquals(data, recRef.getValue());
	}
	
	@Test public void testStoreTopRef() throws IOException {
		{ // Quick test with single value
			ACell a=Vectors.of(0,66758585);
			Ref<ACell> r=store.storeTopRef(a.getRef(), Ref.STORED, null);
			Hash h=a.getHash();
			assertEquals(h,r.getHash());
			assertNotNull(store.readStoreRef(h));
		}
		
		// Big test, should ensure collisions and chain cases etc.
		for (int i=0; i<10000; i++) {
			AVector<?> v=Vectors.of(0,i);
			//if (i==1600) {
			//	System.out.println("In interesting case");
			//}
			Ref<ACell> r=store.storeTopRef(v.getRef(), Ref.STORED, null);
			Hash h=r.getHash();
			assertNotNull(store.readStoreRef(h));
		}
		
		for (int i=0; i<10000; i+=100) {
			AVector<?> v=Vectors.of(0,i);
			Hash h=v.getHash();
			//if (i==1600) {
			//	System.out.println("In interesting case");
			//}
			assertNotNull(store.readStoreRef(h),()->{
				return "Failed to get value: "+v+" with hash "+h;
			});
		}
		
		for (int i=0; i<100; i++) {
			Blob b=Blobs.createRandom(32);
			Hash h=Hash.wrap(b);
			assertNull(store.readStoreRef(h));
		}
	}
	
	/**
	 * It's important we don't re-persist internal refs
	 */
	@Test
	public void testPersistInternal() {
		// an example internal definition
		ACell c=Keywords.ADDRESS;
		
		// Interning is idempotent
		assertSame(c,Cells.intern(c));
	}

	@Test
	public void testPersistedStatus() throws BadFormatException, IOException {
		// generate Hash of unique secure random bytes to test - should not already be
		// in store
		Blob randomBlob = Blob.createRandom(new Random(), Format.MAX_EMBEDDED_LENGTH+1);
		Hash hash = randomBlob.getHash();
		assertNotEquals(hash, randomBlob);

		Ref<Blob> initialRef = randomBlob.getRef();
		assertEquals(Ref.UNKNOWN, initialRef.getStatus());
		assertNull(store.refForHash(hash));

		// shallow persistence first
		Ref<Blob> refShallow=initialRef.persistShallow(store);
		assertEquals(Ref.STORED, refShallow.getStatus());

		Ref<Blob> ref = initialRef.persist(store);
		assertEquals(Ref.PERSISTED, ref.getStatus());
		assertTrue(ref.isPersisted());

		Ref<Blob> newRef = store.refForHash(hash);
		assertEquals(initialRef, newRef);
		assertEquals(randomBlob, newRef.getValue());
	}

	@Test
	public void testBeliefAnnounce() throws IOException {
		AtomicLong counter=new AtomicLong(0L);

		AKeyPair kp=InitTest.HERO_KEYPAIR;

		ATransaction t1=Invoke.create(InitTest.HERO,0, Lists.of(Symbols.PLUS, Symbols.STAR_BALANCE, 1000L));
		ATransaction t2=Transfer.create(InitTest.HERO,1, InitTest.VILLAIN,1000000);
		Block b=Block.of(Utils.getCurrentTimestamp(),kp.signData(t1),kp.signData(t2));

		Order ord=Order.create().append(kp.signData(b));

		Belief belief=Belief.create(kp,ord);

		Ref<Belief> rb=belief.getRef();
		Ref<ATransaction> rt=t1.getRef();
		assertEquals(Ref.UNKNOWN,rb.getStatus());
		assertEquals(Ref.UNKNOWN,rt.getStatus());

		assertEquals(3,Cells.refCount(t1));
		assertEquals(4,Cells.refCount(t2));
		assertEquals(30,Refs.totalRefCount(belief));


		Consumer<Ref<ACell>> noveltyHandler=r-> {
			counter.incrementAndGet();
		};

		// First try shallow persistence
		counter.set(0L);
		Ref<Belief> srb=rb.persistShallow(noveltyHandler, store);
		assertEquals(Ref.STORED,srb.getStatus());
		// One cell persisted, should only be novelty if embedded
		assertEquals(belief.isEmbedded()?0L:1L,counter.get());

		// assertEquals(srb,store.refForHash(rb.getHash()));
		assertNull(store.refForHash(t1.getRef().getHash()));

		// Persist belief
		counter.set(0L);
		Ref<Belief> prb=srb.persist(noveltyHandler, store);
		assertEquals(3L,counter.get());

		// Persist again. Should be no new novelty
		counter.set(0L);
		Ref<Belief> prb2=srb.persist(noveltyHandler, store);
		assertEquals(prb2,prb);
		assertEquals(0L,counter.get()); // Nothing new persisted

		// Announce belief
		counter.set(0L);
		Ref<Belief> arb=Cells.announce(belief,noveltyHandler,store).getRef();
		assertEquals(srb,arb);
		assertEquals(3L,counter.get());

		// Announce again. Should be no new novelty
		counter.set(0L);
		Ref<Belief> arb2=Cells.announce(belief,noveltyHandler,store).getRef();
		assertEquals(srb,arb2);
		assertEquals(0L,counter.get()); // Nothing new announced

		// Check re-stored ref has correct status
		counter.set(0L);
		Ref<Belief> arb3=srb.persistShallow(noveltyHandler, store);
		assertEquals(0L,counter.get()); // Nothing new persisted
		assertTrue(Ref.STORED<=arb3.getStatus());

		// Recover Belief from store. Should be top level stored
		Belief recb=(Belief) store.refForHash(belief.getHash()).getValue();
		assertEquals(belief,recb);
	}

	@Test
	public void testNoveltyHandler() throws IOException {
		ArrayList<Ref<ACell>> al = new ArrayList<>();
		// create a random item that shouldn't already be in the store
		AVector<Blob> data = Vectors.of(Blob.createRandom(new Random(), 100),Blob.createRandom(new Random(), 100));

		// handler that records added refs
		Consumer<Ref<ACell>> handler = r -> al.add(r);

		Ref<AVector<Blob>> dataRef = data.getRef();
		Hash dataHash = dataRef.getHash();
		assertNull(store.refForHash(dataHash));

		Cells.announce(data,handler,store);
		int num=al.size(); // number of novel cells persisted
		assertTrue(num>0); // got new novelty
		assertEquals(data, al.get(num-1).getValue());

		data.getRef().persist(store);
		assertEquals(num, al.size()); // no new novelty transmitted
	}
	
	@Test public void testDecodeCache() throws BadFormatException, IOException {
		// Use a non-embedded Blob
		Blob a1=Blobs.createRandom(Format.MAX_EMBEDDED_LENGTH+1);
		assertFalse(a1.isEmbedded());

		ACell cell=store.decode(a1.getEncoding());
		assertNotSame(cell,a1);
		assertEquals(cell,a1);

		Ref<?> r=Cells.persist(cell, store).getRef();
		assertTrue(r.isPersisted());
		cell=r.getValue();

		// TODO: might not happen?
		//assertTrue(r instanceof RefSoft);
		//assertTrue(cell.getRef() instanceof RefSoft);

		// decoding again should get same value with very high probability
		ACell cell2=store.decode(a1.getEncoding());
		assertSame(cell,cell2);
		assertSame(r,cell.getRef());
	}

	/** A flat input must persist all canonical branches, including a second level of chunks. */
	@Test
	public void testReopenFlatBlob(@TempDir File dir) throws IOException {
		int chunk=Blob.CHUNK_LENGTH;
		Random random=new Random(1234);
		for (int size:new int[] {chunk,chunk+1,16*chunk+1}) {
			File file=new File(dir,"blob-"+size+".etch");
			Blob flat=Blob.createRandom(random,size);
			try (EtchStore writer=EtchStore.create(file)) {
				writer.setRootData(flat);
			}
			try (EtchStore reader=EtchStore.create(file)) {
				ABlob restored=reader.getRootData();
				if (size>chunk) assertInstanceOf(BlobTree.class,restored);
				else assertInstanceOf(Blob.class,restored);
				assertEquals(flat.getHash(),restored.getHash());
				// Comparing hashes alone would miss a branch absent from the store.
				assertArrayEquals(flat.getBytes(),restored.getBytes());
			}
		}
	}

	@Test
	public void testReopen(@TempDir File dir) throws IOException {
		File file=new File(dir,"reopen.etch");
		try (EtchStore es=EtchStore.create(file)) {
			es.setRootData(CVMLong.ONE);
			assertEquals(CVMLong.ONE,es.getRootData());
		}

		try (EtchStore es2=EtchStore.create(file)) {
			ACell data=es2.getRootData();
			assertEquals(CVMLong.ONE,data);
		}
	}
}
