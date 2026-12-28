package convex.lattice.fs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Index;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.LatticeContext;
import convex.lattice.fs.impl.DLFSLocal;

/**
 * Tests for the split node structure: live children in POS_DIR, deletions recorded as
 * tombstones (name to deletion timestamp) in the optional POS_TOMBS index.
 */
public class DLFSTombstoneTest {
	private static void setTime(DLFSLocal fs, long timestamp) {
		fs.setClock(() -> CVMLong.create(timestamp));
	}

	/** A deletion competes with the directory entry, not with each descendant's clock. */
	@Test
	void newerOfflineDirectoryRestoresItsWholeTree() throws IOException {
		try (var fs = DLFS.create()) {
			setTime(fs, 1);
			Files.createDirectory(fs.getPath("/work"));
			setTime(fs, 10);
			Files.createFile(fs.getPath("/work/old"));
			var original = fs.getNode(fs.getRoot());
			try (var offline = fs.clone()) {
				setTime(fs, 19);
				Files.delete(fs.getPath("/work/old"));
				setTime(fs, 20);
				Files.delete(fs.getPath("/work"));
				var deleted = fs.getNode(fs.getRoot());

				setTime(offline, 30);
				Files.createFile(offline.getPath("/work/new"));
				var edited = offline.getNode(offline.getRoot());
				var merge = DLFSLattice.INSTANCE;
				assertEquals(deleted, merge.merge(original, deleted));
				assertEquals(deleted, merge.merge(deleted, original));
				assertEquals(edited, merge.merge(deleted, edited));
				assertEquals(edited, merge.merge(edited, deleted));

				// The offline version already contains everything in the original.
				// Check both groupings for all six orders, including a late deletion.
				var states = List.of(original, deleted, edited);
				for (int i = 0; i < 3; i++) {
					for (int j = 0; j < 3; j++) {
						if (i == j) continue;
						var a = states.get(i);
						var b = states.get(j);
						var c = states.get(3 - i - j);
						assertEquals(edited, merge.merge(merge.merge(a, b), c));
						assertEquals(edited, merge.merge(a, merge.merge(b, c)));
					}
				}
			}
		}
	}

	@Test
	void movingOntoADeletedNamePreservesChildrenAndTheirTombstones() throws IOException {
		try (var fs = DLFS.create()) {
			var source = fs.getPath("/source");
			var target = fs.getPath("/target");
			setTime(fs, 1);
			Files.createDirectory(source);
			Files.createDirectory(target);
			setTime(fs, 5);
			Files.createFile(source.resolve("keep"));
			Files.createFile(source.resolve("gone"));
			setTime(fs, 8);
			Files.delete(source.resolve("gone"));
			var tree = fs.getNode(source);
			setTime(fs, 20);
			Files.delete(target);
			var deleted = fs.getNode(fs.getRoot());
			assertEquals(CVMLong.create(20), DLFSNode.getTombstones(deleted).get(Strings.create("target")));

			setTime(fs, 30);
			Files.move(source, target, DLFSOption.RECURSIVE);
			var moved = fs.getNode(fs.getRoot());
			var restored = fs.getNode(target);
			assertEquals(CVMLong.create(30), DLFSNode.getUTime(restored));
			assertEquals(CVMLong.create(30), DLFSNode.getTombstones(moved).get(Strings.create("source")));
			assertSame(DLFSNode.getDirectoryEntries(tree), DLFSNode.getDirectoryEntries(restored));
			assertEquals(CVMLong.create(8), DLFSNode.getTombstones(restored).get(Strings.create("gone")));
			assertEquals(moved, DLFSLattice.INSTANCE.merge(deleted, moved));
			assertEquals(moved, DLFSLattice.INSTANCE.merge(moved, deleted));
		}
	}

	/** Extended directories retain null tombstone padding when there are no deletions. */
	@Test
	public void testCanonicalNodeShape() throws IOException {
		DLFSLocal fs = DLFS.create();
		setTime(fs,100);
		DLPath root = fs.getRoot();
		Path f = Files.createFile(root.resolve("f.txt"));

		// Namespace updates materialise mtime, with an empty tombstone slot.
		AVector<ACell> r0 = fs.getNode(root);
		assertEquals(6L, r0.count());
		assertTrue(DLFSNode.getTombstones(r0).isEmpty());

		// Delete records a tombstone with the deletion timestamp.
		setTime(fs,200);
		Files.delete(f);
		AVector<ACell> r1 = fs.getNode(root);
		assertEquals(6L, r1.count());
		var tombs = DLFSNode.getTombstones(r1);
		assertEquals(1L, tombs.count());
		assertEquals(CVMLong.create(200), tombs.get(Strings.create("f.txt")));
		assertTrue(DLFSNode.isEmpty(r1));        // no live children
		assertFalse(Files.exists(f));

		// Recreating clears the tombstone while retaining the modification time.
		setTime(fs,300);
		Files.createFile(root.resolve("f.txt"));
		AVector<ACell> r2 = fs.getNode(root);
		assertEquals(6L, r2.count());
		assertTrue(DLFSNode.getTombstones(r2).isEmpty());
		assertTrue(Files.exists(root.resolve("f.txt")));
	}

