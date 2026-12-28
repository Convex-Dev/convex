package convex.etch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.Random;

import org.junit.jupiter.api.Test;

/** An encrypted read whose mapping is replaced part-way still returns the stored bytes. */
public class FFMFileMapperRemapTest {
	private static final int LEAD=37; // unaligned record start
	private static final int LENGTH=4000;

	/** Decrypted bytes before the mapping goes: none, mid-word, one block, blocks plus a tail, all but one. */
	private static final int[] PREFIXES={0,1,13,64,1003,LENGTH-1};

	@Test
	public void testChaCha20ReadSurvivesGrowth() throws Exception {
		for (int prefix:PREFIXES) checkReadSurvivesGrowth(ChaCha20EtchCipher.fromKey(key()),prefix);
	}

	@Test
	public void testAESReadSurvivesGrowth() throws Exception {
		for (int prefix:PREFIXES) checkReadSurvivesGrowth(AES256CTREtchCipher.fromKey(key()),prefix);
	}

	@Test
	public void testCloseDuringEncryptedReadFails() throws Exception {
		withRecord(ChaCha20EtchCipher.fromKey(key()),(mapper,cipher,position,plain)->{
			cipher.interrupt(1003,mapper::close);
			byte[] actual=new byte[LENGTH];
			assertThrows(IllegalStateException.class,()->mapper.read(position,actual,0,LENGTH,cipher));
			assertEquals(1,cipher.interruptions);
		});
	}

	@Test
	public void testUnrelatedFailureDuringEncryptedReadFails() throws Exception {
		withRecord(ChaCha20EtchCipher.fromKey(key()),(mapper,cipher,position,plain)->{
			cipher.interrupt(1003,()->{ throw new IllegalStateException("Simulated"); });
			byte[] actual=new byte[LENGTH];
			assertThrows(IllegalStateException.class,()->mapper.read(position,actual,0,LENGTH,cipher));
			assertEquals(1,cipher.interruptions);
		});
	}

	private static void checkReadSurvivesGrowth(EtchFileCipher real, int prefix) throws Exception {
		withRecord(real,(mapper,cipher,position,plain)->{
			// Growing past the initial mapping replaces it and closes the old one
			cipher.interrupt(prefix,()->mapper.ensureMapped(mapper.length()+(1L<<20),1));
			byte[] actual=new byte[LENGTH];
			mapper.read(position,actual,0,LENGTH,cipher);
			assertEquals(1,cipher.interruptions);
			assertArrayEquals(plain,actual,"prefix "+prefix);

			// The cipher is left correctly positioned for ordinary reads
			byte[] again=new byte[LENGTH];
			mapper.read(position,again,0,LENGTH,cipher);
			assertArrayEquals(plain,again,"prefix "+prefix);
		});
	}

	private static void withRecord(EtchFileCipher real, RecordCheck check) throws Exception {
		File file=File.createTempFile("etch-ffm-remap",".dat");
		try (RandomAccessFile data=new RandomAccessFile(file,"rw")) {
			FFMFileMapper mapper=new FFMFileMapper(data.getChannel());
			try {
				InterruptingCipher cipher=new InterruptingCipher(real);
				byte[] plain=new byte[LENGTH];
				new Random(LENGTH).nextBytes(plain);
				mapper.append(new byte[LEAD],0,LEAD,1,cipher);
				long position=mapper.append(plain,0,LENGTH,1,cipher);
				check.run(mapper,cipher,position,plain);
			} finally {
				mapper.close();
				real.destroy();
			}
		} finally {
			if (!file.delete()) file.deleteOnExit();
		}
	}

	private static byte[] key() {
		byte[] key=new byte[32];
		new Random(32).nextBytes(key);
		return key;
	}

	private interface RecordCheck {
		void run(FFMFileMapper mapper, InterruptingCipher cipher, long position, byte[] plain) throws Exception;
	}

	private interface Interruption {
		void run() throws IOException;
	}

	/** Cipher that, once armed, runs an action after decrypting a prefix of the next input. */
	private static final class InterruptingCipher extends EtchFileCipher {
		private final EtchFileCipher delegate;
		private Interruption pending;
		private int prefix;
		private int interruptions;

		private InterruptingCipher(EtchFileCipher delegate) {
			this.delegate=delegate;
		}

		private void interrupt(int prefix, Interruption action) {
			this.prefix=prefix;
			this.pending=action;
		}

		@Override
		void initialiseState(long fileOffset) throws IOException {
			delegate.initialise(fileOffset);
		}

		@Override
		void decryptState(ByteBuffer input, byte[] destination, int destinationOffset) throws IOException {
			Interruption action=pending;
			if (action==null) {
				delegate.decrypt(input,destination,destinationOffset);
				return;
			}
			pending=null;
			interruptions++;
			int start=input.position();
			int rest=input.remaining()-prefix;
			if (prefix>0) delegate.decrypt(input.slice(start,prefix),destination,destinationOffset);
			action.run();
			delegate.decrypt(input.slice(start+prefix,rest),destination,destinationOffset+prefix);
		}

		@Override
		void encryptState(byte[] source, int sourceOffset, ByteBuffer output) throws IOException {
			delegate.encrypt(source,sourceOffset,output);
		}

		@Override
		long transformLongState(long fileOffset, long value) throws IOException {
			return delegate.transformLong(fileOffset,value);
		}

		@Override
		void destroyState() {
			delegate.destroy();
		}
	}
}
