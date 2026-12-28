package convex.etch;

import static convex.etch.EtchConstants.*;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.Arrays;

import convex.core.Constants;
import convex.core.data.AArrayBlob;
import convex.core.data.ACell;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Ref;
import convex.core.data.RefSoft;
import convex.core.exceptions.BadFormatException;
import convex.core.store.AStore;
import convex.core.util.Cleanup;
import convex.core.util.Counters;
import convex.core.util.Shutdown;
import convex.core.util.Utils;

/**
 * A stupid, fast database for immutable data you want carved in stone.
 *
 * We solve the cache invalidation problem, quite effectively, by never changing
 * anything. Once a value is written for a given key, it cannot be changed. Etch
 * is indifferent to the exact meaning of keys, but they must have a fixed
 * length of 32 bytes (256 bits).
 *
 * It is intended that keys are pseudo-random hash values, which will result in
 * desirable distributions of data for the radix tree structure.
 *
 * Radix tree index blocks are arrays of 8 byte pointers.
 *
 * To avoid creating too many index blocks when collisions occur, a chained
 * entry list inside is created in unused space in index blocks. Once there is
 * no more space, chains are collapsed to a new index block.
 *
 * Common header fields are as follows: - Magic number 0xe7c6 (2 bytes) - Etch
 * format version (2 bytes) - Database length in bytes (8 bytes) - Root hash (32
 * bytes)
 *
 * Etch v1 starts its root index immediately afterwards at byte 44. Etch v2
 * reserves the remainder of a 64-byte header and starts its aligned root index
 * at byte 64.
 * 
 * Pointers in index blocks are of 4 possible types, determined by the two high
 * bits (MSBs): - 00 high bits: pointer to data - 01 high bits: pointer to next
 * index node - 10 high bits: start of chained entry list - 11 high bits:
 * continuation of chained entry list
 *
 * Data is stored as: - 32 bytes key - X bytes monotonic label of which - 1 byte
 * status - 8 bytes Memory Size - 2 bytes data length N (a short) - N byes
 * actual data
 */
public class Etch {
	private static final System.Logger LOG = System.getLogger(Etch.class.getName());

	/**
	 * Scratch space used by the synchronised mutation path. The largest temporary
	 * value is a second-level index block.
	 */
	private final byte[] writeScratch = new byte[POINTER_SIZE * SECOND_LEVEL_INDEX_SIZE];

	/**
	 * Internal pointer to end of database
	 */
	private static long tempIndex = 0;

	private final File file;
	private final String fileName;
	private final RandomAccessFile data;

	private final EtchConfig config;
	private final AEtchHeader header;
	private final short version;
	private final long indexStart;
	private final AFileMapper mapper;
	private final EtchFileCipher dataCipher;
	private final EtchFileCipher indexCipher;
	private final boolean buildChains;
	private boolean requiresOpenTransition;
	private boolean closeStarted;
	private Runnable shutdownHook;
	/** Set only by createTempEtch, before the instance is published */
	private boolean temporary;

	private EtchStore store;

	private Etch(File dataFile) throws IOException {
		this(dataFile, null, null);
	}

	private Etch(File dataFile, EtchConfig requestedConfig) throws IOException {
		this(dataFile, requestedConfig, null);
	}

	private Etch(File dataFile, EtchConfig requestedConfig, byte[] suppliedMasterKey) throws IOException {
		// Ensure we have a RandomAccessFile that exists
		this.file = dataFile;
		if (!dataFile.exists())
			dataFile.createNewFile();
		this.data = new RandomAccessFile(dataFile, "rw");

		this.fileName = dataFile.getName();
		AFileMapper mapper = null;
		AEtchHeader resolvedHeader = null;
		EtchFileCipher resolvedDataCipher = null;
		EtchFileCipher resolvedIndexCipher = null;
		byte[] resolvedMasterKey = suppliedMasterKey;
		try {
			// Try to exclusively lock the Etch database file
			FileChannel fileChannel = this.data.getChannel();
			FileLock lock;
			try {
				lock = fileChannel.tryLock();
			} catch (OverlappingFileLockException e) {
				throw new IOException("File lock failed on " + dataFile, e);
			}
			if (lock == null) {
				throw new IOException("File lock failed on " + dataFile);
			}
			// at this point, we have an exclusive lock on the database file.
			boolean newFile = (dataFile.length() == 0);
			EtchConfig effectiveConfig = null;
			if (newFile) {
				effectiveConfig = (requestedConfig == null) ? EtchConfig.create() : requestedConfig;
				if (effectiveConfig.getCipherMode() != EtchConfig.CipherMode.NONE) {
					if (resolvedMasterKey == null) {
						resolvedMasterKey = effectiveConfig.resolveKey(effectiveConfig.getPublicKeyHint());
					} else if (resolvedMasterKey.length != V3_MASTER_KEY_SIZE) {
						throw new IOException("Etch master key must be exactly " + V3_MASTER_KEY_SIZE + " bytes");
					}
				} else if (resolvedMasterKey != null) {
					throw new IOException("Plaintext Etch must not receive a master key");
				}
				resolvedHeader = AEtchHeader.create(effectiveConfig, resolvedMasterKey);
				mapper = EtchFileMapperFactory.create(fileChannel, effectiveConfig.getMappingMode(), 0L, fileName);
			} else {
				if (resolvedMasterKey != null)
					throw new IOException("Cannot supply a direct key while opening an existing Etch file");
				mapper = EtchFileMapperFactory.createExisting(fileChannel, requestedConfig, fileName, false);
				resolvedMasterKey = AEtchHeader.resolveKey(mapper, fileName, requestedConfig);
				resolvedHeader = AEtchHeader.open(mapper, fileName, resolvedMasterKey);
			}

			short fileVersion = resolvedHeader.version();
			if (!newFile) {
				if (resolvedHeader instanceof EtchV3Header v3Header) {
					if (!v3Header.isCleanClosed()) {
						throw new IOException(
								"Etch v3 file was not cleanly closed; explicit recovery or repair required: "
										+ dataFile);
					}
				}
				effectiveConfig = resolveExistingConfig(resolvedHeader, requestedConfig);
			}

			this.config = effectiveConfig;
			this.header = resolvedHeader;
			this.version = fileVersion;
			this.indexStart = resolvedHeader.indexStart();
			this.buildChains = effectiveConfig.isBuildChains();
			this.requiresOpenTransition = !newFile && (resolvedHeader instanceof EtchV3Header);
			if (!newFile)
				mapper.adoptLength(resolvedHeader.storedLength());
			resolvedDataCipher = createFileCipher(resolvedHeader, resolvedMasterKey);
			if ((resolvedHeader instanceof EtchV3Header v3Header) && v3Header.isIndexEncrypted()) {
				resolvedIndexCipher = createFileCipher(resolvedHeader, resolvedMasterKey);
			}
			// The caller owns the master-key array. All file-scoped derivation is
			// complete, so Etch deliberately drops the borrowed reference here.
			resolvedMasterKey = null;
			this.mapper = mapper;
			this.dataCipher = resolvedDataCipher;
			this.indexCipher = resolvedIndexCipher;

			if (newFile) {
				header.initialise(this);
			}

			// shutdown hook to close file / release lock
			shutdownHook=this::close;
			convex.core.util.Shutdown.addHook(Shutdown.ETCH,shutdownHook);
		} catch (IOException | RuntimeException | Error e) {
			Runnable hook=shutdownHook;
			shutdownHook=null;
			if (hook!=null) Shutdown.removeHook(Shutdown.ETCH,hook);
			destroyCiphers(resolvedDataCipher,resolvedIndexCipher);
			if (mapper != null) {
				try {
					mapper.close();
				} catch (IOException closeException) {
					e.addSuppressed(closeException);
				}
			}
			try {
				this.data.close();
			} catch (IOException closeException) {
				e.addSuppressed(closeException);
			}
			if (resolvedHeader != null)
				resolvedHeader.destroy();
			throw e;
		}
	}

