package convex.lattice.generic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Set;
import java.util.function.BiPredicate;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.data.SignedData;
import convex.lattice.ALattice;
import convex.lattice.LatticeContext;
import convex.lattice.LatticeTest;

public class GenericLatticeTest {

	@Test public void projectionSelectsDeclaredBranchesWithoutMergingTheirValues() {
		var app=KeyedLattice.create(Keywords.FOO,MaxLattice.INSTANCE);
		var root=KeyedLattice.create(Keywords.APP,app);
		var signed=KP1.signData(Index.of(Keywords.BAR,CVMLong.ONE));
		Index<Keyword,ACell> full=Index.of(Keywords.APP,Index.of(Keywords.FOO,signed,Keywords.BAR,CVMLong.TWO),
			Keywords.FS,Maps.empty());
		var selected=root.project(full);
		assertEquals(Index.of(Keywords.APP,Index.of(Keywords.FOO,signed)),selected);
		assertSame(selected,root.project(selected));
		assertEquals(Index.none(),root.project(Index.of(Keywords.APP,Maps.empty())));
		assertTrue(app.project(Index.of(Keywords.FOO,null)).containsKey(Keywords.FOO));
		assertNull(root.project(null));
	}

	@Test public void replacingARegionRuleCannotLeaveTheOldMergeActive() {
		var key=Keyword.intern("region");
		var original=KeyedLattice.create(key,MaxLattice.INSTANCE);
		var blocked=ReservedLattice.create("Not served");
		var replaced=original.addLattice(key,blocked);
		Index<Keyword,ACell> own=Index.of(key,CVMLong.ONE);
		Index<Keyword,ACell> incoming=Index.of(key,CVMLong.TWO);
		assertSame(blocked,replaced.path(key));
		assertSame(own,replaced.merge(own,incoming));
		assertSame(own,replaced.merge(LatticeContext.EMPTY,own,incoming));
		assertEquals(incoming,original.merge(own,incoming));
		assertSame(MaxLattice.INSTANCE,original.path(key));
	}
	
	AKeyPair KP1 = AKeyPair.createSeeded(56756785);
	AKeyPair KP2 = AKeyPair.createSeeded(756778);
	

	@Test public void testLatticeAPI() {
		
		ALattice<AHashMap<ACell,AInteger>> l=MapLattice.create(MaxLattice.create());
		
		assertSame(Maps.empty(), l.merge(Maps.empty(), null));
		
		assertEquals(Maps.of(1,2,3,4), l.merge(Maps.of(1,2), Maps.of(3,4)));

		assertEquals(Maps.of(1,6,2,10), l.merge(Maps.of(1,3,2,10), Maps.of(1,6,2,5)));
	}

	@Test public void nilMapKeysUseTheChildMerge() {
		MapLattice<ACell,AInteger> lattice=MapLattice.create(MaxLattice.INSTANCE);
		AHashMap<ACell,AInteger> first=Maps.of(null,CVMLong.ONE);
		AHashMap<ACell,AInteger> second=Maps.of(null,CVMLong.TWO);
		for (LatticeContext context:new LatticeContext[]{null,LatticeContext.EMPTY}) {
			java.util.function.BinaryOperator<AHashMap<ACell,AInteger>> merge=context==null
				?lattice::merge:(own,other) -> lattice.merge(context,own,other);
			assertEquals(first,merge.apply(Maps.empty(),first));
			assertEquals(first,merge.apply(null,first));
			assertEquals(first,merge.apply(first,Maps.empty()));
			assertEquals(second,merge.apply(first,second));
			assertEquals(second,merge.apply(second,first));
		}
	}

	@Test public void nilMapKeysDoNotBypassChildPolicy() {
		MapLattice<ACell,ACell> lattice=MapLattice.create(ReservedLattice.create("Not served"));
		AHashMap<ACell,ACell> incoming=Maps.of(null,CVMLong.ONE);
		assertEquals(Maps.empty(),lattice.merge(null,incoming));
		assertEquals(Maps.empty(),lattice.merge(LatticeContext.EMPTY,null,incoming));
	}

