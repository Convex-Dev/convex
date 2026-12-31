package convex.core.data;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import convex.core.cvm.CVMEncoder;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.InvalidDataException;
import convex.core.exceptions.MissingDataException;

class BTreeTest {
	private static final Comparator<CVMLong> ASC=Comparator.comparingLong(CVMLong::longValue);
	private static CVMLong key(long n) { return CVMLong.create(n); }

	private static BTree<CVMLong,CVMLong> build(int n) {
		BTree<CVMLong,CVMLong> tree=BTree.empty(ASC);
		for (int i=0;i<n;i++) tree=tree.assoc(key(i),key(i*2));
		return tree;
	}

	private static void check(BTree<CVMLong,CVMLong> tree,TreeMap<CVMLong,CVMLong> expected) throws InvalidDataException {
		tree.validate();
		assertEquals(expected.size(),tree.count());
		var visited=new ArrayList<MapEntry<CVMLong,CVMLong>>();
		tree.forEach((k,v)->visited.add(MapEntry.create(k,v)));
		assertEquals(expected.size(),visited.size());
		var scan=tree.iterator();
		int i=0;
		for (var e:expected.entrySet()) {
			var k=e.getKey();
			var entry=MapEntry.create(k,e.getValue());
			assertEquals(entry,visited.get(i));
			assertEquals(entry,scan.next());
			assertEquals(entry,tree.getEntry(k));
			assertEquals(entry,tree.entryAt(i));
			assertEquals(i++,tree.seek(k));
		}
		assertFalse(scan.hasNext());
		while (scan.hasPrevious()) assertEquals(visited.get(--i),scan.previous());
		assertEquals(0,i);
	}

	@Test void packSinglePassAtOccupancyAndHeightBoundaries() throws Exception {
		for (int n:new int[]{0,1,2,7,8,15,16,17,23,24,31,32,33,255,256,257,263,264,4096,4097,65537}) {
			int[] comparisons={0};
			var calls=new java.util.concurrent.atomic.AtomicInteger();
			Iterable<MapEntry<CVMLong,CVMLong>> entries=()->{
				assertEquals(1,calls.incrementAndGet());
				return java.util.stream.IntStream.range(0,n)
						.mapToObj(i->MapEntry.create(key(i),i%7==0 ? null : key(2*i))).iterator();
			};
			var tree=BTree.fromSorted(entries,(a,b)->{ comparisons[0]++; return ASC.compare(a,b); });
			assertEquals(n,comparisons[0]);
			tree.validate();
			assertEquals(n,tree.count());
			if (n>0) assertEquals(key(n-1),tree.entryAt(n-1).getKey());
			assertEquals(n,tree.seek(key(n)));
			tree.assoc(key(-1),null).dissoc(key(n/2)).validate();
			if (n==257) {
				var data=Format.encodeMultiCell(tree.getData(),true);
				var reopened=BTree.<CVMLong,CVMLong>wrap((AVector<?>)CVMEncoder.INSTANCE.decodeMultiCell(data),ASC);
				reopened.validate();
				tree.visitDifferences(reopened,(a,b)->fail());
			}
		}
	}

	@Test void packRemainingIteratorEntries() throws Exception {
		var source=build(100);
		var entries=source.listIterator(23);
		var packed=BTree.fromSorted(entries,ASC);
		packed.validate();
		source.slice(23,100).visitDifferences(packed,(a,b)->fail());
		assertFalse(entries.hasNext());
		assertEquals(0,BTree.fromSorted(entries,ASC).count());

		var unordered=Arrays.asList(source.entryAt(2),source.entryAt(1),source.entryAt(3)).iterator();
		assertThrows(IllegalArgumentException.class,()->BTree.fromSorted(unordered,ASC));
		assertEquals(key(3),unordered.next().getKey());
	}

	@Test void concatenationHandlesShortRootsAndRejectsOverlap() throws Exception {
		var original=build(5000);
		for (int split:new int[]{0,1,7,16,17,201,2500,4999,5000}) {
			var run=original.slice(0,split).concat(original.slice(split,5000));
			run.validate();
			original.visitDifferences(run,(a,b)->fail());
		}
		assertThrows(IllegalArgumentException.class,()->original.concat(original.slice(4999,5000)));
	}