	/** Test-only construction around a deterministic mapper. */
	Etch(AFileMapper mapper, String fileName, EtchFileCipher dataCipher,
			EtchFileCipher indexCipher) {
		this(mapper, fileName, null, dataCipher, indexCipher, false, null);
	}

	/**
	 * Test-only construction around a deterministic mapper, an optional header
	 * and an optional configuration. Without a header the index starts at byte 0.
	 * A v3 header is treated as an opened file: the first change commits OPEN.
	 */
	Etch(AFileMapper mapper, String fileName, AEtchHeader header, EtchFileCipher dataCipher,
			EtchFileCipher indexCipher, boolean buildChains, EtchConfig config) {
		this.file = null;
		this.fileName = fileName;
		this.data = null;
		this.config = config;
		this.header = header;
		this.version = (header == null) ? 0 : header.version();
		this.indexStart = (header == null) ? 0L : header.indexStart();
		this.mapper = mapper;
		this.dataCipher = dataCipher;
		this.indexCipher = indexCipher;
		this.buildChains = buildChains;
		this.shutdownHook = null;
		this.requiresOpenTransition = header instanceof EtchV3Header;
	}

	/**
	 * Create an Etch instance using a temporary file.
	 * 
	 * @return The new Etch instance
	 * @throws IOException If an IO error occurs
	 */
	public static Etch createTempEtch() throws IOException {
		Etch newEtch = createTempEtch("etch-" + tempIndex);
		tempIndex++;
		return newEtch;
	}

	/**
	 * Create an Etch instance using a temporary file and compiled configuration.
	 * 
	 * @param config compiled Etch configuration
	 * @return The new Etch instance
	 * @throws IOException If an IO error occurs
	 */
	public static Etch createTempEtch(EtchConfig config) throws IOException {
		Etch newEtch = createTempEtch("etch-" + tempIndex, config);
		tempIndex++;
		return newEtch;
	}

	/**
	 * Create an Etch instance using a temporary file with a specific file prefix.
	 * The file, and the files garbage collection creates beside it, are deleted
	 * when the JVM exits.
	 *
	 * @param prefix temporary file prefix to use
	 * @return The new Etch instance
	 * @throws IOException If an IO error occurs
	 */
	public static Etch createTempEtch(String prefix) throws IOException {
		File data = File.createTempFile(prefix + "-", null);
		if (Constants.ETCH_DELETE_TEMP_ON_EXIT)
			data.deleteOnExit();
		Etch etch = new Etch(data);
		etch.temporary = Constants.ETCH_DELETE_TEMP_ON_EXIT;
		return etch;
	}

	/**
	 * Create an Etch instance using a temporary file and compiled configuration.
	 * The file, and the files garbage collection creates beside it, are deleted
	 * when the JVM exits.
	 *
	 * @param prefix temporary file prefix to use
	 * @param config compiled Etch configuration
	 * @return The new Etch instance
	 * @throws IOException If an IO error occurs
	 */
	public static Etch createTempEtch(String prefix, EtchConfig config) throws IOException {
		if (config == null)
			throw new IllegalArgumentException("Etch config cannot be null");
		File data = File.createTempFile(prefix + "-", null);
		if (Constants.ETCH_DELETE_TEMP_ON_EXIT)
			data.deleteOnExit();
		try {
			Etch etch = new Etch(data, config);
			etch.temporary = Constants.ETCH_DELETE_TEMP_ON_EXIT;
			return etch;
		} catch (IOException | RuntimeException | Error e) {
			if (!data.delete())
				data.deleteOnExit();
			throw e;
		}
	}

	/**
	 * Create an Etch instance using the specified file
	 * 
	 * @param file File with which to create Etch instance
	 * @return The new Etch instance
	 * @throws IOException If an IO error occurs
	 */
	public static Etch create(File file) throws IOException {
		return new Etch(file);
	}