	/**
	 * #561: merging a foreign map into an absent (null) own must validate each child through
	 * the value lattice, not accept the map wholesale. A wrong-typed grandchild is rejected
	 * (the child merge throws) rather than being committed to wedge later merges.
	 */
	@SuppressWarnings({"unchecked","rawtypes"})
	@Test public void testForeignChildValidatedOnNullOwnMerge() {
		MapLattice<ACell, AInteger> l = MapLattice.create(MaxLattice.create());

		// Well-typed foreign map merges into null own (value-equal to the input)
		AHashMap good = Maps.of(Strings.create("a"), CVMLong.create(5));
		assertEquals(good, l.merge(null, good));

		// Wrong-typed value (AString where AInteger is required) is now validated and rejected
		// via the child MaxLattice merge, instead of being accepted wholesale on first merge.
		AHashMap hostile = Maps.of(Strings.create("a"), Strings.create("not-an-int"));
		assertThrows(ClassCastException.class, () -> l.merge(null, hostile));
	}
	
	
	/**
	 * Tests for example lattices
	 */
	@Test public void testLatticeExamples() {
		LatticeTest.doLatticeTest(MaxLattice.create(),CVMLong.ONE, CVMLong.MAX_VALUE);

		LatticeTest.doLatticeTest(MapLattice.create(MaxLattice.create()),Maps.of(1,2,3,4,5,6), Maps.of(1,10,5,0,6,7), 1);

		LatticeTest.doLatticeTest(SignedLattice.create(MaxLattice.create()),KP1.signData(CVMLong.ONE), KP1.signData(CVMLong.MAX_VALUE));

		LatticeTest.doLatticeTest(SetLattice.create(),Sets.of(1,2,3,4),Sets.of(3,4,5,6));

		LatticeTest.doLatticeTest(KeyedLattice.create("foo",MaxLattice.create(),"bar",SetLattice.create()),Index.of(Keywords.FOO,CVMLong.ONE), Index.of(Keywords.BAR,Sets.of(1,2)), Keywords.FOO);

		LatticeTest.doLatticeTest(CompareLattice.create((AInteger a,AInteger b)->a.compareTo(b)),CVMLong.ONE, CVMLong.MAX_VALUE);

		LatticeTest.doLatticeTest(MinLattice.create(), CVMLong.ONE, CVMLong.TWO);

		LatticeTest.doLatticeTest(FunctionLattice.create((AInteger a, AInteger b) -> (a.compareTo(b) >= 0) ? a : b), CVMLong.ONE, CVMLong.TWO);

		LatticeTest.doLatticeTest(LWWLattice.INSTANCE,
			Maps.of(LWWLattice.KEY_TIMESTAMP, CVMLong.create(100), Keyword.intern("data"), Strings.create("a")),
			Maps.of(LWWLattice.KEY_TIMESTAMP, CVMLong.create(200), Keyword.intern("data"), Strings.create("b")));

		LatticeTest.doLatticeTest(LWWLattice.create(v -> ((CVMLong)v).longValue()), CVMLong.create(100), CVMLong.create(200));

		LatticeTest.doLatticeTest(TupleLattice.create(MaxLattice.create(), SetLattice.create()),
			(AVector<ACell>) Vectors.of(CVMLong.ONE, Sets.of(1, 2)),
			(AVector<ACell>) Vectors.of(CVMLong.TWO, Sets.of(2, 3)), 0);

		LatticeTest.doLatticeTest(VectorLattice.create(MaxLattice.create()),
			Vectors.of(1, 5, 3), Vectors.of(4, 2, 6), 0);
	}

	@Test
	public void testSignedLatticeWithContext() {
		AKeyPair kp = AKeyPair.createSeeded(8100);
		CVMLong ts = CVMLong.create(100);
		LatticeContext ctx = LatticeContext.create(ts, kp);

		// Create signed lattice (without setting keypair on instance)
		SignedLattice<AInteger> sl = SignedLattice.<AInteger>create(MaxLattice.create());

		// Create signed values
		SignedData<AInteger> sd1 = kp.signData(CVMLong.create(10));
		SignedData<AInteger> sd2 = kp.signData(CVMLong.create(20));

		// Merge using context - should get max value (20) with valid signature
		SignedData<AInteger> result = sl.merge(ctx, sd1, sd2);

		assertEquals(CVMLong.create(20), result.getValue());
		assertTrue(result.checkSignature());
	}