	@Test void sortedBuilderChecksOrderAndAcceptsDifferenceStream() throws Exception {
		var order=Comparator.nullsFirst(ASC.reversed());
		var builder=new BTree.Builder<CVMLong,CVMLong>(order);
		builder.add(MapEntry.create(null,key(0)));
		builder.add(MapEntry.create(key(3),null));
		assertThrows(IllegalArgumentException.class,()->builder.add(MapEntry.create(key(3),key(4))));
		assertThrows(IllegalArgumentException.class,()->builder.add(MapEntry.create(key(4),key(5))));
		builder.build().validate();
		assertThrows(IllegalStateException.class,builder::build);
		var source=build(1000);
		var copy=new BTree.Builder<CVMLong,CVMLong>(ASC);
		build(0).visitDifferences(source,(a,b)->copy.add(b));
		var packed=copy.build();
		packed.validate();
		source.visitDifferences(packed,(a,b)->fail());
	}

	@Test void mixedUpdatesAgainstSortedMap() throws InvalidDataException {
		for (var order:Arrays.asList(ASC,ASC.reversed())) {
			var ref=new TreeMap<CVMLong,CVMLong>(order);
			BTree<CVMLong,CVMLong> tree=BTree.empty(order);
			var random=new Random(6171);
			for (int i=0;i<6000;i++) {
				var k=key(random.nextInt(1800));
				if (random.nextInt(3)==0) {
					tree=tree.dissoc(k);
					ref.remove(k);
				} else {
					var v=random.nextBoolean() ? key(i) : null;
					tree=tree.assoc(k,v);
					ref.put(k,v);
				}
				if (i%211==0) check(tree,ref);
				var probe=key(random.nextInt(1900)-50);
				assertEquals(ref.headMap(probe).size(),tree.seek(probe));
				assertEquals(ref.containsKey(probe),tree.getEntry(probe)!=null);
			}
			check(tree,ref);
			var keys=new ArrayList<>(ref.keySet());
			Collections.shuffle(keys,random);
			for (var k:keys) {
				tree=tree.dissoc(k);
				ref.remove(k);
				if (ref.size()%101==0) check(tree,ref);
			}
			assertEquals(build(0).getData(),tree.getData());
			assertSame(tree,tree.dissoc(key(1)));
		}
	}

	@Test void differencesFollowKeyOrderAcrossSplitsMergesAndSelections() {
		var random=new Random(791);
		for (var order:Arrays.asList(ASC,ASC.reversed())) {
			BTree<CVMLong,CVMLong> before=BTree.empty(order);
			for (int pass=0;pass<32;pass++) {
				var after=pass%7==6 ? BTree.<CVMLong,CVMLong>empty(order) : before;
				var selection=BTree.<CVMLong,ACell>empty(order);
				for (int i=0;i<350;i++) {
					var k=key(random.nextInt(960));
					after=random.nextInt(3)==0 ? after.dissoc(k) : after.assoc(k,random.nextBoolean() ? null : key(i));
					if (i%7==0) selection=selection.assoc(k,null);
				}
				for (var filter:Arrays.asList(null,selection)) {
					var expected=new ArrayList<CVMLong>();
					for (int i=0;i<960;i++) {
						var k=key(i);
						if (filter!=null && filter.getEntry(k)==null) continue;
						if (!java.util.Objects.equals(before.getEntry(k),after.getEntry(k))) expected.add(k);
					}
					expected.sort(order);
					var actual=new ArrayList<CVMLong>();
					var left=before;
					var right=after;
					before.visitDifferences(after,filter,(a,b)->{
						var k=(a==null ? b : a).getKey();
						assertEquals(left.getEntry(k),a);
						assertEquals(right.getEntry(k),b);
						actual.add(k);
					});
					assertEquals(expected,actual);
				}
				before=after;
			}
		}
	}

	@Test void changedKeyRepresentativeAndNilAreVisible() {
		var empty=BTree.<CVMLong,ACell>empty(Comparator.comparingLong(k->k.longValue()/10));
		var before=empty.assoc(key(10),null);
		var after=empty.assoc(key(11),null);
		var seen=new ArrayList<CVMLong>();
		before.visitDifferences(after,empty.assoc(key(12),null),(a,b)->{
			seen.add(a.getKey());
			seen.add(b.getKey());
		});
		assertEquals(Arrays.asList(key(10),key(11)),seen);
		var stop=new IllegalStateException();
		assertSame(stop,assertThrows(IllegalStateException.class,()->empty.visitDifferences(after,(a,b)->{
			assertNull(a);
			assertNull(b.getValue());
			throw stop;
		})));
	}