	/**
	 * Create or open an Etch instance using compiled configuration. Configuration
	 * selects the format for a new file. An existing file's header remains
	 * authoritative for its version, cipher, index policy and public-key hint.
	 *
	 * @param file   File with which to create the Etch instance
	 * @param config compiled Etch configuration
	 * @return Etch instance
	 * @throws IOException If an IO error occurs
	 */
	public static Etch create(File file, EtchConfig config) throws IOException {
		if (config == null)
			throw new IllegalArgumentException("Etch config cannot be null");
		// Resolve before creating a new encrypted target. A blocking prompt or key
		// lookup may therefore fail without leaving even an empty Etch file behind.
		if (!file.exists() && (config.getCipherMode() != EtchConfig.CipherMode.NONE)) {
			byte[] masterKey = config.resolveKey(config.getPublicKeyHint());
			return new Etch(file, config, masterKey);
		}
		return new Etch(file, config);
	}

	static EtchConfig resolveExistingConfig(AEtchHeader resolvedHeader, EtchConfig requestedConfig)
			throws IOException {
		short fileVersion = resolvedHeader.version();
		EtchConfig basis;
		if (requestedConfig==null) {
			basis=EtchConfig.create(fileVersion);
		} else {
			EtchConfig.MappingMode mapping=EtchFileMapperFactory.existingMapping(
					fileVersion,requestedConfig);
			basis=requestedConfig.forExistingFile(fileVersion,mapping);
		}
		if (!(resolvedHeader instanceof EtchV3Header v3Header)) {
			return basis;
		}

		EtchConfig.CipherMode fileCipher;
		try {
			fileCipher = EtchConfig.CipherMode.fromFileId(v3Header.cipherId());
		} catch (IllegalArgumentException e) {
			throw new IOException("Unsupported Etch v3 file cipher: " + v3Header.cipherId(), e);
		}
		AccountKey fileHint = v3Header.publicKeyHint();
		return basis.withV3FileOptions(fileCipher, v3Header.isIndexEncrypted(), fileHint);
	}

	static EtchFileCipher createFileCipher(AEtchHeader resolvedHeader, byte[] masterKey) throws IOException {
		if (!(resolvedHeader instanceof EtchV3Header v3Header))
			return null;
		return switch (v3Header.cipherId()) {
		case V3_CIPHER_NONE -> null;
		case V3_CIPHER_AES_256_CTR -> AES256CTREtchCipher.derive(masterKey, v3Header.fileSalt());
		case V3_CIPHER_CHACHA20 -> ChaCha20EtchCipher.derive(masterKey, v3Header.fileSalt());
		default -> throw new IOException("Unsupported Etch v3 file cipher: " + v3Header.cipherId());
		};
	}

	void readData(long position, byte[] destination, int offset, int length) throws IOException {
		mapper.read(position, destination, offset, length, dataCipher);
	}

	void writeHeader(long position, byte[] source, int offset, int length) throws IOException {
		mapper.write(position, source, offset, length, null);
	}

	long appendHeader(byte[] source, int offset, int length) throws IOException {
		return mapper.append(source, offset, length, 1, null);
	}

	void force() throws IOException {
		mapper.force();
	}

	void forceHeader(long position, int length) throws IOException {
		mapper.forceRange(position, length);
	}

	/**
	 * Writes a key / value pair to the immutable store.
	 *
	 * CONCURRENCY: Hold a lock for a single writer
	 *
	 * @param key   A key value (typically the Hash)
	 * @param value Value data to associate with the key
	 * @return Ref carrying the flags the store records for the key after the write
	 * @throws IOException If an IO error occurs
	 */
	public synchronized <T extends ACell> Ref<T> write(AArrayBlob key, Ref<T> value) throws IOException {
		return write(key, 0, value, indexStart);
	}

	// Publishes the v3 OPEN marker before the first change after a clean checkpoint.
	// Every helper that changes file bytes calls this just before its change, and the
	// root setter calls it when the root differs, so a write or root store that changes
	// nothing leaves a clean checkpoint clean and a kill then needs no repair. A failed
	// transition throws before any byte has changed.
	private void prepareMutation() throws IOException {
		if (!requiresOpenTransition)
			return;
		header.prepareMutation(this);
		requiresOpenTransition = false;
	}

