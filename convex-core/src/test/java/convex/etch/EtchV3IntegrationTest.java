package convex.etch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.LatticeHost;

public class EtchV3IntegrationTest {
	private static final byte[] SECRET=sequence(0x20,32);

	@Test
	public void testPlaintextCreateCloseAndInferredReopen() throws Exception {
		File file=tempFile("etch-v3-plain");
		AString value=value("plaintext");
		EtchConfig config=EtchConfig.create(EtchConstants.VERSION_3);

		EtchStore store=new EtchStore(Etch.create(file,config));
		try {
			store.setRootData(value);
			store.flush();
			EtchV3Header flushed=readHeader(file,null);
			assertTrue(flushed.isCleanClosed());
			long flushGeneration=flushed.generation();
			store.close();
			assertEquals(flushGeneration,readHeader(file,null).generation(),
					"closing an already clean checkpoint must not rewrite its header");
		} finally {
			store.close();
		}

		EtchStore reopened=new EtchStore(Etch.create(file));
		try {
			assertEquals(value,reopened.getRootData());
			assertEquals(EtchConfig.CipherMode.NONE,reopened.getEtch().getConfig().getCipherMode());
			assertEquals(EtchConstants.VERSION_3,reopened.getEtch().getVersion());
		} finally {
			reopened.close();
		}
	}

	@Test
	public void testMutationAfterFlushIsIncludedInNextCheckpoint() throws Exception {
		File file=tempFile("etch-v3-second-checkpoint");
		EtchConfig config=EtchConfig.create(EtchConstants.VERSION_3);
		AString first=value("first-checkpoint");
		AString second=value("second-checkpoint");

		try (EtchStore store=new EtchStore(Etch.create(file,config))) {
			store.setRootData(first);
			store.flush();
			store.setRootData(second);
			store.flush();
		}

		EtchStore reopened=new EtchStore(Etch.create(file,config));
		try {
			assertEquals(second,reopened.getRootData());
		} finally {
			reopened.close();
		}
	}

	@Test
	public void testUnchangedRootLeavesCleanCheckpoint() throws Exception {
		AVector<ACell> tree=Vectors.empty();
		for (int i=0;i<1000;i++) tree=tree.conj(CVMLong.create(i));
		// An inline root reaches Etch.write on every store; a tree root does not.
		for (ACell root:new ACell[] {Vectors.of(1,2,3),tree}) {
			File file=tempFile("etch-v3-unchanged-root");
			EtchStore store=new EtchStore(Etch.create(file,EtchConfig.create(EtchConstants.VERSION_3)));
			try {
				store.setRootData(root);
				store.flush();
				store.setRootData(store.getRootData());
				assertTrue(readHeader(file,null).isCleanClosed(),
						"storing the recorded root again must leave the checkpoint clean");

				store.setRootData(Vectors.of(root,CVMLong.ONE));
				assertFalse(readHeader(file,null).isCleanClosed(),
						"a real change must reopen the checkpoint before writing");
			} finally {
				store.close();
			}
		}
	}

	@Test
	public void testDurableWatchSeesCommittedHeader() throws Exception {
		File file=tempFile("etch-v3-durable-watch");
		try (var store=new EtchStore(Etch.create(file,EtchConfig.create(EtchConstants.VERSION_3)))) {
			var host=LatticeHost.create(value("durable host"),store);
			var observed=new CompletableFuture<EtchV3Header>();
			try (var watch=host.durable().watch((before,after) -> {
				try {
					observed.complete(readHeader(file,null));
				} catch (Exception e) {
					observed.completeExceptionally(e);
				}
			})) {
				host.sync();
				assertFalse(observed.isDone());
				host.flush();
				assertTrue(observed.isDone());
				assertTrue(observed.join().isCleanClosed());
				assertEquals(host.value().getHash(),observed.join().getRootHash());
			}
		}
	}

	@Test
	public void testIdleLatticeHostSyncLeavesCleanCheckpoint() throws Exception {
		File file=tempFile("etch-v3-idle-host");
		EtchStore store=new EtchStore(Etch.create(file,EtchConfig.create(EtchConstants.VERSION_3)));
		try {
			LatticeHost<AString> host=LatticeHost.create(value("idle host"),store);
			host.checkpoint();
			host.sync();
			host.sync();
			assertTrue(readHeader(file,null).isCleanClosed(),
					"an idle sync must not reopen the last checkpoint");
		} finally {
			store.close();
		}
	}

