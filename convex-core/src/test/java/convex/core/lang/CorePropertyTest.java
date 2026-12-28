package convex.core.lang;

import static convex.test.Assertions.assertCVMEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Map.Entry;

import org.junit.runner.RunWith;

import com.pholser.junit.quickcheck.From;
import com.pholser.junit.quickcheck.Property;
import com.pholser.junit.quickcheck.generator.java.lang.LongGenerator;
import com.pholser.junit.quickcheck.runner.JUnitQuickcheck;

import convex.core.cvm.Address;
import convex.core.cvm.Context;
import convex.core.cvm.Juice;
import convex.core.cvm.ops.Constant;
import convex.core.data.ACell;
import convex.core.data.ADataStructure;
import convex.core.data.AList;
import convex.core.data.ASequence;
import convex.core.data.ASet;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.BlobsTest;
import convex.core.data.Lists;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.Symbol;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.impl.CoreFn;
import convex.core.util.Utils;
import convex.test.generators.AddressGen;
import convex.test.generators.ListGen;
import convex.test.generators.SetGen;
import convex.test.generators.ValueGen;
import convex.test.generators.VectorGen;

/**
 * Set of generative tests for Runtime functions
 * 
 * Generally grouped according to generated input types. The idea is to generate random sets of parameter
 * values and check that RT / core functions behave as expected.
 */
@RunWith(JUnitQuickcheck.class)
public class CorePropertyTest {
	
	private void doDataStructureTests(ADataStructure<ACell> a) {
		long n=RT.count(a);

		assertTrue(RT.bool(a));
		
		ASet<ACell> uniqueVals=RT.castSet(a);
		long ucount=RT.count(uniqueVals);
		assertTrue(ucount<=n);
		
		if (n>0) {
			assertTrue(ucount>0);
		} else if (a.isCanonical()) {
			// A canonical empty structure is the shared empty instance
			assertSame(a.empty(),a);
		} else {
			assertEquals(a.empty(),a);
		}
	}

	private void doSequenceTests(ASequence<ACell> a)  {
		doDataStructureTests(a);
		
		long n=RT.count(a);
		
		assertSame(a,RT.sequence(a));
		
		// bounds exceptions
		assertThrows(IndexOutOfBoundsException.class,()->RT.nth(a,n));
		assertThrows(IndexOutOfBoundsException.class,()->RT.nth(a,-1));
	}
	
	/**
	 * Tests for objects that can be coerced into sequences
	 * @param a
	 */
	private void doSequenceableTests(ACell a) {
		ASequence<ACell> seq=RT.sequence(a);
		doSequenceTests(seq);
	}
	
	@SuppressWarnings({ "rawtypes", "unchecked" })
	@Property
	public void testListFunctions(@From(ListGen.class) AList a) {
		doSequenceTests(a);
		
		assertSame(Lists.empty(),a.empty());
		
		AString foos=Strings.create("foo");
		ASequence<ACell> ca=RT.cons(foos, a);
		assertEquals(foos,ca.get(0));
		// assertEquals(a,RT.next(ca)); // TODO BUG: broken for big lists / vectors
		assertEquals(ca,a.conj(foos));
	}
	
	@SuppressWarnings({ "rawtypes", "unchecked" })
	@Property
	public void testVectorFunctions(@From(VectorGen.class) AVector a) {
		doSequenceTests(a);
		
		assertEquals(a,RT.vec(a)); 
		assertSame(Vectors.empty(),a.empty());
	
		AString foos=Strings.create("foo");
		long n=RT.count(a);
		AVector<ACell> ca=a.conj(foos);
		assertEquals(foos,RT.nth(ca,n));
	}
	
	private void doAddressTests(Address a) {
		assertSame(a,RT.castAddress(a));
		long n=RT.count(a);
		
		Blob b=a.toFlatBlob();
		assertEquals(b,RT.castBlob(a));
		assertEquals(a.toHexString(),b.toHexString());
		
		// Check a byte in the Address
		assertSame(CVMLong.forByte(a.byteAt(6)),RT.nth(a, 6));
		
		assertThrows(IndexOutOfBoundsException.class,()->RT.nth(a,-1));
		assertThrows(IndexOutOfBoundsException.class,()->RT.nth(a,n));
		
		BlobsTest.doBlobTests(b);
	}
	
	@Property
	public void testAddressFunctions(@From(AddressGen.class) Address a) {
		doAddressTests(a);
	}
	
	@SuppressWarnings({ "rawtypes", "unchecked" })
	@Property
	public void testSetFunctions(@From(SetGen.class) ASet a) {
		doSequenceableTests(a);
		
		assertSame(a,RT.castSet(a));
		assertSame(Sets.empty(),a.empty());
	
		assertEquals(a,RT.castSet(RT.sequence(a)));

		long n=RT.count(a);
		AString key=Strings.create("newkey1");
		// loop until we have a key not in set
		while(a.contains(key)) {
			key=Strings.create("newkey"+(Integer.parseInt(key.toString().substring(6))+1));
		}
		
		ASet<ACell> ca=a.conj(key);
		assertSame(CVMBool.TRUE,RT.get(ca, key));
		assertEquals(n+1, RT.count(ca));
		assertFalse(a.containsKey(key));
		assertTrue(ca.containsKey(key));
	}
	