	/**
	 * A merge that synthesises a new value (rather than selecting one of its inputs)
	 * must sign the result as the owner. With an authorised signer it converges.
	 */
	@Test
	public void testSignedLatticeSynthesisWithAuthorisedSigner() {
		AKeyPair kp = AKeyPair.createSeeded(8101);
		AccountKey owner = kp.getAccountKey();
		SignedLattice<ASet<CVMLong>> sl =
			SignedLattice.<ASet<CVMLong>>create(SetLattice.create()).withOwner(owner);

		SignedData<ASet<CVMLong>> sd1 = kp.signData(Sets.of(CVMLong.ONE));
		SignedData<ASet<CVMLong>> sd2 = kp.signData(Sets.of(CVMLong.TWO));

		SignedData<ASet<CVMLong>> result =
			sl.merge(LatticeContext.create(null, kp), sd1, sd2);

		assertEquals(Sets.of(CVMLong.ONE, CVMLong.TWO), result.getValue());
		assertEquals(owner, result.getAccountKey());
		assertTrue(result.checkSignature());
	}

	/**
	 * The same merge without an authorised signer must retain the own value rather
	 * than mis-signing it or throwing: a merge of validly signed data may not fail
	 * merely because this node cannot author the result on the owner's behalf.
	 */
	@Test
	public void testSignedLatticeSynthesisKeepsOwnWithoutSigner() {
		AKeyPair owner = AKeyPair.createSeeded(8102);
		AKeyPair stranger = AKeyPair.createSeeded(8103);
		SignedLattice<ASet<CVMLong>> sl = SignedLattice.<ASet<CVMLong>>create(SetLattice.create())
			.withOwner(owner.getAccountKey());

		SignedData<ASet<CVMLong>> sd1 = owner.signData(Sets.of(CVMLong.ONE));
		SignedData<ASet<CVMLong>> sd2 = owner.signData(Sets.of(CVMLong.TWO));

		// No signer at all
		assertSame(sd1, sl.merge(LatticeContext.EMPTY, sd1, sd2));
		// A signer, but not one authorised for this owner
		assertSame(sd1, sl.merge(LatticeContext.create(null, stranger), sd1, sd2));
		// The unowned two-argument merge cannot synthesise either
		assertSame(sd1, sl.merge(sd1, sd2));
	}

	/**
	 * An OwnerLattice merge over a synthesising value lattice converges the owners it
	 * can author and retains the rest, rather than aborting the whole merge.
	 */
	@Test
	public void testOwnerLatticeMergePartialSynthesis() {
		AKeyPair alice = AKeyPair.createSeeded(8104);
		AKeyPair bob = AKeyPair.createSeeded(8105);
		OwnerLattice<ASet<CVMLong>> lattice = OwnerLattice.create(SetLattice.create());

		AHashMap<ACell, SignedData<ASet<CVMLong>>> own = Maps.of(
			alice.getAccountKey(), alice.signData(Sets.of(CVMLong.ONE)),
			bob.getAccountKey(), bob.signData(Sets.of(CVMLong.ONE)));
		AHashMap<ACell, SignedData<ASet<CVMLong>>> other = Maps.of(
			alice.getAccountKey(), alice.signData(Sets.of(CVMLong.TWO)),
			bob.getAccountKey(), bob.signData(Sets.of(CVMLong.TWO)));

		// This node holds Alice's key only
		AHashMap<ACell, SignedData<ASet<CVMLong>>> merged =
			lattice.merge(LatticeContext.create(null, alice), own, other);

		SignedData<ASet<CVMLong>> aliceSlot = merged.get(alice.getAccountKey());
		assertEquals(Sets.of(CVMLong.ONE, CVMLong.TWO), aliceSlot.getValue());
		assertEquals(alice.getAccountKey(), aliceSlot.getAccountKey());

		SignedData<ASet<CVMLong>> bobSlot = merged.get(bob.getAccountKey());
		assertEquals(Sets.of(CVMLong.ONE), bobSlot.getValue(), "Bob's slot is retained, not mis-signed");
		assertEquals(bob.getAccountKey(), bobSlot.getAccountKey());
	}

