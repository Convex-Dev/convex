package convex.peer;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import convex.api.Convex;
import convex.core.Result;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Address;
import convex.core.cvm.Keywords;
import convex.core.cvm.Peer;
import convex.core.cvm.State;
import convex.core.cvm.transactions.Invoke;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.Hash;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.prim.CVMLong;
import convex.core.init.Init;
import convex.core.lang.Reader;
import convex.core.store.MemoryStore;
import convex.core.util.FileUtils;
import convex.etch.EtchStore;
import convex.etch.EtchUtils;
import convex.etch.EtchVerifier;

/**
 * Headless tests for restoring a peer from CAD3 backups, peer-data maps, and Etch
 * store / GC snapshots (#851).
 */
public class PeerBackupRestoreTest {

	private static final AKeyPair KP = AKeyPair.createSeeded(91011);
	private static final AKeyPair OTHER_KP = AKeyPair.createSeeded(91012);
	private static final Address HERO = Init.GENESIS_ADDRESS;

	private static AMap<Keyword,ACell> backup() {
		return Peer.create(KP,Init.createState(List.of(KP.getAccountKey()))).toData();
	}

	@Test void backupMustIdentifyItsPeerBeforeAnyWrite() throws Exception {
		var data=backup();
		try (var target=new MemoryStore()) {
			var config=Map.<Keyword,Object>of(Keywords.STORE,target,Keywords.PORT,0);
			for (var invalid:List.of(data.dissoc(Keywords.KEY),data.assoc(Keywords.KEY,null),
					data.assoc(Keywords.KEY,CVMLong.ONE))) {
				assertThrows(LaunchException.class,() -> {
					try (var ignored=Server.fromPeerData(OTHER_KP,invalid,config)) {}
				});
				assertNull(target.getRootData());
			}
		}
	}

	@Test void occupiedSlotsIncludingNilAreNeverOverwritten() throws Exception {
		var data=backup();
		try (var target=EtchStore.createTemp("restore-occupied")) {
			var config=Map.<Keyword,Object>of(Keywords.STORE,target,Keywords.PORT,0);
			for (ACell value:new ACell[] {null,CVMLong.ONE,data}) {
				var root=Maps.of(KP.getAccountKey(),value);
				target.setRootData(root);
				assertThrows(LaunchException.class,() -> {
					try (var ignored=Server.fromPeerData(KP,data,config)) {}
				});
				assertEquals(root,target.getRootData());
			}
		}
	}

	@Test void restorePreservesOtherRootEntriesInCallerStore() throws Exception {
		try (var target=new MemoryStore()) {
			target.setRootData(Maps.of(OTHER_KP.getAccountKey(),CVMLong.ONE));
			try (var restored=Server.fromPeerData(KP,backup(),Map.of(Keywords.STORE,target,Keywords.PORT,0))) {
				AMap<ACell,ACell> root=target.getRootData();
				assertEquals(CVMLong.ONE,root.get(OTHER_KP.getAccountKey()));
				assertEquals(KP.getAccountKey(),restored.getPeerKey());
				assertTrue(root.containsKey(KP.getAccountKey()));
			}
		}
	}

	/** Runs a single-peer network, commits a state change, and exports a .cad3 backup while the store is open. */
	private record SeededPeer(Path backupFile, Hash genesisHash, Hash stateHash, long statePos) {}

	private SeededPeer createSeededPeer(Path etchPath, Path backupFile) throws Exception {
		State genesis = Init.createState(List.of(KP.getAccountKey()));
		Map<Keyword, Object> config = Maps.hashMapOf(
			Keywords.KEYPAIR, KP,
			Keywords.STATE, genesis,
			Keywords.STORE, etchPath.toAbsolutePath().toString(),
			Keywords.PORT, 0,
			Keywords.URL, null,
			Keywords.PERSIST, true
		);
		Peer peer;
		try (Server s = API.launchPeer(config);
				Convex c = Convex.connect(s, HERO, KP)) {
			Result tx = c.transactSync(Invoke.create(HERO, 1, "(def restored-sentinel 4242)"));
			assertFalse(tx.isError(), () -> "Seed tx failed: " + tx);
			peer = s.getPeer();
		}
		if (backupFile != null) {
			try (EtchStore store = EtchStore.create(etchPath.toFile())) {
				AMap<Keyword, ACell> peerData = Peer.getPeerData(store, KP.getAccountKey());
				assertNotNull(peerData);
				FileUtils.writeCAD3(backupFile, peerData);
			}
		}
		return new SeededPeer(backupFile, peer.getGenesisState().getHash(),
			peer.getConsensusState().getHash(), peer.getStatePosition());
	}

	private static Path newTempDir() throws Exception {
		Path dir = Files.createTempDirectory("peer-backup-restore-");
		dir.toFile().deleteOnExit();
		return dir;
	}

