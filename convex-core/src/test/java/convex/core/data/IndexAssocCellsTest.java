package convex.core.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.File;
import java.io.IOException;
import java.util.Random;

import org.junit.jupiter.api.Test;

import convex.core.store.MemoryStore;
import convex.etch.EtchStore;

/**
 * Which cells an Index holds after an assoc. Only the identical key with the
 * identical value is no change; an equal key or value in other cells replaces the
 * cells held, so that a holder can switch to a persisted copy of the same data.
 */
public class IndexAssocCellsTest {

	/** Largest index tested: every kind of key several times over */
	private static final int MAX_SIZE=70;

	/** A value too large to embed, so that it is a cell of its own */
	private static ABlob value(long seed) {
		return Blobs.createRandom(new Random(seed),200).toFlatBlob();
	}

	/** Short keys, keys that extend a shorter key, and keys too large to embed */
	private static Blob key(int i) {
		switch (i%3) {
		case 0: return Blob.wrap(new byte[] {(byte)i});
		case 1: return Blob.wrap(new byte[] {(byte)(i-1),7,7});
		default: {
			byte[] bytes=value(5000+i).getBytes();
			bytes[0]=(byte)i;
			return Blob.wrap(bytes);
		}
		}
	}

	private static Blob copy(Blob blob) {
		return Blob.wrap(blob.getBytes());
	}

	private static Index<Blob,ACell> index(int size) {
		Index<Blob,ACell> index=Index.none();
		for (int i=0;i<size;i++) index=index.assoc(key(i),value(i));
		assertEquals(size,index.count());
		return index;
	}

	@Test public void assocOfTheIdenticalKeyAndValueReturnsTheSameIndex() throws IOException {
		for (int size=0;size<=MAX_SIZE;size++) {
			Index<Blob,ACell> memory=index(size);
			Index<Blob,ACell> persisted=new MemoryStore().persist(memory);
			for (Index<Blob,ACell> index:java.util.List.of(memory,persisted)) {
				for (int i=0;i<size;i++) {
					MapEntry<Blob,ACell> held=index.getEntry(key(i));
					assertSame(index,index.assoc(held.getKey(),held.getValue()));
					assertSame(index,index.assocEntryDeep(MapEntry.create(held.getKey(),held.getValue()),0));
				}
			}
		}
	}

	@Test public void assocOfAnEqualKeyInOtherCellsHoldsTheKeyGiven() {
		for (int size=1;size<=MAX_SIZE;size++) {
			Index<Blob,ACell> index=index(size);
			for (int i=0;i<size;i++) {
				MapEntry<Blob,ACell> held=index.getEntry(key(i));
				Blob copy=copy(held.getKey());
				ACell value=held.getValue();

				Index<Blob,ACell> result=index.assoc(copy,value);
				Index<Blob,ACell> deep=index.assocEntryDeep(MapEntry.create(copy,value),0);

				assertSame(copy,result.getEntry(copy).getKey());
				assertSame(copy,deep.getEntry(copy).getKey());
				assertSame(value,result.get(copy));
				assertEquals(index,result);
				assertEquals(index,deep);
				assertEquals(index.getHash(),result.getHash());
				assertEquals(index.getEncoding(),result.getEncoding());
			}
		}
	}

	@Test public void assocOfAnEqualValueInOtherCellsHoldsTheValueGiven() {
		for (int size=1;size<=MAX_SIZE;size++) {
			Index<Blob,ACell> index=index(size);
			for (int i=0;i<size;i++) {
				MapEntry<Blob,ACell> held=index.getEntry(key(i));
				Blob key=held.getKey();
				ACell copy=value(i);
				assertNotSame(held.getValue(),copy);

				Index<Blob,ACell> result=index.assoc(key,copy);

				assertSame(copy,result.get(key));
				assertSame(key,result.getEntry(key).getKey());
				assertEquals(index,result);
				assertEquals(index.getHash(),result.getHash());
				assertEquals(index.getEncoding(),result.getEncoding());
				for (int j=0;j<size;j++) {
					if (j!=i) assertSame(index.get(key(j)),result.get(key(j)));
				}
			}
		}
	}

	@Test public void assocOfADifferentValueReplacesIt() {
		for (int size=1;size<=MAX_SIZE;size++) {
			Index<Blob,ACell> index=index(size);
			Blob key=index.getEntry(key(size-1)).getKey();
			ACell other=value(1000+size);

			Index<Blob,ACell> result=index.assoc(key,other);

			assertSame(other,result.get(key));
			assertNotEquals(index,result);
			assertEquals(index.count(),result.count());
		}
	}

	/** An overwrite reads neither the value it replaces nor a value given that is not in memory */
	@Test public void assocReadsNoValueFromTheStore() throws IOException {
		int size=MAX_SIZE;
		Hash hash;
		File file;
		try (EtchStore store=EtchStore.createTemp("index-assoc-cells")) {
			file=store.getFile();
			hash=store.persist(index(size)).getHash();
			store.flush();
		}
		try (EtchStore store=EtchStore.create(file)) {
			Index<Blob,ACell> saved=store.<Index<Blob,ACell>>refForHash(hash).getValue();
			for (int i=0;i<size;i++) {
				MapEntry<Blob,ACell> given=saved.getEntry(key(i));
				RefSoft<ACell> ref=assertInstanceOf(RefSoft.class,given.getValueRef());
				assertFalse(ref.hasReference());

				// Replacing the saved value: an equal value in memory under the identical key
				Index<Blob,ACell> memory=saved.assoc(given.getKey(),value(i));
				assertFalse(ref.hasReference());
				assertSame(given.getKey(),memory.getEntry(key(i)).getKey());

				// Giving the saved entry back, directly and as a one-entry merge
				Index<Blob,ACell> result=memory.assocEntry(given);
				Index<Blob,ACell> merged=memory.merge(Index.create(given));
				assertFalse(ref.hasReference());
				assertSame(ref,result.getEntry(key(i)).getValueRef());
				assertSame(ref,merged.getEntry(key(i)).getValueRef());
			}
		}
	}
}