	@Test
	public void testOwnerLatticeWithContext() {
		// Create two key pairs for two different owners
		AKeyPair kp1 = AKeyPair.createSeeded(8106);
		AKeyPair kp2 = AKeyPair.createSeeded(8107);
		CVMLong ts = CVMLong.create(100);

		// Create OwnerLattice for signed max values
		OwnerLattice<AInteger> ownerLattice = OwnerLattice.create(MaxLattice.create());

		// Create first owner's signed values
		ACell owner1 = kp1.getAccountKey();
		SignedData<AInteger> owner1Val1 = kp1.signData(CVMLong.create(10));
		AHashMap<ACell, SignedData<AInteger>> map1 = Maps.of(owner1, owner1Val1);

		// Create second owner's signed values
		ACell owner2 = kp2.getAccountKey();
		SignedData<AInteger> owner2Val1 = kp2.signData(CVMLong.create(20));
		AHashMap<ACell, SignedData<AInteger>> map2 = Maps.of(owner2, owner2Val1);

		// Merge two different owners - should combine both entries
		LatticeContext ctx1 = LatticeContext.create(ts, kp1);
		AHashMap<ACell, SignedData<AInteger>> merged = ownerLattice.merge(ctx1, map1, map2);

		assertEquals(2, merged.size(), "Merged map should have both owners");
		assertEquals(CVMLong.create(10), merged.get(owner1).getValue(), "Owner1's value should be preserved");
		assertEquals(CVMLong.create(20), merged.get(owner2).getValue(), "Owner2's value should be preserved");

		// Update owner1's value and merge again
		SignedData<AInteger> owner1Val2 = kp1.signData(CVMLong.create(30));
		AHashMap<ACell, SignedData<AInteger>> map3 = Maps.of(owner1, owner1Val2);

		LatticeContext ctx2 = LatticeContext.create(ts, kp1);
		AHashMap<ACell, SignedData<AInteger>> merged2 = ownerLattice.merge(ctx2, merged, map3);

		assertEquals(2, merged2.size(), "Merged map should still have both owners");
		assertEquals(CVMLong.create(30), merged2.get(owner1).getValue(), "Owner1's value should be updated to max (30)");
		assertEquals(CVMLong.create(20), merged2.get(owner2).getValue(), "Owner2's value should remain unchanged");

		// Verify signatures are valid
		assertTrue(merged2.get(owner1).checkSignature(), "Owner1's signature should be valid");
		assertTrue(merged2.get(owner2).checkSignature(), "Owner2's signature should be valid");
	}

	@Test
	public void testOwnerLatticeContextFallback() {
		// Test that OwnerLattice works without context (backwards compatibility)
		AKeyPair kp1 = AKeyPair.createSeeded(8108);
		AKeyPair kp2 = AKeyPair.createSeeded(8109);

		OwnerLattice<AInteger> ownerLattice = OwnerLattice.create(MaxLattice.create());

		// Create owner values
		ACell owner1 = kp1.getAccountKey();
		SignedData<AInteger> owner1Val = kp1.signData(CVMLong.create(10));
		AHashMap<ACell, SignedData<AInteger>> map1 = Maps.of(owner1, owner1Val);

		ACell owner2 = kp2.getAccountKey();
		SignedData<AInteger> owner2Val = kp2.signData(CVMLong.create(20));
		AHashMap<ACell, SignedData<AInteger>> map2 = Maps.of(owner2, owner2Val);

		// Merge without context (basic merge)
		AHashMap<ACell, SignedData<AInteger>> merged = ownerLattice.merge(map1, map2);

		assertEquals(2, merged.size(), "Merged map should have both owners");
		assertEquals(CVMLong.create(10), merged.get(owner1).getValue());
		assertEquals(CVMLong.create(20), merged.get(owner2).getValue());
	}

	@Test
	public void testOwnerLatticeRawMergeBindsDirectKeyOwner() {
		// Each owner's slot verifies its signer for its owner, so the context-free
		// merge(own, other) binds a direct-key owner to its signer exactly as the
		// context-aware overload does. See testOwnerVerificationBlobKeyMismatch.
		AKeyPair kpOwner = AKeyPair.createSeeded(8110);
		AKeyPair kpFake = AKeyPair.createSeeded(8111);

		OwnerLattice<AInteger> ownerLattice = OwnerLattice.create(MaxLattice.create());

		// Slot keyed by kpOwner but signed by kpFake — a valid signature, wrong owner
		ACell ownerKey = kpOwner.getAccountKey();
		AHashMap<ACell, SignedData<AInteger>> forged =
			Maps.of(ownerKey, kpFake.signData(CVMLong.create(42)));

		AHashMap<ACell, SignedData<AInteger>> viaRaw = ownerLattice.merge(null, forged);
		assertNull(viaRaw.get(ownerKey), "Context-free merge binds signer to a direct-key owner");

		AHashMap<ACell, SignedData<AInteger>> viaContext =
			ownerLattice.merge(LatticeContext.EMPTY, null, forged);
		assertNull(viaContext.get(ownerKey), "Context merge rejects the same value");

		AHashMap<ACell, SignedData<AInteger>> genuine =
			Maps.of(ownerKey, kpOwner.signData(CVMLong.create(42)));
		assertEquals(CVMLong.create(42), ownerLattice.merge(null, genuine).get(ownerKey).getValue());
	}