	@Test
	public void testAESCreateWrongKeyAndReopen() throws Exception {
		assertEncryptedRoundTrip(EtchConfig.CipherMode.AES_256_CTR,false);
	}

	@Test
	public void testAESEncryptedIndexRoundTrip() throws Exception {
		assertEncryptedRoundTrip(EtchConfig.CipherMode.AES_256_CTR,true);
	}

	@Test
	public void testChaCha20CreateWrongKeyAndReopen() throws Exception {
		assertEncryptedRoundTrip(EtchConfig.CipherMode.CHACHA20,false);
	}

	@Test
	public void testChaCha20EncryptedIndexRoundTrip() throws Exception {
		assertEncryptedRoundTrip(EtchConfig.CipherMode.CHACHA20,true);
	}

	@Test
	public void testExistingHeaderOverridesConfiguredV3FormatOptions() throws Exception {
		File file=tempFile("etch-v3-existing-options");
		AccountKey fileHint=AccountKey.wrap(sequence(0x40,AccountKey.LENGTH));
		AccountKey configuredHint=AccountKey.wrap(sequence(0x60,AccountKey.LENGTH));
		AString value=value("existing-options");
		EtchConfig createConfig=EtchConfig.createV3(EtchConfig.MappingMode.MAPPED_BYTE_BUFFER,
				true,EtchConfig.CipherMode.AES_256_CTR,true,fileHint,
				hint->SECRET.clone());
		try (EtchStore store=EtchStore.create(file,createConfig)) {
			store.setRootData(value);
			store.flush();
		}

		AccountKey[] resolvedHint=new AccountKey[1];
		EtchConfig creationPolicy=EtchConfig.createV3(EtchConfig.MappingMode.MAPPED_BYTE_BUFFER,
				false,EtchConfig.CipherMode.CHACHA20,false,configuredHint,hint->{
					resolvedHint[0]=hint;
					return SECRET.clone();
				});
		try (EtchStore reopened=EtchStore.create(file,creationPolicy)) {
			EtchConfig actual=reopened.getEtch().getConfig();
			assertEquals(value,reopened.getRootData());
			assertEquals(EtchConfig.CipherMode.AES_256_CTR,actual.getCipherMode());
			assertTrue(actual.isIndexEncrypted());
			assertEquals(fileHint,actual.getPublicKeyHint());
			assertEquals(fileHint,resolvedHint[0]);
			assertFalse(actual.isBuildChains(),"Runtime-only policy remains caller-controlled");
		}
	}

	@Test
	public void testCleanReadOnlyReopenDoesNotRewriteHeader() throws Exception {
		File file=tempFile("etch-v3-clean-generation");
		EtchConfig config=EtchConfig.create(EtchConstants.VERSION_3);
		Etch first=Etch.create(file,config);
		first.close();
		long generation=readHeader(file,null).generation();

		Etch reopened=Etch.create(file,config);
		reopened.close();
		assertEquals(generation,readHeader(file,null).generation());

		Etch writer=Etch.create(file,config);
		try {
			writer.write(value("mutation").getHash(),value("mutation").getRef());
		} finally {
			writer.close();
		}
		EtchV3Header mutated=readHeader(file,null);
		assertEquals(generation+2L,mutated.generation());
		assertTrue(mutated.isCleanClosed());
	}

	@Test
	public void testKeyFunctionReturnsBorrowedKeyNotRetainedOrModified() throws Exception {
		File file=tempFile("etch-v3-key-ownership");
		byte[] borrowed=SECRET.clone();
		AccountKey[] seenHint=new AccountKey[1];
		EtchConfig config=EtchConfig.createV3(EtchConfig.MappingMode.MAPPED_BYTE_BUFFER,
				true,EtchConfig.CipherMode.AES_256_CTR,false,null,hint->{
					seenHint[0]=hint;
					return borrowed;
				});

		Etch etch=Etch.create(file,config);
		EtchStore store=null;
		AString stored;
		try {
			assertNull(seenHint[0]);
			assertArrayEquals(SECRET,borrowed);
			java.util.Arrays.fill(borrowed,(byte)0);
			stored=value("borrowed-key");
			store=new EtchStore(etch);
			store.setRootData(stored);
		} finally {
			// The store, once built, owns the file
			if (store!=null) store.close(); else etch.close();
		}

		EtchConfig reopenConfig=EtchConfig.create(EtchConstants.VERSION_3)
				.withKeyFunction(hint->SECRET.clone());
		EtchStore reopened=new EtchStore(Etch.create(file,reopenConfig));
		try {
			assertEquals(stored,reopened.getRootData());
		} finally {
			reopened.close();
		}
	}

