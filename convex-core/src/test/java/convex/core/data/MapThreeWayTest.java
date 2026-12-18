package convex.core.data;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.data.prim.CVMLong;
import convex.core.store.NullStore;
import convex.core.util.ThreeWayMerge;

/** Structural three-way merge against an independent per-slot definition. */
class MapThreeWayTest {
	private static final CVMLong ONE=CVMLong.ONE, TWO=CVMLong.TWO;
	private static final Keyword A=Keyword.intern("a");
	private static final ThreeWayMerge<MapEntry<ABlobLike<?>,ACell>> FAIL=(b,o,d)->fail("Unexpected conflict");

	private static AMap<ABlobLike<?>,ACell> empty(boolean index) {
		return index?Index.none():Maps.empty();
	}

	/** Four states per side. Absence, stored nil and two distinct non-nil values. */
	private static AMap<ABlobLike<?>,ACell> state(boolean index,int n) {
		var map=empty(index);
		if (n==0) return map;
		return map.assoc(A,n==1?null:n==2?ONE:TWO);
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void allSingleSlotChanges(boolean index) {
		for (int b=0;b<4;b++) for (int o=0;o<4;o++) for (int d=0;d<4;d++) {
			var base=state(index,b);
			var own=state(index,o);
			var dest=state(index,d);
			var calls=new ArrayList<ACell>();
			var actual=dest.mergeThreeWay(base,own,(was,mine,theirs)->{
				assertSame(base.getEntry(A),was);
				assertSame(own.getEntry(A),mine);
				assertSame(dest.getEntry(A),theirs);
				calls.add(A);
				return MapEntry.create(A,CVMLong.create(42));
			});
			boolean both=b!=o && b!=d;
			assertEquals(both?1:0,calls.size());
			if (both) {
				assertEquals(dest.assoc(A,CVMLong.create(42)),actual);
				assertTrue(dest.mergeThreeWay(base,own,(x,y,z)->null).isEmpty());
			} else {
				assertEquals(b==o?dest:own,actual);
			}
			if (both || b==o) assertSame(dest,dest.mergeThreeWay(base,own,(x,y,z)->z));
		}
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void twoIdenticalChangesAreIndependent(boolean index) {
		var base=state(index,2);
		var edit=base.assoc(A,TWO);
		assertSame(edit,edit.mergeThreeWay(base,edit,(b,o,d)->MapEntry.create(A,TWO)));
		assertEquals(edit.assoc(A,CVMLong.create(3)),edit.mergeThreeWay(base,edit,
			(b,o,d)->o.withValue(CVMLong.create(3))));
		assertThrows(IllegalArgumentException.class,()->edit.mergeThreeWay(base,edit,
			(b,o,d)->MapEntry.create(Keyword.intern("elsewhere"),ONE)));
		var failure=new IllegalStateException("conflict");
		assertSame(failure,assertThrows(IllegalStateException.class,
			()->edit.mergeThreeWay(base,edit,(b,o,d)->{throw failure;})));
	}

	@Test void indexSlotsMatchByBytesButChangesIncludeTheStoredKey() {
		byte[] longer=new byte[256];
		for (var key:List.of(A,Blob.wrap(longer,0,255))) {
			ABlobLike<?> alias=(key==A)?Strings.create("a"):Blob.wrap(longer);
			var base=Index.<ABlobLike<?>,ACell>create(key,ONE);
			var edit=base.assoc(alias,ONE);
			assertNotEquals(base,edit);
			assertTrue(Index.keyMatch(key,alias));
			var dest=base.assoc(key,TWO);
			assertSame(dest,dest.mergeThreeWay(base,edit,(b,o,d)->d));
			assertEquals(edit,dest.mergeThreeWay(base,edit,(b,o,d)->o));
			assertEquals(edit.assoc(alias,TWO),dest.mergeThreeWay(base,edit,(b,o,d)->o.withValue(TWO)));
		}
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void keepsEveryUnchangedBranchAndTakesTheWholeEditedBranch(boolean index) {
		var base=empty(index);
		for (int i=0;i<256;i++) base=base.assoc(Blob.wrap(new byte[]{(byte)i}),ONE);
		var own=base.assoc(base.entryAt(0).getKey(),TWO);
		var dest=base.assoc(base.entryAt(255).getKey(),TWO);
		var merged=dest.mergeThreeWay(base,own,FAIL);
		assertNotSame(own,dest);
		assertSame(own,dest.mergeThreeWay(dest,own,FAIL));
		assertSame(dest,dest.mergeThreeWay(base,base,FAIL));
		assertTrue(base.getRefCount()>2);
		assertSame(own.getRef(0),merged.getRef(0));
		for (int i=1;i<dest.getRefCount();i++) assertSame(dest.getRef(i),merged.getRef(i));
	}

	private static AMap<ABlobLike<?>,ACell> sample(boolean index,List<Blob> keys,Random r) {
		var result=empty(index);
		for (var key:keys) {
			int v=r.nextInt(5);
			if (v>0) result=result.assoc(key,v==1?null:CVMLong.create(v));
		}
		return result;
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void splitsPromotionsAndCanonicalEncodings(boolean index) throws Exception {
		var r=new Random(864);
		for (int trial=0;trial<160;trial++) {
			var keys=new ArrayList<Blob>();
			int n=trial<80?12+trial%15:128;
			for (int i=0;i<n;i++) {
				var bytes=new byte[r.nextInt(6)+1];
				r.nextBytes(bytes);
				bytes[0]=(byte)(i/4);
				Blob key=Blob.wrap(bytes);
				if (!keys.contains(key)) keys.add(key);
			}
			var base=sample(index,keys,r);
			var own=sample(index,keys,r);
			var dest=sample(index,keys,r);
			check(keys,base,own,dest);
		}
	}

	private static void check(List<Blob> keys,AMap<ABlobLike<?>,ACell> base,
			AMap<ABlobLike<?>,ACell> own,AMap<ABlobLike<?>,ACell> dest) throws Exception {
		var conflicts=new HashSet<ACell>();
		var expected=dest;
		for (var key:keys) {
			var was=base.getEntry(key);
			var mine=own.getEntry(key);
			if (Objects.equals(was,mine)) continue;
			if (!Objects.equals(was,dest.getEntry(key))) {
				conflicts.add(key);
				expected=key.count()%2==0?expected.dissoc(key):expected.assoc(key,ONE);
			} else {
				expected=mine==null?expected.dissoc(key):expected.assocEntry(mine);
			}
		}
		var actual=dest.mergeThreeWay(base,own,(b,o,d)->{
			var key=(b!=null?b:o).getKey();
			assertTrue(conflicts.remove(key),"Repeated or spurious call");
			assertEquals(base.getEntry(key),b);
			assertEquals(own.getEntry(key),o);
			assertEquals(dest.getEntry(key),d);
			return key.count()%2==0?null:MapEntry.create(key,ONE);
		});
		assertTrue(conflicts.isEmpty());
		actual.validate();
		assertEquals(expected,actual);
		assertEquals(expected.getEncoding(),actual.getEncoding());
		if (expected.equals(dest)) assertSame(dest,actual);
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	@SuppressWarnings({"rawtypes","unchecked"})
	void sharedFirstChildProvesTheCompressedPrefixWithoutAStoreRead(boolean index) {
		var map=empty(index);
		for (int i=0;map.count()<1024;i++) {
			Blob key=Blob.wrap(index?new byte[]{1,(byte)(i>>>2),(byte)(i<<6)}
					:new byte[]{(byte)(i>>>16),(byte)(i>>>8),(byte)i});
			if (!index && key.getHash().getHexDigit(0)!=1) continue;
			map=map.assoc(key,ONE);
		}
		var left=map.entryAt(512).getKey();
		var right=map.entryAt(1023).getKey();
		var hidden=map.getRef(0);
		assertFalse(hidden.isEmbedded());
		IRefFunction hide=r->r==hidden?Ref.forHash(hidden.getHash(),NullStore.INSTANCE).markEmbedded(false):r;
		AMap<ABlobLike<?>,ACell> base=map.updateRefs(hide);
		AMap<ABlobLike<?>,ACell> own=map.assoc(left,TWO).updateRefs(hide);
		AMap<ABlobLike<?>,ACell> dest=map.assoc(right,TWO).updateRefs(hide);
		if (index) {
			// Same nodes without the prefix cached by assoc, as on first read.
			base=Index.unsafeCreate(2,null,(Ref[])base.getChildRefs(),0xffff,base.count());
			own=Index.unsafeCreate(2,null,(Ref[])own.getChildRefs(),0xffff,own.count());
			dest=Index.unsafeCreate(2,null,(Ref[])dest.getChildRefs(),0xffff,dest.count());
		}
		assertNotSame(base.getRef(0),own.getRef(0));
		var result=dest.mergeThreeWay(base,own,FAIL);
		assertSame(dest.getRef(0),result.getRef(0));
		assertEquals(map.assoc(left,TWO).assoc(right,TWO).getHash(),result.getHash());
	}

	@Test void compressedHashPrefixesCanMoveOnEitherSide() throws Exception {
		var keys=new ArrayList<Blob>();
		var nested=empty(false);
		var disjoint=empty(false);
		for (int i=0;nested.count()<24 || disjoint.count()<24;i++) {
			var key=Blob.wrap(new byte[]{(byte)(i>>>16),(byte)(i>>>8),(byte)i});
			int digit=key.getHash().getHexDigit(0);
			if (digit==0 && nested.count()<24) nested=nested.assoc(key,ONE);
			else if (digit==15 && disjoint.count()<24) disjoint=disjoint.assoc(key,TWO);
			else continue;
			keys.add(key);
		}
		var mixed=nested.merge(disjoint);
		var leaf=empty(false).assoc(keys.get(0),null).assoc(keys.get(1),TWO);
		var maps=List.of(nested,disjoint,mixed,leaf,empty(false));
		for (var base:maps) for (var own:maps) for (var dest:maps) check(keys,base,own,dest);
	}

	@Test void hashMapKeepsNilKeysAndRejectsOtherKinds() {
		AHashMap<ACell,ACell> base=Maps.empty();
		var own=base.assoc(null,null);
		var dest=base.assoc(A,ONE);
		var result=dest.mergeThreeWay(base,own,(b,o,d)->fail());
		assertNotNull(result.getEntry(null));
		assertNull(result.getEntry(null).getValue());
		assertEquals(ONE,result.get(A));
		assertThrows(IllegalArgumentException.class,()->empty(true).mergeThreeWay(empty(false),empty(true),FAIL));
		assertThrows(IllegalArgumentException.class,()->empty(false).mergeThreeWay(empty(true),empty(false),FAIL));
	}

	@Test void longPrefixChainProcessesEachConflictOnce() throws Exception {
		var keys=new ArrayList<Blob>();
		var base=empty(true);
		var own=empty(true);
		var dest=empty(true);
		for (int i=0;i<=255;i++) {
			var key=Blob.wrap(new byte[i]);
			keys.add(key);
			base=base.assoc(key,TWO);
			if (i%4!=0) own=own.assoc(key,null);
			if (i%5!=0) dest=dest.assoc(key,ONE);
		}
		check(keys,base,own,dest);
	}
}