	private static void cleanupBestEffort(Path dir) {
		try (var stream = Files.walk(dir)) {
			stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
				if (!p.toFile().delete()) p.toFile().deleteOnExit();
			});
		} catch (Exception ignored) {
			// On Windows + MappedByteBuffer (JDK 21), Etch files release on JVM exit
		}
	}

	@Test
	void testRestoreFromCad3BackupToTempStore() throws Exception {
		Path dir = newTempDir();
		try {
		Path sourceEtch = dir.resolve("source.etch");
		Path backupFile = dir.resolve("peer-backup.cad3");
		SeededPeer seeded = createSeededPeer(sourceEtch, backupFile);
		assertFalse(EtchUtils.isEtchFile(backupFile), "CAD3 backup must not be detected as an Etch file");

		File tempFile;
		try (Server restored = Server.fromBackupFile(KP, backupFile, Map.of(Keywords.PORT, 0))) {
			assertEquals(seeded.genesisHash(), restored.getPeer().getGenesisState().getHash());
			assertEquals(seeded.stateHash(), restored.getPeer().getConsensusState().getHash());
			assertEquals(seeded.statePos(), restored.getPeer().getStatePosition());

			assertInstanceOf(EtchStore.class, restored.getStore());
			tempFile = ((EtchStore) restored.getStore()).getFile();

			try (Convex c = Convex.connect(restored, HERO, KP)) {
				Result q = c.querySync(Reader.read("restored-sentinel"), HERO);
				assertEquals(4242L, ((convex.core.data.prim.CVMLong) q.getValue()).longValue());

				Result tx2 = c.transactSync(Invoke.create(HERO, 2, "(def after-restore 99)"));
				assertFalse(tx2.isError(), () -> "Post-restore tx failed: " + tx2);
			}
		}
		assertNotNull(tempFile);
		} finally { cleanupBestEffort(dir); }
	}

	@Test
	void testRestoreFromCad3BackupToPersistentEtchStoreAndSurvivesGC() throws Exception {
		Path dir = newTempDir();
		try {
		Path sourceEtch = dir.resolve("source.etch");
		Path backupFile = dir.resolve("peer-backup.cad3");
		SeededPeer seeded = createSeededPeer(sourceEtch, backupFile);

		Path targetEtch = dir.resolve("restored.etch");
		try (Server restored = Server.fromBackupFile(KP, backupFile,
				Map.of(Keywords.STORE, targetEtch.toAbsolutePath().toString(), Keywords.PORT, 0))) {
			assertEquals(seeded.stateHash(), restored.getPeer().getConsensusState().getHash());

			// Root tree must already be persisted, flushed, and complete in the target Etch file
			EtchStore es = (EtchStore) restored.getStore();
			assertTrue(EtchVerifier.findMissing(es.getEtch(), es.getRootHash()).isEmpty(),
				"Restored Etch store should have no missing cells");
		}
		assertTrue(Files.isRegularFile(targetEtch), "Persistent target Etch file must survive server close");

		// Verify Etch GC succeeds cleanly on the restored store and preserves peer state
		Path gcBackup = dir.resolve("gc-snapshot.etch");
		try (EtchStore reopened = EtchStore.create(targetEtch.toFile())) {
			reopened.startGC();
			reopened.transferGC();
			try (EtchStore compacted = reopened.completeGC(gcBackup.toFile())) {
				assertTrue(EtchVerifier.findMissing(compacted.getEtch(), compacted.getRootHash()).isEmpty());
				Peer reloaded = Peer.restorePeer(compacted, KP, KP.getAccountKey());
				assertNotNull(reloaded);
				assertEquals(seeded.stateHash(), reloaded.getConsensusState().getHash());
			}
		}
		} finally { cleanupBestEffort(dir); }
	}

	@Test
	void testRestoreFromPeerDataRespectsCallerOwnedStore() throws Exception {
		Path dir = newTempDir();
		try {
		Path sourceEtch = dir.resolve("source.etch");
		Path backupFile = dir.resolve("peer-backup.cad3");
		SeededPeer seeded = createSeededPeer(sourceEtch, backupFile);

		try (EtchStore callerStore = EtchStore.create(dir.resolve("caller.etch").toFile())) {
			AMap<Keyword, ACell> peerData = FileUtils.loadCAD3(backupFile, callerStore);
			try (Server restored = Server.fromPeerData(KP, peerData,
					Map.of(Keywords.STORE, callerStore, Keywords.PORT, 0))) {
				assertEquals(seeded.genesisHash(), restored.getPeer().getGenesisState().getHash());
				assertEquals(seeded.stateHash(), restored.getPeer().getConsensusState().getHash());
			}
			// Caller-owned store must still be open and readable after Server.close()
			assertNotNull(callerStore.getRootHash());
			Peer stillThere = Peer.restorePeer(callerStore, KP, KP.getAccountKey());
			assertNotNull(stillThere);
			assertEquals(seeded.stateHash(), stillThere.getConsensusState().getHash());
		}
		} finally { cleanupBestEffort(dir); }
	}

	@Test
	void testRestoreFromEtchSnapshotNonDestructiveCopyAndDirectMount() throws Exception {
		Path dir = newTempDir();
		try {
		Path sourceEtch = dir.resolve("source.etch");
		SeededPeer seeded = createSeededPeer(sourceEtch, null);

		// Create a real Etch GC backup snapshot
		Path snapshot = dir.resolve("snapshot.etch");
		try (EtchStore st = EtchStore.create(sourceEtch.toFile())) {
			st.startGC();
			st.transferGC();
			try (EtchStore compacted = st.completeGC(snapshot.toFile())) {
				assertNotNull(compacted.getRootHash());
			}
		}
		assertTrue(EtchUtils.isEtchFile(snapshot), "Etch GC snapshot must be detected as an Etch file");

		Hash snapshotRootBefore;
		try (EtchStore check = EtchStore.create(snapshot.toFile())) {
			snapshotRootBefore = check.getRootHash();
		}

		// 1. Non-destructive restore from Etch snapshot into a separate target Etch store
		Path copyTarget = dir.resolve("copy-live.etch");
		try (Server restored = Server.fromBackupFile(KP, snapshot,
				Map.of(Keywords.STORE, copyTarget.toAbsolutePath().toString(), Keywords.PORT, 0));
				Convex c = Convex.connect(restored, HERO, KP)) {
			assertEquals(seeded.stateHash(), restored.getPeer().getConsensusState().getHash());
			Result tx = c.transactSync(Invoke.create(HERO, 2, "(def on-copy 1)"));
			assertFalse(tx.isError());
		}
		// Original snapshot must remain untouched
		try (EtchStore check = EtchStore.create(snapshot.toFile())) {
			assertEquals(snapshotRootBefore, check.getRootHash(), "Read-only Etch snapshot must not be modified");
		}

		// 2. Direct mount of the Etch snapshot (no separate :store specified)
		try (Server mounted = Server.fromBackupFile(KP, snapshot, Map.of(Keywords.PORT, 0));
				Convex c = Convex.connect(mounted, HERO, KP)) {
			assertEquals(seeded.genesisHash(), mounted.getPeer().getGenesisState().getHash());
			assertEquals(seeded.stateHash(), mounted.getPeer().getConsensusState().getHash());
			Result q = c.querySync(Reader.read("restored-sentinel"), HERO);
			assertEquals(4242L, ((convex.core.data.prim.CVMLong) q.getValue()).longValue());
		}
		} finally { cleanupBestEffort(dir); }
	}

	@Test
	void testRestoreRejectsWrongKeyCorruptFileAndExistingTargetData() throws Exception {
		Path dir = newTempDir();
		try {
		Path sourceEtch = dir.resolve("source.etch");
		Path backupFile = dir.resolve("peer-backup.cad3");
		createSeededPeer(sourceEtch, backupFile);

		// Wrong key on CAD3 backup -> must fail closed, never start fresh genesis
		LaunchException wrongKeyCad3 = assertThrows(LaunchException.class,
			() -> Server.fromBackupFile(OTHER_KP, backupFile, Map.of(Keywords.PORT, 0)));
		assertTrue(wrongKeyCad3.getMessage().toLowerCase().contains("mismatch"),
			"Expected key mismatch error, got: " + wrongKeyCad3.getMessage());

		// Wrong key on Etch snapshot -> must fail closed and leave snapshot intact
		Hash rootBefore;
		try (EtchStore st = EtchStore.create(sourceEtch.toFile())) {
			rootBefore = st.getRootHash();
		}
		assertThrows(LaunchException.class,
			() -> Server.fromBackupFile(OTHER_KP, sourceEtch, Map.of(Keywords.PORT, 0)));
		try (EtchStore st = EtchStore.create(sourceEtch.toFile())) {
			assertEquals(rootBefore, st.getRootHash(), "Failed restore must not modify Etch store root");
		}

		// Corrupt backup file -> must fail closed
		Path corrupt = dir.resolve("corrupt.cad3");
		Files.write(corrupt, "not a cad3 or etch file".getBytes(StandardCharsets.UTF_8));
		assertThrows(LaunchException.class,
			() -> Server.fromBackupFile(KP, corrupt, Map.of(Keywords.PORT, 0)));

		// Target Etch store that already contains peer data for KP -> must refuse to clobber
		LaunchException clobber = assertThrows(LaunchException.class,
			() -> Server.fromBackupFile(KP, backupFile,
				Map.of(Keywords.STORE, sourceEtch.toAbsolutePath().toString(), Keywords.PORT, 0)));
		assertTrue(clobber.getMessage().contains("already contains data"),
			"Expected clobber protection error, got: " + clobber.getMessage());
		} finally { cleanupBestEffort(dir); }
	}
}