	@Test
	public void testKeyFunctionReceivesPublicKeyHintFromFile() throws Exception {
		File file=tempFile("etch-v3-key-hint");
		AccountKey expectedHint=AccountKey.wrap(sequence(0x40,AccountKey.LENGTH));
		AccountKey[] createHint=new AccountKey[1];
		EtchConfig config=EtchConfig.createV3(EtchConfig.MappingMode.MAPPED_BYTE_BUFFER,
				true,EtchConfig.CipherMode.AES_256_CTR,false,expectedHint,hint->{
					createHint[0]=hint;
					return SECRET.clone();
				});

		Etch.create(file,config).close();
		assertEquals(expectedHint,createHint[0]);

		AccountKey[] openHint=new AccountKey[1];
		EtchConfig openConfig=EtchConfig.create(EtchConstants.VERSION_3).withKeyFunction(hint->{
			openHint[0]=hint;
			return SECRET.clone();
		});
		Etch.create(file,openConfig).close();
		assertEquals(expectedHint,openHint[0]);
	}

	@Test
	public void testSecondV3CopyWinsOverDamagedLegacyLookingProbe() throws Exception {
		File file=tempFile("etch-v3-second-probe");
		EtchConfig config=EtchConfig.createV3(EtchConfig.MappingMode.MAPPED_BYTE_BUFFER,
				true,EtchConfig.CipherMode.AES_256_CTR,false,null,hint->SECRET.clone());
		Etch etch=Etch.create(file,config);
		try {
			etch.flush();
		} finally {
			etch.close();
		}

		try (RandomAccessFile data=new RandomAccessFile(file,"rw")) {
			// Preserve a valid clean v3 copy in B, then make the leading copy look
			// legacy. The format probe must still discover and select B.
			byte[] cleanCopy=new byte[EtchConstants.V3_HEADER_COPY_SIZE];
			data.seek(EtchConstants.V3_HEADER_A_OFFSET);
			data.readFully(cleanCopy);
			data.seek(EtchConstants.V3_HEADER_B_OFFSET);
			data.write(cleanCopy);
			data.seek(Short.BYTES);
			data.writeShort(EtchConstants.VERSION_1);
		}

		EtchConfig openConfig=EtchConfig.create(EtchConstants.VERSION_3)
				.withKeyFunction(hint->SECRET.clone());
		Etch reopened=Etch.create(file,openConfig);
		try {
			assertEquals(EtchConstants.VERSION_3,reopened.getVersion());
		} finally {
			reopened.close();
		}
	}

	@Test
	public void testKeyFunctionFailurePropagatesWithoutFileChanges() throws Exception {
		File file=tempFile("etch-v3-key-failure");
		RuntimeException expected=new RuntimeException("key lookup failed");
		EtchConfig config=EtchConfig.createV3(EtchConfig.MappingMode.MAPPED_BYTE_BUFFER,
				true,EtchConfig.CipherMode.AES_256_CTR,false,null,hint->{throw expected;});

		RuntimeException actual=assertThrows(RuntimeException.class,()->Etch.create(file,config));
		assertSame(expected,actual);
		assertEquals(0L,file.length());
	}

	@Test
	public void testKeyFunctionFailureDoesNotCreateTarget() throws Exception {
		File file=tempFile("etch-v3-key-no-target");
		assertTrue(file.delete());
		RuntimeException expected=new RuntimeException("key lookup failed");
		EtchConfig config=EtchConfig.createV3(EtchConfig.MappingMode.MAPPED_BYTE_BUFFER,
				true,EtchConfig.CipherMode.AES_256_CTR,false,null,hint->{throw expected;});

		RuntimeException actual=assertThrows(RuntimeException.class,()->Etch.create(file,config));
		assertSame(expected,actual);
		assertFalse(file.exists());
	}