	@Test void bidirectionalScansMatchJavaLists() throws Exception {
		for (int n:new int[] {0,1,16,17,257,4101}) {
			var bytes=Format.encodeMultiCell(build(n).getData(),true);
			var decoded=(AVector<?>)CVMEncoder.INSTANCE.decodeMultiCell(bytes);
			AOrderedTree<CVMLong,CVMLong> tree=BTree.wrap(decoded,ASC);
			var entries=new ArrayList<MapEntry<CVMLong,CVMLong>>();
			for (var entry:tree) entries.add(entry);
			assertEquals(n,entries.size());
			assertThrows(IndexOutOfBoundsException.class,()->tree.listIterator(-1));
			assertThrows(IndexOutOfBoundsException.class,()->tree.iterator(n+1L));
			assertThrows(NoSuchElementException.class,tree.listIterator()::previous);
			assertThrows(NoSuchElementException.class,tree.listIterator(n)::next);
			if (n==0) continue;
			var reverse=tree.listIterator(n);
			for (int i=n;i>0;i--) assertEquals(key(i-1),reverse.previous().getKey());

			var random=new Random(843);
			for (int t=0;t<50;t++) {
				int start=random.nextInt(n+1);
				var expected=entries.listIterator(start);
				var actual=tree.listIterator(start);
				for (int i=0;i<80;i++) {
					assertEquals(expected.hasNext(),actual.hasNext());
					assertEquals(expected.hasPrevious(),actual.hasPrevious());
					assertEquals(expected.nextIndex(),actual.nextIndex());
					assertEquals(expected.previousIndex(),actual.previousIndex());
					if (!expected.hasPrevious() || (expected.hasNext() && random.nextBoolean())) {
						assertEquals(expected.next(),actual.next());
					} else {
						assertEquals(expected.previous(),actual.previous());
					}
				}
			}
			var scan=tree.iterator();
			var first=scan.next();
			assertThrows(UnsupportedOperationException.class,scan::remove);
			assertThrows(UnsupportedOperationException.class,()->scan.add(first));
			assertThrows(UnsupportedOperationException.class,()->scan.set(first));
		}
	}

	@Test void positionalSlicesAndKeyRanges() throws InvalidDataException {
		int n=4101;
		var tree=build(n);
		tree.validate();
		assertSame(tree,tree.slice(0,n));
		assertNull(tree.slice(-1,0));
		assertNull(tree.slice(1,0));
		assertNull(tree.slice(1,n+1));
		assertThrows(IndexOutOfBoundsException.class,()->tree.entryAt(-1));
		assertThrows(IndexOutOfBoundsException.class,()->tree.entryAt(n));
		assertThrows(IndexOutOfBoundsException.class,()->tree.forEach(-1,0,(k,v)->fail()));
		assertThrows(IndexOutOfBoundsException.class,()->tree.forEach(1,0,(k,v)->fail()));
		assertThrows(IndexOutOfBoundsException.class,()->tree.forEach(0,n+1,(k,v)->fail()));
		tree.forEach(n,n,(k,v)->fail());
		var random=new Random(7708);
		for (int t=0;t<350;t++) {
			int start=random.nextInt(n+1);
			int end=Math.min(n,start+random.nextInt(t%2==0 ? 36 : n+1));
			var slice=tree.slice(start,end);
			slice.validate();
			assertEquals(end-start,slice.count());
			var actual=new ArrayList<CVMLong>();
			tree.forEachRange(key(start),key(end),(k,v)->actual.add(v));
			var byPosition=new ArrayList<CVMLong>();
			tree.forEach(start,end,(k,v)->byPosition.add(v));
			assertEquals(actual,byPosition);
			assertEquals(slice.count(),actual.size());
			for (int i=0;i<actual.size();i++) {
				assertEquals(key(2L*(start+i)),actual.get(i));
				assertEquals(key(start+i),slice.entryAt(i).getKey());
			}
			slice.assoc(key(end),key(-1)).dissoc(key(start)).validate();
		}
	}

	@Test void appendOccupancyAndRootCollapse() throws InvalidDataException {
		var tree=build(10000);
		tree.validate();
		// The left neighbour shares an overflowing right leaf. At least 75%
		// average occupancy after a long series of monotonic inserts.
		assertTrue(leafCount(tree.getData())*12<=tree.count());
		for (int i=0;i<10000;i++) {
			int k=(i%2==0) ? i/2 : 9999-i/2;
			tree=tree.dissoc(key(k));
			if (i%317==0 || i>=9980) tree.validate();
		}
		assertEquals(0,tree.count());
		assertEquals(Vectors.empty(),tree.getData());
	}

