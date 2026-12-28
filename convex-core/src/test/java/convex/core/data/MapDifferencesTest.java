package convex.core.data;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.data.prim.CVMLong;
import convex.core.exceptions.MissingDataException;
import convex.core.store.NullStore;

class MapDifferencesTest {
	private static final CVMLong ONE=CVMLong.ONE, TWO=CVMLong.TWO;

	private static AMap<ABlobLike<?>,ACell> empty(boolean index) {
		return index?Index.none():Maps.empty();
	}

	/** Independent point lookups over the fixture's distinct logical keys. */
	private static void check(List<Blob> keys,AMap<ABlobLike<?>,ACell> before,
			AMap<ABlobLike<?>,ACell> after,AMap<?,?> selection) {
		var expected=new HashSet<Blob>();
		for (var key:keys) {
			if (selection!=null && selection.getEntry(key)==null) continue;
			if (!Objects.equals(before.getEntry(key),after.getEntry(key))) expected.add(key);
		}
		BiConsumer<MapEntry<ABlobLike<?>,ACell>,MapEntry<ABlobLike<?>,ACell>> visit=(a,b)->{
			var key=(a==null?b:a).getKey();
			assertTrue(expected.remove(key),"Repeated or spurious call for "+key);
			assertSame(before.getEntry(key),a);
			assertSame(after.getEntry(key),b);
		};
		if (selection==null) before.visitDifferences(after,visit);
		else before.visitDifferences(after,selection,visit);
		assertTrue(expected.isEmpty(),"Missed changes "+expected);
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void singleSlotTransitions(boolean index) {
		var e=empty(index);
		var key=Blob.EMPTY;
		var states=List.of(e,e.assoc(key,null),e.assoc(key,ONE),e.assoc(key,TWO));
		for (var a:states) for (var b:states) {
			check(List.of(key),a,b,null);
			check(List.of(key),a,b,e);
			check(List.of(key),a,b,e.assoc(key,null));
		}
	}

	private static AMap<ABlobLike<?>,ACell> sample(boolean index,List<Blob> keys,Random random,int limit) {
		var result=empty(index);
		for (var key:keys) {
			int n=random.nextInt(5);
			if (n>0 && result.count()<limit) result=result.assoc(key,n==1?null:CVMLong.create(n));
		}
		return result;
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void differentShapesAndSelections(boolean index) {
		var r=new Random(177);
		for (int trial=0;trial<160;trial++) {
			var keys=new ArrayList<Blob>();
			keys.add(Blob.EMPTY);
			int n=trial<80?14+trial%12:256;
			for (int i=0;i<n;i++) {
				var bytes=new byte[1+r.nextInt(6)];
				r.nextBytes(bytes);
				bytes[0]=(byte)(i/4);
				var key=Blob.wrap(bytes);
				if (!keys.contains(key)) keys.add(key);
			}
			var before=sample(index,keys,r,trial%4==0?15:n);
			var after=sample(index,keys,r,trial%4==1?16:n);
			var selection=sample(index,keys,r,trial%3==0?3:n);
			check(keys,before,after,null);
			check(keys,before,after,selection);
			check(keys,after,before,selection);
		}
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void compressedSplitsAndPromotions(boolean index) {
		var keys=new ArrayList<Blob>();
		var left=empty(index);
		var right=empty(index);
		for (int i=0;left.count()<32 || right.count()<32;i++) {
			var key=Blob.wrap(new byte[]{(byte)(i>>>8),(byte)i});
			int digit=(index?key:key.getHash()).getHexDigit(1);
			if (!index && key.getHash().getHexDigit(0)!=1) continue;
			if (digit==0 && left.count()<32) left=left.assoc(key,ONE);
			else if (digit==1 && right.count()<32) right=right.assoc(key,TWO);
			else continue;
			keys.add(key);
		}
		var maps=List.of(empty(index),left,right,left.merge(right),left.slice(0,15),right.slice(0,1));
		for (var a:maps) for (var b:maps) {
			check(keys,a,b,null);
			for (var selected:maps) check(keys,a,b,selected);
		}
	}

	@Test void indexAliasesAreOneChangeIncludingTheStoredKey() {
		byte[] bytes=new byte[256];
		for (ABlobLike<?> key:List.<ABlobLike<?>>of(Keyword.intern("k"),Blob.wrap(bytes,0,255))) {
			ABlobLike<?> alias=key instanceof Keyword?Strings.create("k"):Blob.wrap(bytes);
			var before=empty(true).assoc(key,null);
			var after=before.assoc(alias,null);
			var calls=new ArrayList<ACell>();
			BiConsumer<MapEntry<ABlobLike<?>,ACell>,MapEntry<ABlobLike<?>,ACell>> visit=(a,b)->{
				assertSame(key,a.getKey());
				assertSame(alias,b.getKey());
				calls.add(b.getKey());
			};
			before.visitDifferences(after,visit);
			before.visitDifferences(after,before,visit);
			before.visitDifferences(after,after.assoc(Blob.EMPTY,ONE),visit);
			assertEquals(3,calls.size());
		}
	}

	@Test void skipsLargeUnselectedValuesInALeaf() {
		var old=empty(false);
		var next=empty(false);
		for (int i=0;i<256;i++) {
			var key=Blob.wrap(new byte[]{(byte)i});
			old=old.assoc(key,ONE);
			next=next.assoc(key,TWO);
		}
		var before=empty(false).assoc(Blob.EMPTY,old);
		var after=empty(false).assoc(Blob.EMPTY,next);
		var selection=empty(false).assoc(Blob.fromHex("01"),null);
		before.visitDifferences(after,selection,(a,b)->fail());
		assertNull(old.cachedHash());
		assertNull(next.cachedHash());
	}

	@Test void nilHashKeyAndMixedKinds() {
		AHashMap<ACell,ACell> e=Maps.empty();
		var inserted=e.assoc(null,null);
		var calls=new ArrayList<ACell>();
		e.visitDifferences(inserted,inserted,(a,b)->{
			assertNull(a);
			assertNotNull(b);
			calls.add(b.getKey());
		});
		assertEquals(1,calls.size());
		assertNull(calls.get(0));
		for (boolean index:new boolean[]{false,true}) {
			var map=empty(index);
			assertThrows(IllegalArgumentException.class,()->map.visitDifferences(empty(!index),(a,b)->fail()));
			assertThrows(IllegalArgumentException.class,()->map.visitDifferences(map,empty(!index),(a,b)->fail()));
		}
	}

	private static final class Reads implements IRefFunction {
		int count;

		@Override @SuppressWarnings("rawtypes")
		public Ref apply(Ref ref) {
			return new RefSoft<ACell>(NullStore.INSTANCE,ref.getValue(),ref.getHash(),ref.getFlags()) {
				@Override public ACell getValue() {
					count++;
					return super.getValue();
				}
			};
		}
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	void resolvesOnlyCandidateBranches(boolean index) {
		var before=empty(index);
		var bulk=empty(index);
		for (int i=0;i<4096;i++) {
			var key=Blob.wrap(new byte[]{(byte)i,(byte)(i>>>8)});
			before=before.assoc(key,ONE);
			bulk=bulk.assoc(key,TWO);
		}
		assertEquals(16,before.getRefCount());
		var key=before.entryAt(4095).getKey();
		var single=before.assoc(key,TWO);
		var reads=new Reads();
		AMap<ABlobLike<?>,ACell> a=before.updateRefs(reads);
		AMap<ABlobLike<?>,ACell> b=bulk.updateRefs(reads);
		AMap<ABlobLike<?>,ACell> c=single.updateRefs(reads);
		AMap<ABlobLike<?>,ACell> all=before.updateRefs(reads);
		var calls=new ArrayList<ACell>();
		reads.count=0;
		a.visitDifferences(b,empty(index).assoc(key,null),(old,next)->calls.add(old.getKey()));
		assertEquals(List.of(key),calls);
		assertEquals(2,reads.count);
		reads.count=0;
		calls.clear();
		a.visitDifferences(c,all,(old,next)->calls.add(old.getKey()));
		assertEquals(List.of(key),calls);
		assertEquals(3,reads.count);

		var hidden=before.getRef(0);
		IRefFunction hide=r->r==hidden?Ref.forHash(r.getHash(),NullStore.INSTANCE).markEmbedded(false):r;
		AMap<ABlobLike<?>,ACell> missing=before.updateRefs(hide);
		AMap<ABlobLike<?>,ACell> edited=single.updateRefs(hide);
		assertNotSame(missing.getRef(0),edited.getRef(0));
		missing.visitDifferences(edited,(old,next)->assertEquals(key,next.getKey()));
		missing.visitDifferences(b,empty(index).assoc(key,null),(old,next)->assertEquals(key,next.getKey()));
		// A partial delivery is its own selection. A held-only branch is unavailable.
		var incoming=empty(index).assoc(key,TWO);
		calls.clear();
		missing.visitDifferences(incoming,incoming,(old,next)->calls.add(next.getKey()));
		assertEquals(List.of(key),calls);
		var required=empty(index).assoc(before.entryAt(0).getKey(),null);
		assertThrows(MissingDataException.class,()->missing.visitDifferences(b,required,(old,next)->fail()));
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	@SuppressWarnings({"rawtypes","unchecked"})
	void singleSelectedDigitStillRequiresAMatchingPrefix(boolean index) {
		var data=empty(index);
		var selection=empty(index);
		// Data branches at 1*, selection at 2f*. Digit f alone would point into 1f*.
		for (int i=0;data.count()<512 || selection.count()<32;i++) {
			var key=Blob.wrap(new byte[]{(byte)i,(byte)(i>>>8),(byte)(i>>>16)});
			var path=index?key:key.getHash();
			if (path.getHexDigit(0)==1 && data.count()<512) data=data.assoc(key,ONE);
			if (path.getHexDigit(0)==2 && path.getHexDigit(1)==15) selection=selection.assoc(key,null);
		}
		assertEquals(16,data.getRefCount());
		var last=data.getRef(15);
		AMap<ABlobLike<?>,ACell> cold=data.updateRefs(r->r==last?Ref.forHash(r.getHash(),NullStore.INSTANCE).markEmbedded(false):r);
		if (index) cold=Index.unsafeCreate(1,null,(Ref[])cold.getChildRefs(),0xffff,cold.count());
		// Exercise both sides of the hash-map leaf boundary, including a partial delivery.
		for (int n:new int[]{1,15,16,32}) {
			var pick=selection.slice(0,n);
			empty(index).visitDifferences(cold,pick,(a,b)->fail());
			var added=new HashSet<ACell>();
			cold.visitDifferences(pick,pick,(a,b)->{
				assertNull(a);
				assertTrue(added.add(b.getKey()));
			});
			assertEquals(n,added.size());
		}
	}

	@Test void sparseProbeSkipsAbsentAndSharedDigitsBeforeReadingThePrefix() {
		AHashMap<Blob,ACell> data=Maps.empty();
		Blob absent=null;
		for (int i=0;data.count()<64 || absent==null;i++) {
			var key=Blob.wrap(new byte[]{(byte)i,(byte)(i>>>8)});
			var hash=key.getHash();
			if (hash.getHexDigit(0)!=1) continue;
			if (hash.getHexDigit(1)<2) data=data.assoc(key,ONE);
			else absent=key;
		}
		assertEquals(2,data.getRefCount());
		var first=data.getRef(0);
		AHashMap<Blob,ACell> cold=data.updateRefs(r->r==first?Ref.forHash(r.getHash(),NullStore.INSTANCE).markEmbedded(false):r);
		cold.visitDifferences(Maps.empty(),Maps.of(absent,null),(a,b)->fail());
		var changed=data.assoc(data.entryAt(0).getKey(),TWO);
		cold.visitDifferences(changed,Maps.of(data.entryAt(data.count()-1).getKey(),null),(a,b)->fail());
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	@SuppressWarnings({"rawtypes","unchecked"})
	void compressedPrefixRoutesDirectlyToOneSelectionBranch(boolean index) {
		var data=empty(index);
		var selection=empty(index);
		for (int i=0;data.count()<1024;i++) {
			var key=Blob.wrap(index?new byte[]{0x10,(byte)i,(byte)(i>>>8)}
					:new byte[]{(byte)(i>>>16),(byte)(i>>>8),(byte)i});
			if (index || key.getHash().getHexDigit(0)==1) data=data.assoc(key,ONE);
			if (!index) selection=selection.assoc(key,null);
		}
		if (index) {
			for (int i=0;i<4096;i++) selection=selection.assoc(Blob.wrap(new byte[]{(byte)(i>>>4),(byte)(i<<4),0}),null);
		}
		selection=selection.merge(data);
		assertEquals(16,selection.getRefCount());
		var key=data.entryAt(1023).getKey();
		var reads=new Reads();
		var selectedReads=new Reads();
		AMap<ABlobLike<?>,ACell> before=data.updateRefs(reads);
		AMap<ABlobLike<?>,ACell> after=data.assoc(key,TWO).updateRefs(reads);
		if (index) {
			before=Index.unsafeCreate(2,null,(Ref[])before.getChildRefs(),0xffff,data.count());
			after=Index.unsafeCreate(2,null,(Ref[])after.getChildRefs(),0xffff,data.count());
		}
		selection=selection.updateRefs(selectedReads);
		for (boolean warm:new boolean[]{false,true}) {
			selectedReads.count=reads.count=0;
			var seen=new ArrayList<ACell>();
			before.visitDifferences(after,selection,(a,b)->seen.add(b.getKey()));
			assertEquals(List.of(key),seen);
			assertEquals(1,selectedReads.count);
			// Two edited children, plus one prefix walk per cold snapshot.
			// Index.getPrefix revisits its path to cache the result.
			assertEquals(warm?2:index?6:4,reads.count);
		}
	}

	@ParameterizedTest @ValueSource(booleans={false,true})
	@SuppressWarnings({"rawtypes","unchecked"})
	void disjointPrefixesRejectAllOverlappingDigits(boolean index) {
		var data=empty(index);
		var selection=empty(index);
		for (int i=0;data.count()<256 || selection.count()<256;i++) {
			if (index) {
				data=data.assoc(Blob.wrap(new byte[]{0x10,(byte)i}),ONE);
				selection=selection.assoc(Blob.wrap(new byte[]{0x20,(byte)i}),null);
			} else {
				var key=Blob.wrap(new byte[]{(byte)(i>>>8),(byte)i});
				int digit=key.getHash().getHexDigit(0);
				if (digit==1 && data.count()<256) data=data.assoc(key,ONE);
				if (digit==2 && selection.count()<256) selection=selection.assoc(key,null);
			}
		}
		// Adding a third prefix above the data forces a split at digit zero.
		var extra=Blob.fromHex("ffff");
		int digit=(index?extra:extra.getHash()).getHexDigit(0);
		assertTrue(digit!=1 && digit!=2);
		var broader=data.assoc(extra,TWO);
		var reads=new Reads();
		data=data.updateRefs(reads);
		selection=selection.updateRefs(reads);
		if (index) {
			data=Index.unsafeCreate(2,null,(Ref[])data.getChildRefs(),0xffff,data.count());
			selection=Index.unsafeCreate(2,null,(Ref[])selection.getChildRefs(),0xffff,selection.count());
		}
		reads.count=0;
		data.visitDifferences(broader,selection,(a,b)->fail());
		assertEquals(index?4:2,reads.count);
		reads.count=0;
		empty(index).visitDifferences(data,selection,(a,b)->fail());
		data.visitDifferences(empty(index),selection,(a,b)->fail());
		assertEquals(0,reads.count);
	}

	@Test void deepCombDoesNotReplayOrSwallowCallbackErrors() {
		var keys=new ArrayList<Blob>();
		keys.add(Blob.wrap(new byte[255]));
		for (int digit=Index.MAX_DEPTH-1;digit>=0;digit--) {
			byte[] bytes=new byte[255];
			bytes[digit>>>1]=(byte)((digit&1)==0?0x10:0x01);
			keys.add(Blob.wrap(bytes));
		}
		var before=empty(true);
		var after=empty(true);
		var selected=empty(true);
		for (int i=0;i<keys.size();i++) {
			before=before.assoc(keys.get(i),ONE);
			after=after.assoc(keys.get(i),null);
			if (i%3!=0) selected=selected.assoc(keys.get(i),null);
		}
		check(keys,before,after,null);
		check(keys,before,after,selected);
		var error=new StackOverflowError("visitor");
		var calls=new HashSet<ACell>();
		var from=before;
		var to=after;
		assertSame(error,assertThrows(StackOverflowError.class,()->from.visitDifferences(to,(a,b)->{
			assertTrue(calls.add(a.getKey()));
			if (calls.size()==100) throw error;
		})));
		assertEquals(100,calls.size());
	}
}
