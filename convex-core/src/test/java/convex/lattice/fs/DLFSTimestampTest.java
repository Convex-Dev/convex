package convex.lattice.fs;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.CAD3Encoder;
import convex.core.data.Index;
import convex.core.data.Ref;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBigInteger;
import convex.core.data.prim.CVMDouble;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.store.NullStore;

class DLFSTimestampTest {
	private static final AString NAME=Strings.create("file");
	private static final DLFSLattice LATTICE=DLFSLattice.INSTANCE;

	private static AVector<ACell> file(ACell time) {
		return Vectors.of(null,Blob.EMPTY,null,time);
	}

	private static AVector<ACell> deleted(ACell time) {
		return Vectors.of(Index.none(),null,null,CVMLong.TWO,Index.of(NAME,time));
	}

	@Test void signedLongTimestampsHaveOneMeaningAcrossRepresentations() throws Exception {
		var old=file(CVMLong.ONE);
		var live=Vectors.of(Index.of(NAME,old),null,null,CVMLong.ONE);
		for (long n:new long[]{Long.MIN_VALUE,-1,0,1,2,Long.MAX_VALUE}) {
			var number=BigInteger.valueOf(n);
			var canonical=CVMLong.create(n);
			for (var time:new AInteger[]{canonical,CVMBigInteger.wrap(number),CVMBigInteger.wrap(number.toByteArray())}) {
				var incoming=file(time);
				assertSame(time,incoming.get(DLFSNode.POS_UTIME));
				assertTrue(LATTICE.checkForeign(incoming));
				assertEquals(canonical,DLFSNode.getUTime(incoming));
				assertSame(n>1?incoming:old,LATTICE.merge(old,incoming));
				var modified=Vectors.of(null,Blob.EMPTY,null,CVMLong.create(3),null,time);
				assertTrue(DLFSNode.isValidTree(modified));
				assertEquals(canonical,DLFSNode.getMTime(modified));

				var removed=deleted(time).assoc(DLFSNode.POS_UTIME,canonical);
				assertTrue(DLFSNode.isValidTree(removed));
				var merged=LATTICE.merge(live,removed);
				assertEquals(n>1,DLFSNode.isEmpty(merged));
				assertEquals(n>=1,DLFSNode.isEmpty(LATTICE.merge(removed,live)));
				var decoded=RT.ensureVector(CAD3Encoder.INSTANCE.decode(removed.getEncoding()));
				assertEquals(removed,decoded);
				assertEquals(merged,LATTICE.merge(live,decoded));
			}
		}
	}

	@Test void competingTombstonesKeepTheLaterIntegerAndRespectTheClock() {
		var one=deleted(CVMLong.ONE).assoc(DLFSNode.POS_UTIME,CVMLong.ONE);
		var time=CVMBigInteger.wrap(BigInteger.TWO);
		var two=deleted(time);
		var strict=DLFSLattice.withClock(() -> CVMLong.ONE,0);
		assertSame(one,strict.merge(one,two.assoc(DLFSNode.POS_UTIME,CVMLong.ONE)));
		var winner=DLFSNode.getTombstones(LATTICE.merge(one,two));
		assertSame(DLFSNode.getTombstones(two).getEntry(NAME),winner.getEntry(NAME));
		assertSame(two,LATTICE.merge(two,one));
		assertSame(two,LATTICE.merge(two,deleted(CVMLong.TWO)));
	}