	/** A creation newer than a concurrent deletion wins after merge, on both replicas. */
	@Test
	public void testNewerCreateBeatsDelete() throws IOException {
		DLFSLocal a = DLFS.create();
		DLFSLocal b = DLFS.create();

		// A holds a fresh file created at t=200
		setTime(a,200);
		Files.write(a.getPath("/x"), new byte[] { 9 });

		// B created then deleted the same name earlier: it holds only a tombstone at t=100
		setTime(b,50);
		Files.write(b.getPath("/x"), new byte[] { 1 });
		setTime(b,100);
		Files.delete(b.getPath("/x"));

		a.replicate(b);
		b.replicate(a);

		// 200 > 100: the file survives on both, and the replicas converge
		assertTrue(Files.exists(a.getPath("/x")));
		assertTrue(Files.exists(b.getPath("/x")));
		assertEquals(a.getRootHash(), b.getRootHash());
	}

	/** A deletion newer than a concurrent creation wins after merge, on both replicas. */
	@Test
	public void testNewerDeleteBeatsCreate() throws IOException {
		DLFSLocal a = DLFS.create();
		DLFSLocal b = DLFS.create();

		// A holds a file created at t=100
		setTime(a,100);
		Files.write(a.getPath("/y"), new byte[] { 9 });

		// B deleted the name at t=200
		setTime(b,50);
		Files.write(b.getPath("/y"), new byte[] { 1 });
		setTime(b,200);
		Files.delete(b.getPath("/y"));

		a.replicate(b);
		b.replicate(a);

		// 200 > 100: the deletion wins on both, and the replicas converge
		assertFalse(Files.exists(a.getPath("/y")));
		assertFalse(Files.exists(b.getPath("/y")));
		assertEquals(a.getRootHash(), b.getRootHash());
	}

	/** Equal timestamps preserve the first/own state, whether live or deleted. */
	@Test
	public void testEqualTimestampLiveDeleteConflictFavoursOwn() {
		CVMLong timestamp=CVMLong.create(100);
		DLPath path=new DLPath(null,new AString[] {Strings.create("x")},false);
		AVector<ACell> live=DLFSNode.updateNode(DLFSNode.createDirectory(timestamp),path,
			DLFSNode.createEmptyFile(timestamp),timestamp);
		AVector<ACell> deleted=DLFSNode.deleteNode(live,path,timestamp);

		AVector<ACell> liveOwn=DLFSNode.merge(live,deleted);
		assertTrue(DLFSNode.getDirectoryEntries(liveOwn).containsKey(Strings.create("x")));
		assertTrue(DLFSNode.getTombstones(liveOwn).isEmpty());

		AVector<ACell> deletedOwn=DLFSNode.merge(deleted,live);
		assertFalse(DLFSNode.getDirectoryEntries(deletedOwn).containsKey(Strings.create("x")));
		assertEquals(timestamp,DLFSNode.getTombstones(deletedOwn).get(Strings.create("x")));
	}

	/** Distinct mutation timestamps converge, including directory modification times. */
	@Test
	public void testMergeConverges() throws IOException {
		DLFSLocal a = DLFS.create();
		DLFSLocal b = DLFS.create();

		setTime(a,10);
		Files.createDirectory(a.getPath("/d"));
		Files.write(a.getPath("/d/keep"), new byte[] { 1 });
		Files.write(a.getPath("/gone"), new byte[] { 2 });

		b.replicate(a); // both share the baseline

		setTime(a,20);
		Files.delete(a.getPath("/gone"));       // A deletes gone
		setTime(b,21);
		Files.write(b.getPath("/d/added"), new byte[] { 3 }); // B adds a file concurrently

		a.replicate(b);
		b.replicate(a);

		assertEquals(a.getRootHash(), b.getRootHash());
		assertFalse(Files.exists(a.getPath("/gone")));
		assertTrue(Files.exists(a.getPath("/d/keep")));
		assertTrue(Files.exists(a.getPath("/d/added")));
	}