	private static int leafCount(AVector<?> node) {
		if (node.count()!=4 || !(node.get(3) instanceof CVMLong)) return 1;
		int n=0;
		for (var child:(AVector<?>)node.get(2)) n+=leafCount((AVector<?>)child);
		return n;
	}

	@Test void roundTripAndContinueEditing() throws Exception {
		var tree=build(1500).assoc(key(44),null).dissoc(key(10));
		Blob bytes=Format.encodeMultiCell(tree.getData(),true);
		AVector<?> decoded=(AVector<?>)CVMEncoder.INSTANCE.decodeMultiCell(bytes);
		decoded.validate();
		BTree<CVMLong,CVMLong> reopened=BTree.wrap(decoded,ASC);
		reopened.validate();
		assertEquals(tree.getData().getHash(),reopened.getData().getHash());
		assertEquals(43,reopened.seek(key(44)));
		IIndexTest.checkSingle(reopened,new CVMLong[] {key(44)},(ACell)null);
		IIndexTest.checkSingle(reopened,new CVMLong[] {key(10)});
		var edited=reopened.assoc(key(1500),key(77)).dissoc(key(44));
		edited.validate();
		assertEquals(key(77),edited.get(key(1500)));
		assertNull(edited.getEntry(key(44)));
		assertNull(reopened.getEntry(key(1500)));
		assertEquals(key(2998),reopened.get(key(1499)));
	}

	@Test void nestedRootsRoundTripWithIndependentOrders() throws Exception {
		var desc=ASC.reversed();
		BTree<CVMLong,CVMLong> inner=BTree.empty(desc);
		for (int i=0;i<64;i++) inner=inner.assoc(key(i),key(2*i));
		BTree<CVMLong,AVector<ACell>> outer=BTree.empty(ASC);
		outer=outer.assoc(key(1),inner.getData()).assoc(key(2),Vectors.empty());

		Blob bytes=Format.encodeMultiCell(outer.getData(),true);
		var root=(AVector<?>)CVMEncoder.INSTANCE.decodeMultiCell(bytes);
		root.validate();
		BTree<CVMLong,AVector<ACell>> reopened=BTree.wrap(root,ASC);
		reopened.validate();
		assertTrue(Cells.equals(outer.getData(),root));
		BTree<CVMLong,CVMLong> nested=BTree.wrap(reopened.get(key(1)),desc);
		nested.validate();
		assertTrue(Cells.equals(nested.getData(),inner.getData()));
		assertEquals(key(63),nested.entryAt(0).getKey());
		assertEquals(key(42),nested.get(key(21)));
	}

	@Test void replacementPreservesOriginalKeyAndSharedBranches() throws InvalidDataException {
		var tree=build(1000);
		var before=tree.getData();
		var changed=tree.assoc(key(0),null);
		var after=changed.getData();
		assertSame(before.get(0),after.get(0));
		assertSame(before.get(1),after.get(1));
		var children=(AVector<?>)before.get(2);
		var updated=(AVector<?>)after.get(2);
		assertNotSame(children.get(0),updated.get(0));
		assertSame(children.get(1),updated.get(1));
		assertEquals(key(0),tree.get(key(0)));
		assertNull(changed.get(key(0)));
		assertSame(changed,changed.assoc(key(0),null));
		assertSame(tree,tree.dissoc(key(-1)));

		var order=Comparator.nullsFirst(Comparator.comparing(AString::toString,String.CASE_INSENSITIVE_ORDER));
		BTree<AString,CVMLong> names=BTree.empty(order);
		var first=Strings.create("Ada");
		names=names.assoc(null,key(1)).assoc(first,key(2)).assoc(Strings.create("ADA"),key(3));
		names.validate();
		assertEquals(2,names.count());
		assertSame(first,names.entryAt(1).getKey());
		assertEquals(key(3),names.get(Strings.create("ada")));
		assertEquals(key(1),names.get(null));
	}