	private <T extends ACell> Ref<T> write(AArrayBlob key, int level, Ref<T> ref, long indexPosition)
			throws IOException {
		if (level >= MAX_LEVEL) {
			throw new Error("Max Level exceeded for key: " + key);
		}

		int isize = indexSize(level);
		int mask = isize - 1;
		final int digit = EtchConstants.indexDigit(key, level);

		long slotValue = readSlot(indexPosition, digit);
		long type = slotType(slotValue);

		if (slotValue == 0L) {
			// empty location, so simply write new value
			return writeNewData(indexPosition, digit, key, ref, POINTER_PLAIN);

		} else if (type == POINTER_INDEX) {
			// recursively check next level of index
			long newIndexPosition = rawPointer(slotValue); // clear high bits
			return write(key, level + 1, ref, newIndexPosition);

		} else if (type == POINTER_PLAIN) {
			// existing data pointer (non-zero)
			// check if we have the same value first, otherwise need to resolve conflict
			// This should have the current (potential collision) key in writeScratch
			if (checkMatchingKey(key, slotValue)) {
				return updateInPlace(slotValue, ref);
			}

			// we need to check the next slot position to see if we can extend to a chain
			int nextDigit = (digit + 1) % isize;
			long nextSlotValue = readSlot(indexPosition, nextDigit);

			// if next slot is empty, we can make a chain!
			if (buildChains && (nextSlotValue == 0L)) {
				// Complete the new record before exposing any index transition.
				long newDataPointer = appendData(key, ref);

				// A continuation slot after the empty one is stale: clear it so the
				// new chain cannot absorb it.
				clearStaleChain(indexPosition, (nextDigit + 1) & mask, mask);

				// Publish a valid one-entry chain, then its continuation. A reader
				// may observe either the old plain slot, the one-entry chain or the
				// completed two-entry chain, all of which are structurally valid.
				writeSlot(indexPosition, digit, slotValue | POINTER_START);
				writeSlot(indexPosition, nextDigit, newDataPointer | POINTER_CHAIN);

				return ref;
			}

			// have collision, so create new index node including the existing pointer
			int nextLevel = level + 1;
			// Note: temp should contain key from checkMatchingKey!
			byte[] temp = writeScratch;
			int nextDigitOfCollided = EtchConstants.indexDigit(Blob.wrap(temp, 0, KEY_SIZE), nextLevel);
			long newIndexPosition = appendLeafIndex(nextLevel, nextDigitOfCollided, slotValue);

			// put index pointer into this index block, setting flags for index node
			writeSlot(indexPosition, digit, newIndexPosition | POINTER_INDEX);

			// recursively write this key
			return write(key, nextLevel, ref, newIndexPosition);
		} else if (type == POINTER_START) {
			// first check if the start pointer is the right value. if so, just update in
			// place
			if (checkMatchingKey(key, slotValue)) {
				return updateInPlace(slotValue, ref);
			}

			// now scan slots, looking for either the right value or an empty space
			int i = 1;
			while (i < isize) {
				int ix = (digit + i) & mask;
				slotValue = readSlot(indexPosition, ix);

				// If we reach an empty location, write a chain continuation. A
				// continuation slot after it is stale: clear it so the chain cannot
				// absorb it.
				if (slotValue == 0L) {
					clearStaleChain(indexPosition, (ix + 1) & mask, mask);
					return writeNewData(indexPosition, ix, key, ref, POINTER_CHAIN);
				}

				// if we are not in a chain, we have reached the maximum chain length. Exit loop
				// and compress.
				if (slotType(slotValue) != POINTER_CHAIN)
					break;

				// if we found the key itself, return since already stored.
				if (checkMatchingKey(key, slotValue)) {
					return updateInPlace(slotValue, ref);
				}

				i++;
			}

			// we now need to collapse the chain to next level, since it cannot be extended.
			int nextLevel = level + 1;
			// System.out.println("Compressing chain, offset="+keyOffset+" chain
			// length="+i+" with key "+key+ " indexDat= "+readBlob(indexPosition,2048));

			// first we build a new next level index block, containing our new data
			long newDataPointer = appendData(key, ref);
			int nextDigit = EtchConstants.indexDigit(key, nextLevel);
			long newIndexPos = appendLeafIndex(nextLevel, nextDigit, newDataPointer);

			// for each element in chain, rewrite existing data to new index block. i is the
			// length of chain
			for (int j = 0; j < i; j++) {
				int movingDigit = (digit + j) & mask;
				long movingSlotValue = readSlot(indexPosition, movingDigit);
				long dp = rawPointer(movingSlotValue); // just the raw pointer
				rewriteExistingData(newIndexPos, nextLevel, dp);
			}

			// publish the complete new index block BEFORE clearing the old chain:
			// lock-free readers then see either the intact chain or the new block.
			// Cut off part-way, the uncleared rest is a stale run (see below).
			writeSlot(indexPosition, digit, newIndexPos | POINTER_INDEX);
			for (int j = 1; j < i; j++) {
				writeSlot(indexPosition, (digit + j) & mask, 0L); // clear the old chain
			}
			return ref;
		} else if (type == POINTER_CHAIN) {
			// Walk back over continuation slots to the start of this chain.
			int chainStartDigit = (digit - 1) & mask;
			long startSlot = readSlot(indexPosition, chainStartDigit);
			while (slotType(startSlot) == POINTER_CHAIN) {
				chainStartDigit = (chainStartDigit - 1) & mask;
				if (chainStartDigit == digit)
					throw new Error("Infinite chain?");
				startSlot = readSlot(indexPosition, chainStartDigit);
			}
			if (slotType(startSlot) != POINTER_START) {
				// A stale run: continuation slots with no start before them. A
				// collapse publishes its child index before clearing the old chain,
				// so one cut off part-way leaves the rest of the chain behind, and
				// every entry in it is already in that child. Readers never follow
				// a stale run, and writers never extend a chain into one, so it is
				// safe to clear it and use the slot.
				clearStaleChain(indexPosition, (chainStartDigit + 1) & mask, mask);
				return writeNewData(indexPosition, digit, key, ref, POINTER_PLAIN);
			}

			int chainEndDigit = (digit + 1) & mask;
			while (chainEndDigit != digit) {
				long candidate = readSlot(indexPosition, chainEndDigit);
				if (slotType(candidate) != POINTER_CHAIN)
					break;
				chainEndDigit = (chainEndDigit + 1) & mask;
			}
			if (chainEndDigit == digit)
				throw new Error("Infinite chain?");
			int nextLevel = level + 1;

			int n = (chainStartDigit == chainEndDigit) ? isize : (chainEndDigit - chainStartDigit) & mask;
			long newIndexPos = appendNewIndexBlock(nextLevel);
			for (int j = 0; j < n; j++) {
				int movingDigit = (chainStartDigit + j) & mask;
				long movingSlotValue = readSlot(indexPosition, movingDigit);
				long dp = rawPointer(movingSlotValue); // just the raw pointer
				rewriteExistingData(newIndexPos, nextLevel, dp);
			}

			// publish the complete new index block BEFORE clearing the old chain:
			// lock-free readers then see either the intact chain or the new block.
			// Cut off part-way, the uncleared rest is a stale run.
			writeSlot(indexPosition, chainStartDigit, newIndexPos | POINTER_INDEX);
			for (int j = 1; j < n; j++) {
				writeSlot(indexPosition, (chainStartDigit + j) & mask, 0L); // clear the old chain
			}

			// write to the current slot
			return writeNewData(indexPosition, digit, key, ref, POINTER_PLAIN);
		} else {
			throw new Error("Unexpected type: " + type);
		}
	}