	@Test
	public void testKeyedLatticeMergeIgnoresUnregisteredKeys() {
		// AKeyedLattice merge iterates its registered keys, so an incoming key with no
		// registered child lattice is never visited and is silently dropped. This is what
		// lets independent top-level regions be adopted and retired: a node merges the
		// regions it knows and ignores the rest, rather than failing on the whole value.
		KeyedLattice lattice = KeyedLattice.create(Keywords.DATA, MaxLattice.create());

		@SuppressWarnings("unchecked")
		Index<Keyword, ACell> incoming = (Index<Keyword, ACell>) Index.EMPTY
			.assoc(Keywords.DATA, CVMLong.create(42))
			.assoc(Keyword.intern("unregistered"), CVMLong.create(99));

		Index<Keyword, ACell> merged = lattice.merge(lattice.zero(), incoming);

		assertEquals(CVMLong.create(42), merged.get(Keywords.DATA), "Registered key merges");
		assertNull(merged.get(Keyword.intern("unregistered")), "Unregistered key is dropped");
	}

	// ===== Owner verification tests =====

	@Test
	public void testOwnerVerificationBlobKeyMatch() {
		// Blob/AccountKey owner matching the signer → accepted
		AKeyPair kpOwner = AKeyPair.createSeeded(8112);
		AKeyPair kpOther = AKeyPair.createSeeded(8113);

		OwnerLattice<AInteger> ownerLattice = OwnerLattice.create(MaxLattice.create());

		// Owner map with correct signer
		ACell ownerKey = kpOwner.getAccountKey();
		SignedData<AInteger> signed = kpOwner.signData(CVMLong.create(42));
		AHashMap<ACell, SignedData<AInteger>> incoming = Maps.of(ownerKey, signed);

		// Merge with context (any context triggers verification for blob keys)
		LatticeContext ctx = LatticeContext.create(null, kpOther);
		AHashMap<ACell, SignedData<AInteger>> result = ownerLattice.merge(ctx, Maps.empty(), incoming);

		assertNotNull(result.get(ownerKey), "Correctly signed entry should be accepted");
		assertEquals(CVMLong.create(42), result.get(ownerKey).getValue());
	}

	@Test
	public void testOwnerVerificationBlobKeyMismatch() {
		// Blob/AccountKey owner NOT matching the signer → rejected
		AKeyPair kpOwner = AKeyPair.createSeeded(8114);
		AKeyPair kpFake = AKeyPair.createSeeded(8115);
		AKeyPair kpMerger = AKeyPair.createSeeded(8116);

		OwnerLattice<AInteger> ownerLattice = OwnerLattice.create(MaxLattice.create());

		// Sign with kpFake but claim to be kpOwner
		ACell ownerKey = kpOwner.getAccountKey();
		SignedData<AInteger> forged = kpFake.signData(CVMLong.create(42));
		AHashMap<ACell, SignedData<AInteger>> incoming = Maps.of(ownerKey, forged);

		// Merge with context — should reject because signer doesn't match owner
		LatticeContext ctx = LatticeContext.create(null, kpMerger);
		AHashMap<ACell, SignedData<AInteger>> result = ownerLattice.merge(ctx, Maps.empty(), incoming);

		assertNull(result.get(ownerKey), "Mismatched signer should be rejected");
	}