	@Test void malformedTimesCannotReplaceLocalState() {
		var own=DLFSNode.createDirectory(CVMLong.ONE);
		for (var bad:new ACell[]{Strings.create("2"),CVMDouble.create(2),Blob.EMPTY,
				CVMBigInteger.wrap(BigInteger.ONE.shiftLeft(64)),
				CVMBigInteger.wrap(BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE))}) {
			assertFalse(LATTICE.checkForeign(file(bad)));
			assertFalse(LATTICE.checkForeign(Vectors.of(null,Blob.EMPTY,null,CVMLong.TWO,null,bad)));
			assertFalse(DLFSNode.isValidTree(deleted(bad)));
			assertSame(own,LATTICE.merge(own,deleted(bad)));
		}
	}

	@Test void mergingSeveralTombstonesKeepsDisjointChangesAndResolvesLiveNames() {
		var first=Strings.create("file-a");
		var second=Strings.create("file-b");
		var two=CVMBigInteger.wrap(new byte[]{2});
		var local=Vectors.of(Index.of(first,file(CVMLong.ONE)),null,null,CVMLong.TWO,
			Index.of(NAME,CVMLong.ONE,second,CVMLong.ONE));
		var incoming=Vectors.of(Index.of(second,file(two)),null,null,two,Index.of(NAME,two,first,two));
		var result=LATTICE.merge(local,incoming);
		assertEquals(Index.of(second,file(two)),DLFSNode.getDirectoryEntries(result));
		assertEquals(Index.of(NAME,two,first,two),DLFSNode.getTombstones(result));
		assertEquals(result,LATTICE.merge(incoming,local));
	}

	@Test void changedTombstoneEntriesMustHaveAStringKeyAndAPresentTime() {
		var own=deleted(CVMLong.ONE).assoc(DLFSNode.POS_UTIME,CVMLong.ONE);
		var alias=Index.of(NAME.toBlob(),CVMLong.TWO);
		for (var incoming:List.of(deleted(null),deleted(Strings.create("two")),
				deleted(CVMLong.TWO).assoc(DLFSNode.POS_TOMBS,alias))) {
			assertThrows(IllegalArgumentException.class,() -> DLFSNode.merge(own,incoming));
			assertFalse(DLFSNode.isValidTree(incoming));
			assertSame(own,LATTICE.merge(own,incoming));
		}
	}

	@Test void importingAndReplayingDeletionsReusesTheWinningIndex() {
		var older=deleted(CVMLong.ONE);
		var newer=deleted(CVMLong.TWO);
		var extra=Strings.create("extra");
		var tombs=DLFSNode.getTombstones(newer).assoc(extra,CVMLong.ONE);
		var incoming=newer.assoc(DLFSNode.POS_TOMBS,tombs);
		assertSame(tombs,DLFSNode.getTombstones(DLFSNode.merge(older,incoming)));
		assertSame(incoming,DLFSNode.merge(incoming,older));

		var live=file(CVMLong.TWO);
		var recreated=Vectors.of(Index.of(NAME,live,extra,live),null,null,CVMLong.TWO);
		assertSame(recreated,DLFSNode.merge(recreated,incoming));
	}

	@Test void tiedLiveNamesKeepTheLocalOperationAlongsideDisjointDeletions() {
		var a=Strings.create("a");
		var b=Strings.create("b");
		var x=Strings.create("x");
		var y=Strings.create("y");
		var time=CVMLong.TWO;
		var left=Vectors.of(Index.of(a,file(time)),null,null,time,Index.of(b,time,x,time));
		var right=Vectors.of(Index.of(b,file(time)),null,null,time,Index.of(a,time,y,time));
		var lr=DLFSNode.merge(left,right);
		var rl=DLFSNode.merge(right,left);
		assertEquals(DLFSNode.getDirectoryEntries(left),DLFSNode.getDirectoryEntries(lr));
		assertEquals(DLFSNode.getDirectoryEntries(right),DLFSNode.getDirectoryEntries(rl));
		assertEquals(Index.of(b,time,x,time,y,time),DLFSNode.getTombstones(lr));
		assertEquals(Index.of(a,time,x,time,y,time),DLFSNode.getTombstones(rl));
	}

	@Test void mixedDeletionsKeepBothWinningEntriesWithoutReadingAnUnchangedBranch() {
		// Three separate radix branches. Only the first two have changed.
		var a=Strings.create("a");
		var b=Strings.create("b");
		var cold=Strings.create("c".repeat(200));
		Index<AString,AInteger> base=Index.of(a,CVMLong.ONE,b,CVMLong.ONE,cold,CVMLong.ONE);
		var left=base.assoc(a,CVMLong.TWO);
		var right=base.assoc(b,CVMLong.TWO);
		var hidden=base.getRef(2);
		var unavailable=Ref.forHash(hidden.getHash(),NullStore.INSTANCE).markEmbedded(false);
		var dir=DLFSNode.createDirectory(CVMLong.TWO);
		var local=dir.append(left.updateRefs(r->r==hidden?unavailable:r));
		var incoming=dir.append(right.updateRefs(r->r==hidden?unavailable:r));
		var result=DLFSNode.getTombstones(DLFSNode.merge(local,incoming));
		assertSame(left.getEntry(a),result.getEntry(a));
		assertSame(right.getEntry(b),result.getEntry(b));
		assertSame(unavailable,result.getRef(2));
	}
}