	/**
	 * Clears the continuation slots from a digit up to the first slot that is not
	 * one. The caller guarantees such a slot exists.
	 */
	private void clearStaleChain(long indexPosition, int digit, int mask) throws IOException {
		// Clearing from the front keeps any remainder stale if this is cut off too.
		while (slotType(readSlot(indexPosition, digit)) == POINTER_CHAIN) {
			writeSlot(indexPosition, digit, 0L);
			digit = (digit + 1) & mask;
		}
	}

	/**
	 * Writes and existing data pointer into an index block. Existing data assumed
	 * to be unique, so we don't check for key clashes.
	 *
	 * We also don't do chaining, assume clashes unlikely, and that the block given
	 * has no existing chains. This is because the only time this gets called is
	 * when unwinding an existing chain.
	 *
	 * @param indexPosition Position of index Block
	 * @param level         Level in Etch database
	 * @param dp            Raw data pointer
	 * @throws IOException
	 */
	private void rewriteExistingData(long indexPosition, int level, long dp) throws IOException {
		rewriteExistingData(indexPosition, level, dp, readValueKey(dp));
	}

	private void rewriteExistingData(long indexPosition, int level, long dp, AArrayBlob key) throws IOException {
		// index into existing key data to get current digit
		int digit = EtchConstants.indexDigit(key, level);

		long currentSlot = readSlot(indexPosition, digit);
		long type = currentSlot & POINTER_TYPE_MASK;
		if (currentSlot == 0L) {
			writeSlot(indexPosition, digit, dp);
		} else if (type == POINTER_INDEX) {
			// Write into the new index block (presumably recently created)
			rewriteExistingData(rawPointer(currentSlot), level + 1, dp, key);
		} else if (type == POINTER_PLAIN) {
			int newLevel = level + 1;

			// expand to a new index block for collision
			long newIndexPosition = appendNewIndexBlock(newLevel);
			rewriteExistingData(newIndexPosition, newLevel, currentSlot);
			rewriteExistingData(newIndexPosition, newLevel, dp, key);
			writeSlot(indexPosition, digit, newIndexPosition | POINTER_INDEX);
		} else {
			throw new Error("Unexpected type while rewriting existing data: " + type);
		}
	}

	/**
	 * Reads a blob of the specified length from storage
	 * 
	 * @param pointer
	 * @param length
	 * @return
	 * @throws IOException
	 */
	Blob readBlob(long pointer, int length) throws IOException {
		byte[] bs = new byte[length];
		readData(rawPointer(pointer), bs, 0, length);
		return Blob.wrap(bs);
	}

	public Hash readValueKey(long ptr) throws IOException {
		byte[] bs = new byte[KEY_SIZE];
		readData(rawPointer(ptr), bs, 0, KEY_SIZE);
		return Hash.wrap(bs);
	}

	/**
	 * Gets the type of a slot, given the slot value
	 * 
	 * @param slotValue
	 * @return
	 */
	private long slotType(long slotValue) {
		return slotValue & POINTER_TYPE_MASK;
	}

	/**
	 * Close all files resources with this Etch store, including writing the final
	 * data length.
	 */
	void close() {
		try { closeChecked(); }
		catch (IOException e) {
			LOG.log(System.Logger.Level.WARNING, "Etch close did not complete cleanly for " + fileName
					+ "; treat the file as dirty (v3 requires explicit recovery open)", e);
		}
	}

	/** Closes all resources, reporting finalisation failures to durable exporters. */
	void closeChecked() throws IOException {
		synchronized (this) {
			if (closeStarted)
				return;
			closeStarted = true;
			Runnable hook=shutdownHook;
			shutdownHook=null;
			if (hook!=null) Shutdown.removeHook(Shutdown.ETCH,hook);
			// Every step runs, so an Error finalising the header still releases the file and its lock
			Cleanup cleanup=new Cleanup();
			if (header != null) cleanup.run(() -> header.close(this));
			cleanup.run(mapper::close);
			if (data != null) cleanup.run(data::close);
			cleanup.run(() -> destroyCiphers(dataCipher,indexCipher));
			try {
				cleanup.finish(Exception.class);
			} catch (Exception e) {
				throw new IOException("Etch close failed: " + fileName, e);
			}
		}
	}

	static void destroyCiphers(EtchFileCipher dataCipher,
			EtchFileCipher indexCipher) {
		if (dataCipher!=null) dataCipher.destroy();
		if ((indexCipher!=null)&&(indexCipher!=dataCipher)) indexCipher.destroy();
	}

	/**
	 * @return Current data size in bytes
	 */
	public long getDataLength() {
		return mapper.length();
	}

	boolean isEncrypted() {
		return dataCipher != null;
	}

	boolean isIndexEncrypted() {
		return indexCipher != null;
	}

	boolean isCryptoDestroyed() {
		return ((dataCipher==null)||dataCipher.isDestroyed())
				&&((indexCipher==null)||indexCipher.isDestroyed());
	}

	boolean hasShutdownHook() {
		return shutdownHook!=null;
	}

	/**
	 * Writes the data length field for the Etch file. S
	 * 
	 * @throws IOException
	 */
	protected void writeDataLength() throws IOException {
		header.writeDataLength(this);
	}

	/**
	 * Gets the Etch version associated with this file
	 * 
	 * @return Return Etch version number
	 */
	public short getVersion() {
		return version;
	}

	/**
	 * Gets the compiled configuration used to construct this Etch instance.
	 */
	public EtchConfig getConfig() {
		return config;
	}

	long getIndexStart() {
		return indexStart;
	}

	/**
	 * Gets the active file-mapping implementation name for diagnostics and
	 * performance reporting.
	 *
	 * @return mapper implementation name
	 */
	public String getMappingImplementation() {
		return mapper.implementationName();
	}

