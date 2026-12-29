package convex.core.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;

import org.junit.runner.RunWith;

import com.pholser.junit.quickcheck.From;
import com.pholser.junit.quickcheck.Property;
import com.pholser.junit.quickcheck.runner.JUnitQuickcheck;

import convex.core.data.prim.CVMBigInteger;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.lang.impl.ADataFn;
import convex.test.generators.AnyMapGen;
import convex.test.generators.CollectionGen;
import convex.test.generators.DenseRecordGen;
import convex.test.generators.RecordGen;
import convex.test.generators.StringGen;
import convex.test.generators.ValueGen;
import convex.test.generators.VectorGen;

/** Compare index access paths with values obtained by enumeration. */
@RunWith(JUnitQuickcheck.class)
public class IndexPropertyTest {

	private static <K extends ACell> void check(IAssociative<K,?> index, K[] keys, ACell... expected) {
		assertInstanceOf(IUniqueIndex.class,index);
		K key=keys[0];
		assertEquals(expected.length==1,index.containsKey(key));
		ACell missing=index instanceof ASet ? CVMBool.FALSE : null;
		assertEquals(expected.length==1 ? expected[0] : missing,index.get(key));
		IIndexTest.checkSingle(index,keys,expected);
		if (index instanceof ACell value && value.isCVMValue()) {
			var fn=assertInstanceOf(ADataFn.class,RT.castFunction(value));
			assertInstanceOf(IUniqueIndex.class,fn);
			assertIterableEquals(Arrays.asList(expected),fn.getMatches(key));
		}
	}

	@Property
	public void collections(@From(CollectionGen.class) ACollection<@From(ValueGen.class) ACell> data,
			@From(ValueGen.class) ACell probe) {
		if (data instanceof ASequence<ACell> seq) {
			var array=Vectors.wrap(seq.toCellArray());
			long i=0;
			for (ACell value:seq) {
				CVMLong[] keys={CVMLong.create(i++)};
				check(seq,keys,value);
				check(array,keys,value);
			}
			assertEquals(seq.count(),i);
			check(seq,new CVMLong[] {CVMLong.create(-1)});
			check(seq,new CVMLong[] {CVMLong.create(i)});
		} else {
			ASet<ACell> set=(ASet<ACell>)data;
			for (ACell value:set) check(set,new ACell[] {value},CVMBool.TRUE);
			check(set.exclude(probe),new ACell[] {probe});
		}
	}

	private static void entries(AMap<ACell,ACell> map) {
		for (long i=0;i<map.count();i++) {
			var entry=map.entryAt(i);
			check(map,new ACell[] {entry.getKey()},entry.getValue());
		}
	}

	@Property
	public void maps(@From(AnyMapGen.class) AMap<@From(ValueGen.class) ACell,@From(ValueGen.class) ACell> map,
			@From(ValueGen.class) ACell probe) {
		entries(map);
		check(map.dissoc(probe),new ACell[] {probe});
	}

	@Property
	public void records(@From(RecordGen.class) ARecord<@From(ValueGen.class) ACell,@From(ValueGen.class) ACell> record) {
		entries(record);
	}

	@Property
	public void radixAliases(@From(StringGen.class) AString key, @From(ValueGen.class) ACell value) {
		Index<ABlobLike<?>,ACell> index=Index.create(key,value);
		ABlob bytes=key.toBlob();
		ABlob other=bytes.isEmpty() ? Blob.fromHex("00") : Blob.EMPTY;
		index=index.assoc(other,null);
		check(index,new ABlobLike<?>[] {other},(ACell)null);
		// CAD003 compares the first 255 bytes across blob-like key types.
		check(index,new ABlobLike<?>[] {bytes.slice(0,Math.min(255,bytes.count()))},value);
	}