	@Test void invalidLayoutsAndOrder() throws InvalidDataException {
		assertThrows(IllegalArgumentException.class,()->BTree.wrap(null,ASC));
		var root=build(25).getData();
		assertThrows(InvalidDataException.class,()->BTree.wrap(root,ASC.reversed()).validate());
		assertThrows(InvalidDataException.class,()->BTree.wrap(root.assoc(1,Vectors.of(8,25)),ASC).validate());
		assertThrows(InvalidDataException.class,()->BTree.wrap(root.assoc(0,Vectors.of(0,99)),ASC).validate());
		assertThrows(InvalidDataException.class,()->BTree.wrap(Vectors.of(Vectors.of(1,2),Vectors.of(1)),ASC).validate());
		assertThrows(InvalidDataException.class,()->BTree.wrap(Vectors.of(0,1),ASC).validate());
		assertThrows(InvalidDataException.class,()->BTree.wrap(root.assoc(3,key(2)),ASC).validate());
		BTree.wrap(Vectors.empty(),ASC).validate();
	}

	@Test void validateChecksChildRangesAndOccupancy() throws InvalidDataException {
		var left=build(8).getData();
		var right=build(16).getData().slice(8,16);
		var root=Vectors.<ACell>create(Vectors.of(0,8),Vectors.of(8,16),Vectors.create(left,right),key(1));
		IValidated valid=BTree.wrap(root,ASC);
		valid.validate();

		// Each leaf is sorted and the separators and counts still match.
		var overlap=left.assoc(7,Vectors.of(8,16));
		AOrderedTree<CVMLong,CVMLong> invalid=BTree.wrap(root.assoc(2,Vectors.create(overlap,right)),ASC);
		var failure=assertThrows(InvalidDataException.class,invalid::validate);
		assertSame(overlap,failure.getData());

		var shortLeft=root.assoc(2,Vectors.create(left.slice(0,7),right)).assoc(1,Vectors.of(7,15));
		assertThrows(InvalidDataException.class,BTree.wrap(shortLeft,ASC)::validate);
	}

	@Test void validateRejectsMixedLeafDepths() {
		// A valid branch and a valid leaf, with adjacent ranges and exact counts.
		var branch=build(120).getData();
		var leaf=build(8).getData();
		for (int i=0;i<8;i++) leaf=leaf.assoc(i,Vectors.of(120+i,i));
		var root=Vectors.create(Vectors.of(0,120),Vectors.of(120,128),Vectors.create(branch,leaf),key(2));
		assertThrows(InvalidDataException.class,BTree.wrap(root,ASC)::validate);
	}

	@Test void routingAndUpdatesSkipUnrelatedChildren() {
		var root=build(100).getData();
		var children=(AVector<?>)root.get(2);
		@SuppressWarnings("unchecked")
		Ref<ACell>[] refs=new Ref[children.size()];
		for (int i=0;i<refs.length;i++) {
			ACell c=children.get(i);
			refs[i]=i==0 ? Ref.get(c) : RefSoft.createForHash(c.getHash(),null);
		}
		BTree<CVMLong,CVMLong> tree=BTree.wrap(root.assoc(2,new VectorLeaf<>(refs)),ASC);
		long boundary=((AVector<?>)children.get(0)).count();
		var scan=tree.listIterator(boundary-1);
		assertEquals(key(boundary-1),scan.next().getKey());
		assertTrue(scan.hasNext());
		assertThrows(MissingDataException.class,scan::next);
		assertEquals(boundary,scan.nextIndex());
		assertEquals(key(boundary-1),scan.previous().getKey());
		assertEquals(key(boundary-1),tree.listIterator(boundary).previous().getKey());
		tree.forEach(0,boundary,(k,v)->assertEquals(key(k.longValue()*2),v));
		assertThrows(MissingDataException.class,()->tree.get(key(99)));
		assertEquals(100,tree.count());
		assertEquals(key(10),tree.entryAt(5).getValue());
		assertEquals(6,tree.seek(key(6)));
		assertEquals(101,tree.assoc(key(-1),key(3)).count());
		assertEquals(99,tree.dissoc(key(1)).count());
		assertThrows(MissingDataException.class,tree::validate);

		// Changed first leaf, unchanged missing siblings and a pruned selection.
		var changed=tree.assoc(key(1),null);
		var seen=new ArrayList<CVMLong>();
		tree.visitDifferences(changed,(a,b)->seen.add(a.getKey()));
		assertEquals(Arrays.asList(key(1)),seen);
		seen.clear();
		tree.visitDifferences(build(0),build(3),(a,b)->seen.add(a.getKey()));
		assertEquals(Arrays.asList(key(0),key(1),key(2)),seen);
		BTree.<CVMLong,CVMLong>wrap(root,ASC).visitDifferences(tree,(a,b)->fail("Equal cached branches must be skipped"));
	}