	/**
	 * Gets the raw pointer for, given the slot value (clears high bits)
	 * 
	 * @param slotValue Value in slot
	 * @return Pointer extracted from slot value
	 */
	public long rawPointer(long slotValue) {
		return slotValue & ~POINTER_TYPE_MASK;
	}

	/**
	 * Checks if the key matches the data at the specified data pointer position
	 * 
	 * @param key
	 * @param dataPointer Pointer to data. Type bits in MSBs will be ignored.
	 * @return true if key matches at given data position
	 * @throws IOException
	 */
	private boolean checkMatchingKey(AArrayBlob key, long dataPointer) throws IOException {
		long dataPosition = rawPointer(dataPointer);
		byte[] temp = writeScratch;
		readData(dataPosition, temp, 0, KEY_SIZE);
		if (key.equalsBytes(temp, 0)) {
			// key already in store matching at this data position
			return true;
		}
		return false;
	}

	/**
	 * Appends a leaf index block including exactly one data pointer, at the
	 * specified digit position. WARNING: Overwrites temp array!
	 * 
	 * @param digit       Digit position for the data pointer to be stored at
	 *                    (0..255, high bits ignored)
	 * @param dataPointer Single data pointer to include in new index block
	 * @return the position of the new index block
	 * @throws IOException
	 */
	private long appendLeafIndex(int level, int digit, long dataPointer) throws IOException {
		assert (level > 0);
		int isize = indexSize(level);
		int mask = isize - 1;
		int indexBlockLength = POINTER_SIZE * isize;
		digit = digit & mask;

		byte[] temp = writeScratch;
		Arrays.fill(temp, 0, indexBlockLength, (byte) 0x00);

		int ix = POINTER_SIZE * digit; // compute position in block. note: should be already masked above
		Utils.writeLong(temp, ix, dataPointer); // single node
		prepareMutation();
		return mapper.append(temp, 0, indexBlockLength, POINTER_SIZE, indexCipher);
	}

	/**
	 * Reads a Blob from the database, returning null if not found
	 * 
	 * @param key Key to read from Store
	 * @return Blob containing the data, or null if not found
	 * @throws IOException If an IO error occurs
	 */
	public <T extends ACell> RefSoft<T> read(AArrayBlob key) throws IOException {
		return read(key, store);
	}

	/** Reads through a particular live view, including retained legacy files. */
	<T extends ACell> RefSoft<T> read(AArrayBlob key, AStore reader) throws IOException {
		Counters.etchRead++;
		RefSoft<T> result = readAtIndex(key, 0, indexStart, reader);
		if (result == null) {
			Counters.etchMiss++;
		}
		return result;
	}

	/**
	 * Reads a Cell from the specified location in an Etch file. WARNING: does not
	 * perform any validation
	 * 
	 * @param <T> Type of Cell expected
	 * @param ptr Pointer offset into Etch file. Type flags are ignored.
	 * @return Cell value (may be null)
	 * @throws IOException In event of IO Error
	 */
	@SuppressWarnings("unchecked")
	public <T extends ACell> T readCell(long ptr) throws IOException {
		ptr = rawPointer(ptr);
		return (T) (read(null, ptr).getValue());
	}

	/**
	 * Reads and validates a Ref at a data pointer.
	 * 
	 * @param <T>
	 * @param key     Desired key for lookup
	 * @param pointer Data position pointer in etch file
	 * @return Valid Ref for this store, or null if not found
	 * @throws IOException
	 */
	public <T extends ACell> RefSoft<T> read(AArrayBlob key, long pointer) throws IOException {
		return read(key, pointer, store);
	}

	<T extends ACell> RefSoft<T> read(AArrayBlob key, long pointer, AStore reader) throws IOException {
		long recordPosition = rawPointer(pointer);
		long readPosition = recordPosition;
		int headerOffset = KEY_SIZE;
		if ((key != null) && (dataCipher == null)) {
			int keyLength = Math.toIntExact(key.count());
			if (!mapper.matches(recordPosition, key.getInternalArray(), key.getInternalOffset(), keyLength))
				return null;
			readPosition = Math.addExact(recordPosition, KEY_SIZE);
			headerOffset = 0;
		}
		int headerLength = headerOffset + LABEL_SIZE + ENCODING_LENGTH_SIZE;
		byte[] recordHeader = new byte[headerLength];
		mapper.read(readPosition, recordHeader, 0, headerLength, dataCipher);
		if (headerOffset == KEY_SIZE) {
			if (key == null) {
				key = Hash.wrap(recordHeader, 0);
			} else if (!key.equalsBytes(recordHeader, 0)) {
				return null;
			}
		}

		int encodingLength = Utils.readShort(recordHeader, headerOffset + LABEL_SIZE);
		if (encodingLength <= 0) {
			throw new EtchCorruptionError("Invalid Etch encoding length: first=" + Utils.toHexString(readPosition)
					+ " second=" + Utils.toHexString(encodingLength) + " dataLength="
					+ Utils.toHexString(mapper.length()) + " file=" + fileName);
		}
		long encodingPosition = Math.addExact(readPosition, headerLength);
		byte[] encodingBytes = new byte[encodingLength];
		mapper.read(encodingPosition, encodingBytes, 0, encodingLength, dataCipher);

		// get flags byte
		byte flagByte = recordHeader[headerOffset];

		// Get memory size
		long memorySize = Utils.readLong(recordHeader, headerOffset + Byte.BYTES, Long.BYTES);

		// get Data length
		int length = encodingBytes.length;
		Blob encoding = Blob.wrap(encodingBytes);
		try {
			// Trust the store: the key is the content hash of the encoding, so decoding
			// takes it instead of hashing the bytes again. EtchRecordVerifier checks
			// records against their keys when asked.
			// The key becomes the content hash of the encoding attached to the decoded cell,
			// which may be a JVM-wide cached instance (small integers, booleans, empty
			// collections). Stored keys are content hashes; a record written under any other
			// key, as only a test can, would give that shared cell a wrong hash JVM-wide.
			Hash hash = Hash.wrap(key);
			encoding.attachContentHash(hash);
			// The reader's cache is not consulted or filled here: a store read has already
			// missed it and caches the ref created below, and other reads (GC, status
			// checks) must not leave a direct ref where the store's own belongs.
			T cell = reader.decodeStored(encoding);

			if (memorySize > 0) {
				// need to attach memory size for cell
				cell.attachMemorySize(memorySize);
			}

			RefSoft<T> ref = RefSoft.create(reader, cell, (int) flagByte);
			cell.attachRef(ref);

			return ref;
		} catch (BadFormatException e) {
			throw new Error("Failed to read data in etch store: " + encoding.toHexString() + " flags = "
					+ Utils.toHexString(flagByte) + " length =" + length + " pointer = " + Utils.toHexString(pointer)
					+ " memorySize=" + memorySize, e);
		}
	}