	@Property
	public void rawFields(@From(DenseRecordGen.class) DenseRecord record) {
		assertFalse(record.isCVMValue());
		var visited=new ArrayList<MapEntry<CVMLong,ACell>>();
		record.forEach((k,v)->visited.add(MapEntry.create(k,v)));
		assertEquals(record.count(),visited.size());
		var keys=record.getKeys();
		var set=record.keySet();
		assertEquals(record.count(),keys.count());
		assertEquals(record.count(),set.size());
		for (long i=0;i<record.count();i++) {
			CVMLong key=CVMLong.create(i);
			assertEquals(record.entryAt(i),visited.get((int)i));
			assertEquals(key,keys.get(i));
			assertTrue(set.contains(key));
			check(record,new CVMLong[] {key},record.values().get(i));
			BigInteger number=BigInteger.valueOf(i);
			for (var alias:new CVMBigInteger[] {CVMBigInteger.wrap(number),CVMBigInteger.wrap(number.toByteArray())}) {
				assertTrue(record.containsKey(alias));
				assertEquals(record.values().get(i),record.get(alias));
				var entry=record.getEntry(alias);
				assertEquals(record.entryAt(i),entry);
				assertInstanceOf(CVMLong.class,entry.getKey());
			}
		}
		check(record,new CVMLong[] {CVMLong.create(record.count())});
		assertNull(record.getEntry(CVMBigInteger.wrap(BigInteger.ONE.shiftLeft(64))));
	}

	/** Check each packed prefix against a scan in byte order, including absent keys. */
	@Property
	public void packedPrefixes(@From(VectorGen.class) AVector<@From(ValueGen.class) ACell> source, int position) {
		Index<Blob,ACell> data=Index.none();
		int count=Math.min(source.size(),256);
		for (int i=0;i<count;i++) {
			data=data.assoc(Blob.wrap(new byte[] {(byte)(i/16),(byte)(i/4),(byte)i}),source.get(i));
		}
		int p=Math.floorMod(position,count+1);
		var index=SegmentedIndex.create(data,1,1,1);
		Blob[] keys={Blob.forByte((byte)(p/16)),Blob.forByte((byte)(p/4)),Blob.forByte((byte)p)};
		for (int n=0;n<=3;n++) {
			var expected=new ArrayList<ACell>();
			for (int i=0;i<count;i++) {
				if (n>=1 && i/16!=p/16) continue;
				if (n>=2 && i/4!=p/4) continue;
				if (n==3 && i!=p) continue;
				expected.add(source.get(i));
			}
			var prefix=Arrays.copyOf(keys,n);
			assertIterableEquals(expected,index.getMatchesForKeys(prefix));
			var visited=new ArrayList<ACell>();
			index.forEachMatchKeys(Vectors.create(prefix),visited::add);
			assertEquals(expected,visited);
		}
	}

	/** Group positions by parity. A scan of the source is independent of the nested maps. */
	@Property
	public void prefixes(@From(VectorGen.class) AVector<@From(ValueGen.class) ACell> source, int position) {
		AMap<ACell,ACell> groups=Maps.empty();
		for (long i=0;i<source.count();i++) {
			var parity=CVMLong.create(i%2);
			AMap<ACell,ACell> group=groups.getIn(parity);
			if (group==null) group=Maps.empty();
			groups=groups.assoc(parity,group.assoc(CVMLong.create(i),source.get(i)));
		}
		var index=new SegmentedIndexTest.Groups(2,groups);
		int p=Math.floorMod(position,source.size()+1);
		var key=Vectors.of(p%2,p);
		for (int n=0;n<=2;n++) {
			var prefix=key.slice(0,n);
			var expected=new ArrayList<ACell>();
			for (int i=0;i<source.size();i++) {
				if (n>=1 && i%2!=p%2) continue;
				if (n==2 && i!=p) continue;
				expected.add(source.get(i));
			}
			var actual=new ArrayList<ACell>();
			index.forEachMatchKeys(prefix,actual::add);
			assertIterableEquals(actual,index.getMatchesForKeys(prefix.toCellArray()));
			// No order requirement across segments. Remove one occurrence per match.
			for (ACell value:actual) assertTrue(expected.remove(value));
			assertTrue(expected.isEmpty());
		}
	}
}