	@Test
	public void testKeyFunctionFailureDoesNotModifyExistingFile() throws Exception {
		File file=tempFile("etch-v3-key-existing-failure");
		EtchConfig createConfig=EtchConfig.createV3(EtchConfig.MappingMode.MAPPED_BYTE_BUFFER,
				true,EtchConfig.CipherMode.AES_256_CTR,false,null,hint->SECRET.clone());
		Etch.create(file,createConfig).close();
		byte[] before=Files.readAllBytes(file.toPath());
		RuntimeException expected=new RuntimeException("key lookup failed");
		EtchConfig openConfig=EtchConfig.create(EtchConstants.VERSION_3)
				.withKeyFunction(hint->{throw expected;});

		RuntimeException actual=assertThrows(RuntimeException.class,()->Etch.create(file,openConfig));
		assertSame(expected,actual);
		assertArrayEquals(before,Files.readAllBytes(file.toPath()));
	}

	@Test
	public void testInvalidReturnedKeyIsNotModifiedWithoutFileChanges() throws Exception {
		File file=tempFile("etch-v3-invalid-key");
		byte[] invalid=new byte[31];
		java.util.Arrays.fill(invalid,(byte)0x5a);
		EtchConfig config=EtchConfig.createV3(EtchConfig.MappingMode.MAPPED_BYTE_BUFFER,
				true,EtchConfig.CipherMode.AES_256_CTR,false,null,hint->invalid);

		assertThrows(IOException.class,()->Etch.create(file,config));
		byte[] expected=new byte[invalid.length];
		java.util.Arrays.fill(expected,(byte)0x5a);
		assertArrayEquals(expected,invalid);
		assertEquals(0L,file.length());
	}

	private static void assertEncryptedRoundTrip(EtchConfig.CipherMode cipherMode,
			boolean encryptedIndex) throws Exception {
		String cipherName=cipherMode.configName();
		File file=tempFile("etch-v3-"+cipherName+(encryptedIndex?"-index":""));
		AString value=value(cipherName+(encryptedIndex?"-index":"-data"));
		EtchConfig config=EtchConfig.createV3(EtchConfig.MappingMode.MAPPED_BYTE_BUFFER,
				true,cipherMode,encryptedIndex,null,hint->SECRET.clone());

		try (EtchStore store=new EtchStore(Etch.create(file,config))) {
			store.setRootData(value);
			store.flush();
		}

		byte[] wrong=SECRET.clone();
		wrong[0]^=1;
		EtchConfig wrongConfig=EtchConfig.createV3(config.getMappingMode(),true,
				cipherMode,encryptedIndex,null,hint->wrong.clone());
		assertThrows(IOException.class,()->Etch.create(file,wrongConfig));
		assertThrows(IOException.class,()->Etch.create(file));

		EtchConfig openConfig=EtchConfig.create(EtchConstants.VERSION_3)
				.withKeyFunction(hint->SECRET.clone());
		EtchStore reopened=new EtchStore(Etch.create(file,openConfig));
		try {
			assertEquals(value,reopened.getRootData());
			assertEquals(cipherMode,reopened.getEtch().getConfig().getCipherMode());
			assertEquals(encryptedIndex,reopened.getEtch().getConfig().isIndexEncrypted());
		} finally {
			reopened.close();
		}
	}

	private static EtchV3Header readHeader(File file, byte[] secret) throws Exception {
		try (RandomAccessFile data=new RandomAccessFile(file,"r");
				AFileMapper mapper=new MBBFileMapper(data.getChannel(),true)) {
			return (EtchV3Header)AEtchHeader.open(mapper,file.getName(),secret);
		}
	}

	private static File tempFile(String prefix) throws IOException {
		File file=File.createTempFile(prefix,".etch");
		file.deleteOnExit();
		return file;
	}

	private static AString value(String suffix) {
		return Strings.create("Etch v3 integration "+suffix+" "+"0123456789abcdef".repeat(8));
	}

	private static byte[] sequence(int start, int length) {
		byte[] result=new byte[length];
		for (int i=0;i<length;i++) result[i]=(byte)(start+i);
		return result;
	}
}