	@Test
	public void testOwnerVerificationWithCustomVerifier() {
		// String owner with custom verifier
		AKeyPair kpAuthorised = AKeyPair.createSeeded(8117);
		AKeyPair kpUnauthorised = AKeyPair.createSeeded(8118);
		AKeyPair kpMerger = AKeyPair.createSeeded(8119);

		AccountKey authorisedKey = kpAuthorised.getAccountKey();

		// Verifier that accepts a specific key for the string owner "org:acme"
		BiPredicate<ACell, AccountKey> verifier = (owner, signerKey) -> {
			if (owner instanceof convex.core.data.AString s && "org:acme".equals(s.toString())) {
				return authorisedKey.equals(signerKey);
			}
			return false;
		};

		OwnerLattice<AInteger> ownerLattice = OwnerLattice.create(MaxLattice.create());
		LatticeContext ctx = LatticeContext.create(null, kpMerger, verifier);

		ACell ownerKey = Strings.create("org:acme");

		// Authorised signer → accepted
		SignedData<AInteger> goodSigned = kpAuthorised.signData(CVMLong.create(10));
		AHashMap<ACell, SignedData<AInteger>> goodIncoming = Maps.of(ownerKey, goodSigned);
		AHashMap<ACell, SignedData<AInteger>> result1 = ownerLattice.merge(ctx, Maps.empty(), goodIncoming);

		assertNotNull(result1.get(ownerKey), "Authorised signer should be accepted");
		assertEquals(CVMLong.create(10), result1.get(ownerKey).getValue());

		// Unauthorised signer → rejected
		SignedData<AInteger> badSigned = kpUnauthorised.signData(CVMLong.create(20));
		AHashMap<ACell, SignedData<AInteger>> badIncoming = Maps.of(ownerKey, badSigned);
		AHashMap<ACell, SignedData<AInteger>> result2 = ownerLattice.merge(ctx, Maps.empty(), badIncoming);

		assertNull(result2.get(ownerKey), "Unauthorised signer should be rejected");
	}

	@Test
	public void testOwnerVerificationMultipleKeys() {
		// Organisation with multiple authorised keys
		AKeyPair kpA = AKeyPair.createSeeded(8120);
		AKeyPair kpB = AKeyPair.createSeeded(8121);
		AKeyPair kpRogue = AKeyPair.createSeeded(8122);
		AKeyPair kpMerger = AKeyPair.createSeeded(8123);

		Set<AccountKey> authorisedKeys = Set.of(kpA.getAccountKey(), kpB.getAccountKey());

		BiPredicate<ACell, AccountKey> verifier = (owner, signerKey) -> {
			if (owner instanceof convex.core.data.AString s && "org:multi".equals(s.toString())) {
				return authorisedKeys.contains(signerKey);
			}
			return false;
		};

		OwnerLattice<AInteger> ownerLattice = OwnerLattice.create(MaxLattice.create());
		LatticeContext ctx = LatticeContext.create(null, kpMerger, verifier);
		ACell ownerKey = Strings.create("org:multi");

		// Key A → accepted
		SignedData<AInteger> signedA = kpA.signData(CVMLong.create(10));
		AHashMap<ACell, SignedData<AInteger>> incomingA = Maps.of(ownerKey, signedA);
		AHashMap<ACell, SignedData<AInteger>> resultA = ownerLattice.merge(ctx, Maps.empty(), incomingA);
		assertNotNull(resultA.get(ownerKey), "Key A should be accepted");

		// Key B → accepted
		SignedData<AInteger> signedB = kpB.signData(CVMLong.create(20));
		AHashMap<ACell, SignedData<AInteger>> incomingB = Maps.of(ownerKey, signedB);
		AHashMap<ACell, SignedData<AInteger>> resultB = ownerLattice.merge(ctx, Maps.empty(), incomingB);
		assertNotNull(resultB.get(ownerKey), "Key B should be accepted");

		// Rogue key → rejected
		SignedData<AInteger> signedRogue = kpRogue.signData(CVMLong.create(30));
		AHashMap<ACell, SignedData<AInteger>> incomingRogue = Maps.of(ownerKey, signedRogue);
		AHashMap<ACell, SignedData<AInteger>> resultRogue = ownerLattice.merge(ctx, Maps.empty(), incomingRogue);
		assertNull(resultRogue.get(ownerKey), "Rogue key should be rejected");
	}

	@Test
	public void testMinLattice() {
		MinLattice lat = MinLattice.create();
		assertSame(CVMLong.ONE, lat.merge(CVMLong.ONE, CVMLong.TWO));
		assertSame(CVMLong.ONE, lat.merge(CVMLong.TWO, CVMLong.ONE));
		assertSame(CVMLong.ONE, lat.merge(CVMLong.ONE, null));
		assertSame(CVMLong.ONE, lat.merge(null, CVMLong.ONE));
		assertNull(lat.merge(null, null));

		LatticeTest.doLatticeTest(lat, CVMLong.ONE, CVMLong.TWO);
		LatticeTest.doLatticeTest(lat, CVMLong.MAX_VALUE, CVMLong.ZERO);
	}