	@Test void splittingALeafDoesNotLoadItsValues() throws InvalidDataException {
		@SuppressWarnings("unchecked")
		Ref<ACell>[] refs=new Ref[16];
		AVector<ACell> root=Vectors.empty();
		for (int i=0;i<refs.length;i++) {
			refs[i]=RefSoft.createForHash(Blob.wrap(new byte[200+i]).getHash(),null);
			root=root.append(MapEntry.fromRefs(Ref.get(key(i)),refs[i]));
		}
		BTree<CVMLong,ACell> tree=BTree.wrap(root,ASC);
		var split=tree.assoc(key(-1),key(7));
		split.validate();
		assertEquals(17,split.count());
		assertEquals(key(7),split.get(key(-1)));
		assertSame(refs[15],split.entryAt(16).getValueRef());
		var scan=split.listIterator(1);
		for (int i=0;i<refs.length;i++) assertSame(refs[i],scan.next().getValueRef());
		for (int i=refs.length-1;i>=0;i--) assertSame(refs[i],scan.previous().getValueRef());
		assertThrows(MissingDataException.class,()->split.get(key(15)));
	}

	@Test void smallLeavesAreBarePairsEvenAfterDecoding() throws Exception {
		for (int n=0;n<=16;n++) {
			var tree=build(n);
			var root=tree.getData();
			assertEquals(n,root.count());
			for (int i=0;i<n;i++) assertEquals(Vectors.of(i,i*2),root.get(i));
			var decoded=(AVector<?>)CVMEncoder.INSTANCE.decodeMultiCell(Format.encodeMultiCell(root,true));
			BTree<CVMLong,CVMLong> restored=BTree.wrap(decoded,ASC);
			restored.validate();
			assertEquals(n,restored.count());
			for (int i=0;i<n;i++) assertEquals(key(i*2),restored.get(key(i)));
			if (n>=2) {
				var updated=restored.assoc(key(0),null);
				assertSame(decoded.get(1),updated.getData().get(1));
				assertNull(updated.getEntry(key(0)).getValue());
				assertSame(updated,updated.assoc(key(0),null));
				updated.dissoc(key(1)).validate();
			}
		}
	}

	@Test void compositeKeysAtEmbeddingBoundary() throws Exception {
		var rng=new Random(300);
		var a=Blob.createRandom(rng,32);
		var b=Blob.createRandom(rng,32);
		var c=Blob.createRandom(rng,32);
		var value=Blob.createRandom(rng,32);
		AVector<Blob> triple=Vectors.create(a,b,c);
		var bytes=Comparator.<Blob>naturalOrder();
		var order=VectorComparator.of(bytes,bytes,bytes);
		BTree<AVector<Blob>,Blob> tree=BTree.empty(order);
		tree=tree.assoc(triple,value).assoc(Vectors.create(a,c,b),value);
		var root=tree.getData();
		assertFalse(root.isEmbedded());
		assertEquals(140,root.get(0).getEncodingLength());
		assertTrue(root.getElementRef(0).isEmbedded());
		assertTrue(root.getElementRef(1).isEmbedded());
		var decoded=(AVector<?>)CVMEncoder.INSTANCE.decodeMultiCell(Format.encodeMultiCell(root,true));
		BTree<AVector<Blob>,Blob> restored=BTree.wrap(decoded,order);
		restored.validate();
		assertEquals(value,restored.get(triple));
		var larger=restored.assoc(triple,Blob.createRandom(rng,33));
		assertFalse(larger.getEntry(triple).isEmbedded());
		assertEquals(141,larger.getEntry(triple).getEncodingLength());
	}

	@Test void standaloneLeafPromotesAndCollapses() throws InvalidDataException {
		AVector<ACell> pairs=Vectors.empty();
		for (int i=0;i<16;i++) pairs=pairs.append(Vectors.of(i,i+1));
		BTree<CVMLong,CVMLong> leaf=BTree.wrap(pairs,ASC);
		leaf.validate();
		assertSame(pairs,leaf.getData());
		assertEquals(key(6),leaf.get(key(5)));
		var branch=leaf.assoc(key(16),key(17));
		branch.validate();
		assertEquals(key(1),branch.getData().get(3));
		assertEquals(pairs,branch.dissoc(key(16)).getData());
	}
}