	/**
	 * A malformed foreign node from an untrusted peer must not crash or corrupt the merge:
	 * the merge fails closed to {@code own} rather than throwing.
	 */
	@Test
	public void testMergeFailsSafeOnMalformedNode() {
		DLFSLattice lat = DLFSLattice.INSTANCE;

		// A valid own directory with one live child
		Index<AString, AVector<ACell>> ownEntries =
			Index.of(Strings.create("f"), DLFSNode.createEmptyFile(CVMLong.create(1)));
		AVector<ACell> own = Vectors.of(ownEntries, null, null, CVMLong.create(1));

		AVector<ACell> tooShort = Vectors.of(CVMLong.ZERO);                                        // missing slots
		AVector<ACell> badUtime = Vectors.of(Index.none(), null, null, Strings.create("nope"));    // POS_UTIME not a long
		AVector<ACell> badDir   = Vectors.of(Strings.create("x"), null, null, CVMLong.create(2));  // POS_DIR not an Index
		Index<AString, AVector<ACell>> badEntries =
			Index.of(Strings.create("f"), Vectors.of(Strings.create("x")));                        // malformed child node
		AVector<ACell> deepBad  = Vectors.of(badEntries, null, null, CVMLong.create(2));

		for (AVector<ACell> bad : List.of(tooShort, badUtime, badDir, deepBad)) {
			assertSame(own, lat.merge(own, bad), "malformed foreign node must be rejected, keeping own");
			assertSame(own, lat.merge((LatticeContext) null, own, bad), "context merge must also fail safe");
		}
	}

	@Test
	public void testFutureUpdatesAndTombstonesAreRejectedAtMergeFrontier() {
		DLFSLattice lattice=DLFSLattice.withClock(() -> CVMLong.create(1_000),30);
		AVector<ACell> own=DLFSNode.createDirectory(CVMLong.create(900));

		AVector<ACell> tooFar=DLFSNode.createDirectory(CVMLong.create(1_031));
		assertSame(own,lattice.merge(own,tooFar));
		AVector<ACell> boundary=DLFSNode.createDirectory(CVMLong.create(1_030));
		assertSame(boundary,lattice.merge(own,boundary));

		AVector<ACell> futureChild=DLFSNode.createEmptyFile(CVMLong.create(1_031));
		AVector<ACell> hiddenChild=DLFSNode.createDirectory(CVMLong.create(1_000)).assoc(
			DLFSNode.POS_DIR,Index.of(Strings.create("future"),futureChild));
		assertSame(own,lattice.merge(own,hiddenChild));

		AVector<ACell> live=DLFSNode.createEmptyFile(CVMLong.create(900));
		AVector<ACell> ownWithFile=DLFSNode.createDirectory(CVMLong.create(900)).assoc(
			DLFSNode.POS_DIR,Index.of(Strings.create("deleted"),live));
		AVector<ACell> futureDelete=DLFSNode.deleteNode(ownWithFile,
			new DLPath(null,new AString[] {Strings.create("deleted")},false),CVMLong.create(1_031))
			.assoc(DLFSNode.POS_UTIME,CVMLong.create(1_000));
		assertSame(ownWithFile,lattice.merge(ownWithFile,futureDelete));
	}

	@Test
	public void testAdmissionClockIsBoundToTheLattice() {
		var time=new java.util.concurrent.atomic.AtomicReference<>(CVMLong.create(1_000));
		var strict=DLFSLattice.withClock(time::get,0);
		var tolerant=DLFSLattice.withClock(time::get,30);
		var own=DLFSNode.createDirectory(CVMLong.create(900));
		var incoming=DLFSNode.createDirectory(CVMLong.create(1_030));
		var ambient=LatticeContext.create(CVMLong.create(Long.MAX_VALUE),null);
		assertSame(own,strict.merge(ambient,own,incoming));
		assertSame(incoming,tolerant.merge(LatticeContext.create(CVMLong.ZERO,null),own,incoming));
		assertSame(incoming,DLFSLattice.INSTANCE.merge(LatticeContext.create(CVMLong.ZERO,null),own,incoming),
			"An unconfigured value lattice has no clock-dependent admission rule");
		time.set(CVMLong.create(1_030));
		assertSame(incoming,strict.merge(own,incoming));
		assertThrows(IllegalArgumentException.class,() -> DLFSLattice.withClock(time::get,-1));
		assertSame(incoming,DLFSLattice.withClock(() -> CVMLong.create(Long.MAX_VALUE),30).merge(own,incoming),
			"The admission ceiling must not overflow");
	}
}