	@Test
	public void testFunctionLattice() {
		// Create a "max" lattice via FunctionLattice
		FunctionLattice<AInteger> lat = FunctionLattice.create(
			(a, b) -> (a.compareTo(b) >= 0) ? a : b
		);
		assertSame(CVMLong.TWO, lat.merge(CVMLong.ONE, CVMLong.TWO));
		assertSame(CVMLong.TWO, lat.merge(CVMLong.TWO, CVMLong.ONE));
		assertSame(CVMLong.ONE, lat.merge(CVMLong.ONE, null));
		assertSame(CVMLong.ONE, lat.merge(null, CVMLong.ONE));

		LatticeTest.doLatticeTest(lat, CVMLong.ONE, CVMLong.TWO);
	}

	@Test
	public void testTupleLattice() {
		// Tuple: [MaxLattice, SetLattice]
		TupleLattice lat = TupleLattice.create(MaxLattice.create(), SetLattice.create());

		AVector<ACell> v1 = (AVector<ACell>) Vectors.of(CVMLong.ONE, Sets.of(1, 2));
		AVector<ACell> v2 = (AVector<ACell>) Vectors.of(CVMLong.TWO, Sets.of(2, 3));

		AVector<ACell> merged = lat.merge(v1, v2);
		assertEquals(CVMLong.TWO, merged.get(0));
		assertEquals(Sets.of(1, 2, 3), merged.get(1));

		// Identity preservation
		assertSame(v1, lat.merge(v1, null));
		assertSame(v1, lat.merge(null, v1));
		assertSame(v1, lat.merge(v1, v1));

		// zero
		AVector<ACell> zero = lat.zero();
		assertEquals(2, zero.count());

		// path — child lattice at index
		assertNotNull(lat.path(CVMLong.ZERO));
		assertNotNull(lat.path(CVMLong.ONE));
		assertNull(lat.path(CVMLong.TWO));
		assertNull(lat.path(Keywords.FOO));

		LatticeTest.doLatticeTest(lat, v1, v2, 0);
	}

	@SuppressWarnings({ "unchecked", "rawtypes" })
	@Test
	public void testVectorLattice() {
		VectorLattice lat = VectorLattice.create(MaxLattice.create());

		AVector v1 = Vectors.of(1, 5, 3);
		AVector v2 = Vectors.of(4, 2, 6);

		AVector merged = lat.merge(v1, v2);
		assertEquals(Vectors.of(4, 5, 6), merged);

		// Identity preservation
		assertSame(v1, lat.merge(v1, null));
		assertSame(v1, lat.merge(null, v1));
		assertSame(v1, lat.merge(v1, v1));

		// Merge where one side wins completely
		AVector low = Vectors.of(0, 0, 0);
		assertSame(v1, lat.merge(v1, low));
		assertSame(v1, lat.merge(low, v1));

		// Different-length merge
		AVector longer = Vectors.of(0, 0, 0, 10, 20);
		AVector m2 = lat.merge(v1, longer);
		assertEquals(5, m2.count());
		assertEquals(CVMLong.ONE, m2.get(0));
		assertEquals(CVMLong.create(5), m2.get(1));
		assertEquals(CVMLong.create(3), m2.get(2));
		assertEquals(CVMLong.create(10), m2.get(3));

		// zero and path
		assertEquals(Vectors.empty(), lat.zero());
		assertNotNull(lat.path(CVMLong.ZERO));
		assertNull(lat.path(Keywords.FOO));

		LatticeTest.doLatticeTest(lat, v1, v2, 0);
	}

	@Test
	public void testOwnerVerificationNoVerifierRefusesIndirectOwner() {
		// No verifier set → only key owners are accepted, so a string owner is refused
		AKeyPair kp = AKeyPair.createSeeded(8124);

		OwnerLattice<AInteger> ownerLattice = OwnerLattice.create(MaxLattice.create());

		ACell ownerKey = Strings.create("anyone");
		SignedData<AInteger> signed = kp.signData(CVMLong.create(99));
		AHashMap<ACell, SignedData<AInteger>> incoming = Maps.of(ownerKey, signed);

		// Context without verifier
		LatticeContext ctx = LatticeContext.create(null, kp);
		AHashMap<ACell, SignedData<AInteger>> result = ownerLattice.merge(ctx, Maps.empty(), incoming);

		assertNull(result.get(ownerKey), "A string owner without a verifier must be refused");
	}

}