	/**
	 * Flushes any changes to persistent storage.
	 * 
	 * @throws IOException If an IO error occurs
	 */
	public synchronized void flush() throws IOException {
		header.writeDataLength(this);
		// A v3 sync publishes a clean checkpoint, and one that fails after writing
		// its header copy may still have published it. Either way the next mutation
		// must first publish OPEN, even when this Etch instance created the file.
		requiresOpenTransition = header instanceof EtchV3Header;
		header.sync(this);
	}

	/**
	 * Gets the slot value at the specified digit position in an index block.
	 * Doesn't affect temp array.
	 * 
	 * @param indexPosition Position of index block
	 * @param digit         Position of slot within index block
	 * @return Pointer value (including type bits in MSBs)
	 * @throws IOException In case of IO Error
	 */
	public long readSlot(long indexPosition, int digit) throws IOException {
		long pointerIndex = indexPosition + POINTER_SIZE * digit;
		return mapper.readLongAcquire(pointerIndex, indexCipher);
	}

	/**
	 * Creates and writes a new data pointer at the specified position, storing the
	 * key/value and applying the specified type to the pointer stored in the slot
	 *
	 * @param position Position to write the data pointer
	 * @param key      Key for the data
	 * @param value    Value of the data
	 * @return
	 * @throws IOException
	 */
	private <T extends ACell> Ref<T> writeNewData(long indexPosition, int digit, AArrayBlob key, Ref<T> value,
			long type) throws IOException {
		long newDataPointer = appendData(key, value) | type;
		writeSlot(indexPosition, digit, newDataPointer);
		return value;
	}

	/**
	 * Updates a Ref in place at the specified position. Assumes data not changed.
	 *
	 * @param position Slot value containing position in storage file
	 * @param ref Ref whose flags are merged into the entry's
	 * @return Ref carrying the flags the entry records after the merge
	 * @throws IOException In case of IO error
	 */
	private <T extends ACell> Ref<T> updateInPlace(long position, Ref<T> ref) throws IOException {
		// ensure we have a raw position
		position = rawPointer(position);

		long labelPosition = position + KEY_SIZE;

		// Get current stored values
		byte[] label = writeScratch;
		readData(labelPosition, label, 0, LABEL_SIZE);
		int currentFlags = label[0];
		int newFlags = Ref.mergeFlags(currentFlags, ref.getFlags()); // idempotent flag merge

		long currentSize = Utils.readLong(label, Byte.BYTES, Long.BYTES);

		// Nothing to write, but the caller's flags may claim less than the entry records
		if (currentFlags == newFlags)
			return (ref.getFlags() == newFlags) ? ref : ref.withFlags(newFlags);

		// We have a status change, need to increase status of store
		label[0] = (byte) newFlags;

		// maybe update size, if not already persisted
		if ((currentSize == 0L) && ((newFlags & Ref.STATUS_MASK) >= Ref.PERSISTED)) {
			Utils.writeLong(label, Byte.BYTES, ref.getValue().getMemorySize());
		}
		prepareMutation();
		mapper.write(labelPosition, label, 0, LABEL_SIZE, dataCipher);

		return ref.withFlags(newFlags); // reflect merged flags
	}

	/**
	 * Writes a slot value to an index block.
	 *
	 * @param indexPosition
	 * @param digit         Digit radix position in index block
	 * @param slotValue
	 * @throws IOException
	 */
	private void writeSlot(long indexPosition, int digit, long slotValue) throws IOException {
		long position = indexPosition + digit * POINTER_SIZE;
		prepareMutation();
		mapper.writeLongRelease(position, slotValue, indexCipher);
	}

	/**
	 * Visits all index blocks in this Etch file.
	 *
	 * WARNING: inherently racy under concurrent writes. Writes restructure the
	 * index in place (chain collapses, slot repointing, new index blocks), so a
	 * concurrent visit may miss entries or visit them twice. Only use on a store
	 * that is not undergoing any writes.
	 *
	 * @param v Visitor to apply to each index block
	 * @throws IOException in case of IO error
	 */
	public void visitIndex(IEtchIndexVisitor v) throws IOException {
		int[] bs = new int[32];
		visitIndex(v, bs, 0, indexStart);
	}

	private void visitIndex(IEtchIndexVisitor v, int[] digits, int level, long indexPointer) throws IOException {
		v.visit(this, level, digits, indexPointer);
		int n = indexSize(level);
		for (int i = 0; i < n; i++) {
			long slot = readSlot(indexPointer, i);
			if ((slot & POINTER_TYPE_MASK) == POINTER_INDEX) {
				digits[level] = i;
				visitIndex(v, digits, level + 1, rawPointer(slot));
			}
		}
	}