	@Property 
	public void testLongFunctions(@From(LongGenerator.class) Long a) {
		CVMLong ca=CVMLong.create(a);
		
		long v=a;
		assertEquals(Long.toString(v),RT.str(ca).toString());
		assertSame(CVMLong.create(0xff&v),RT.castByte(ca));
		assertCVMEquals(v+1,ca.inc().longValue());
		assertCVMEquals(v-1,ca.dec().longValue());
	
		CVMLong[] args=new CVMLong[] {ca};
		assertEquals(-v,RT.minus(args).longValue());
		assertEquals(v,RT.plus(args).longValue());
		assertEquals(v,RT.multiply(args).longValue());
		assertEquals(1.0/v,RT.divide(args).doubleValue());
		
		assertSame(CVMBool.TRUE,RT.lt(args));
		assertSame(CVMBool.TRUE,RT.gt(args));
		assertSame(CVMBool.TRUE,RT.le(args));
		assertSame(CVMBool.TRUE,RT.ge(args));
		assertSame(CVMBool.TRUE,RT.eq(args));
		
		assertTrue(Utils.bool(a)); // longs are always truthy
		
		assertNull(RT.count(a));
		assertNull(RT.vec(a));
	}
	
	@SuppressWarnings("exports")
	@Property 
	public void testCoreArgs(@From(VectorGen.class) AVector<@From(ValueGen.class) ACell> a) throws IOException {
		Context ctx=new CoreGenesisTest().context();
		long initialJuice=ctx.getJuiceUsed();

		// CORE_FORMS is a HashMap keyed by Symbols, whose hashes are salted per JVM, so
		// this order differs on every run. The same argument cells pass through every
		// function, and the first to touch a lazy cell (such as a blob-backed big integer)
		// changes its representation for the rest. A representation-dependent bug can
		// therefore fail on one JVM and pass on another with the same seed: reproduce it
		// with fresh arguments for each function, or against the suspect function alone.
		for (Entry<Symbol, ACell> e: Core.CORE_FORMS.entrySet()) {
			Symbol sym=e.getKey();
			ACell val=e.getValue();
			CoreFn<?> f=(CoreFn<?>)val;
			
			Context c=ctx.fork();
			c=f.invoke(c, a.toCellArray());
			
			if (c.isExceptional()) continue;
			if (f==Core.SCHEDULE_STAR) {
				// Scheduling reserves memory, accounted for on transaction completion.
				// In v0 its direct Juice charge is only for the delay and can be zero.
				long now=ctx.getTimeStamp().longValue();
				long scheduledTime=Math.max(now,RT.ensureLong(a.get(0)).longValue());
				long delayJuice=(scheduledTime-now)/Juice.SCHEDULE_MILLIS_PER_JUICE_UNIT;
				assertEquals(delayJuice,c.getJuiceUsed()-initialJuice);
				assertCVMEquals(scheduledTime,c.getResult());
				assertTrue(c.getState().getMemorySize()>ctx.getState().getMemorySize(),
					"Scheduling must allocate state to be charged by memory accounting");
			} else {
				assertTrue(c.getJuiceUsed()>initialJuice,()->"Juice for core function: "+sym);
			}
		}
	}

	@org.junit.Test
	public void testScheduleArgsResourceAccounting() throws IOException {
		// Deterministically cover the successful zero-Juice case found by generation,
		// as well as a future schedule with a non-zero delay charge.
		testCoreArgs(Vectors.of(CVMLong.create(-4),Constant.of(CVMLong.ONE)));
		long now=new CoreGenesisTest().context().getTimeStamp().longValue();
		testCoreArgs(Vectors.of(CVMLong.create(now+Juice.SCHEDULE_MILLIS_PER_JUICE_UNIT),
			Constant.of(CVMLong.ONE)));
	}
	
	@Property 
	public void testLongMaths(@From(LongGenerator.class) Long a, @From(LongGenerator.class) Long b) {

		CVMLong ca=CVMLong.create(a);
		CVMLong cb=CVMLong.create(b);

		
		CVMLong[] args=new CVMLong[] {ca,cb};
		assertEquals(a+b,RT.plus(args).longValue());
		assertEquals(a*b,RT.multiply(args).longValue());
		assertEquals(a-b,RT.minus(args).longValue());
		assertEquals(((double)a)/((double)b),RT.divide(args).doubleValue());
		
		assertSame(CVMBool.create(a<b),RT.lt(args));
		assertSame(CVMBool.create(a>b),RT.gt(args));
		assertSame(CVMBool.create(a<=b),RT.le(args));
		assertSame(CVMBool.create(a>=b),RT.ge(args));
		assertSame(CVMBool.create(a.equals(b)),RT.eq(args));
		// assertEquals(a!=b,RT.ne(args)); // TODO: do we need this?
	}
	
}