	/**
	 * Finds and reads a data block from the given offset into the key.
	 * 
	 * @param key           Key value
	 * @param level         Level in Etch index (0 = top level)
	 * @param indexPosition offset of the current index block
	 * @return decoded reference, or {@code null} if not found
	 * @throws IOException
	 */
	private <T extends ACell> RefSoft<T> readAtIndex(AArrayBlob key, int level, long indexPosition, AStore reader) throws IOException {
		if (level >= MAX_LEVEL) {
			throw new Error("Etch index level exceeded for key: " + key);
		}
		int isize = indexSize(level);
		int mask = isize - 1;
		int digit = EtchConstants.indexDigit(key, level);
		long slotValue = readSlot(indexPosition, digit);

		long type = (slotValue & POINTER_TYPE_MASK);
		if (slotValue == 0) {
			// Empty slot i.e. not found
			return null;
		} else if (type == POINTER_INDEX) {
			// recursively check next index node
			long newIndexPosition = rawPointer(slotValue);
			return readAtIndex(key, level + 1, newIndexPosition, reader);
		} else if (type == POINTER_PLAIN) {
			return read(key, slotValue, reader);
		} else if (type == POINTER_CHAIN) {
			// continuation of chain from some previous index, therefore key can't be
			// present
			return null;
		} else if (type == POINTER_START) {
			// Optimistic lock-free chain scan. A concurrent collapse publishes its
			// new index block into the start slot BEFORE clearing chain entries, so
			// on a miss we revalidate the start slot and retry if it changed. Slot
			// transitions are one-way (PLAIN -> START -> INDEX), bounding retries.
			long startValue = slotValue;
			int i = 0;
			while (i < isize) {
				long ptr = slotValue & (~POINTER_TYPE_MASK);
				RefSoft<T> result = read(key, ptr, reader);
				if (result != null)
					return result;

				i++; // advance to next position
				slotValue = readSlot(indexPosition, (digit + i) & mask);
				type = (slotValue & POINTER_TYPE_MASK);
				if (!(type == POINTER_CHAIN))
					break; // reached end of chain
			}
			if (readSlot(indexPosition, digit) != startValue) {
				// chain restructured during our scan: retry at this position
				return readAtIndex(key, level, indexPosition, reader);
			}
			return null;
		} else {
			throw new Error("Shouldn't be possible!");
		}
	}

	/**
	 * Gets the radix index digit for the specified level
	 * 
	 * @param key   Blob key for index
	 * @param level Level of Etch store index to get digit for
	 * @return
	 */
	/**
	 * Gets the index block size for a given level
	 * 
	 * @param level Level of index block in Etch store
	 * @return Index block size as number of entries
	 */
	public int indexSize(int level) {
		return EtchConstants.indexSize(level);
	}

	/**
	 * Append a new index block to the store file. The new Index block will be
	 * initially empty, i.e. filled completely with zeros. WARNING: Overwrites temp
	 * array!
	 * 
	 * @return The location of the newly added index block.
	 * @throws IOException
	 */
	long appendNewIndexBlock(int level) throws IOException {
		if (level >= MAX_LEVEL) {
			// Invalid level! Prepare to output error
			throw new Error("Overflowing key size - key collision?");
		}

		int isize = indexSize(level);
		int sizeBytes = isize * POINTER_SIZE;

		// The v1 root deliberately starts at byte 44; all child indexes are aligned.
		int alignment = (level == 0) ? 1 : POINTER_SIZE;
		prepareMutation();
		return mapper.appendZeros(sizeBytes, alignment, indexCipher);
	}

	/**
	 * Appends a new key / value data block. Returns a pointer to the data with
	 * cleared type bits.
	 *
	 * @param key The key to include in the data block
	 * @param a   the Blob representing the new data value
	 * @return The position of the new data block
	 * @throws IOException
	 */
	private long appendData(AArrayBlob key, Ref<?> ref) throws IOException {
		assert (key.count() == KEY_SIZE);
		Counters.etchWrite++;

		// Get relevant values for writing
		// probably need to call these first, might move mbb position?
		ACell cell = ref.getValue();
		Blob encoding = cell.getEncoding();
		int status = ref.getStatus();

		long memorySize = 0L;
		if (status >= Ref.PERSISTED) {
			memorySize = cell.getMemorySize();
		}

		short length = Utils.checkedShort(encoding.count());
		if (length == 0) {
			// Blob b=cell.createEncoding();
			throw new Error("Etch trying to write zero length encoding for: " + Utils.getClassName(cell));
		}

		byte[] recordHeader = writeScratch;
		int flags = ref.flagsWithStatus(Math.max(ref.getStatus(), Ref.STORED));
		recordHeader[0] = (byte) flags; // currently all flags fit in one byte
		Utils.writeLong(recordHeader, Byte.BYTES, memorySize);
		Utils.writeShort(recordHeader, LABEL_SIZE, length);

		prepareMutation();
		return mapper.append(key, recordHeader, LABEL_SIZE + ENCODING_LENGTH_SIZE, encoding, dataCipher);
	}

	public File getFile() {
		return file;
	}

	/** @return whether this file, and every file collection creates beside it, is deleted on exit */
	boolean isTemporary() {
		return temporary;
	}

	public String getFileName() {
		return fileName;
	}

	public synchronized Hash getRootHash() throws IOException {
		return header.getRootHash();
	}

	/**
	 * Writes the root data hash to the Store. Writing the hash already recorded
	 * changes nothing: a clean checkpoint stays clean.
	 *
	 * @param h Hash value to write
	 * @throws IOException If IO Error occurs
	 */
	public synchronized void setRootHash(Hash h) throws IOException {
		if (h.equals(header.getRootHash())) return;
		prepareMutation();
		header.setRootHash(this, h);
	}

	void setStore(EtchStore etchStore) {
		this.store = etchStore;
	}

	/**
	 * Gets the type code for an index slot value
	 * 
	 * @param slot Raw slot value
	 * @return Type code
	 */
	long extractType(long slot) {
		return slot & POINTER_TYPE_MASK;
	}

}
