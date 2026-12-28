package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Root;
import convex.lattice.generic.MaxLattice;
import convex.lattice.generic.OwnerKeyLattice;
import convex.lattice.generic.OwnerMapLattice;
import convex.lattice.generic.SetLattice;
import convex.lattice.generic.SignedLattice;
import convex.test.Persisters;

class SignedWrapperTest {
	private static final AKeyPair KEY=AKeyPair.createSeeded(7330);
	private static final AccountKey OWNER=KEY.getAccountKey();
	private static final SetLattice<CVMLong> SETS=SetLattice.create();
	private static final SignedLattice<ASet<CVMLong>> RULE=OwnerKeyLattice.create(SETS).signingFor(OWNER);

	@Test void onlyTheWrapperPublishesAndReusesItsSnapshot() throws Exception {
		var destination=new Root<Index<AccountKey,SignedData<ASet<CVMLong>>>>();
		var owners=new KeyOwnedIndex<>(destination,SETS).fork();
		var signatures=new AtomicInteger();
		var draft=owners.draft(OWNER,value -> {
			signatures.incrementAndGet();
			return KEY.signData(value);
		},UnionSet<CVMLong>::new);
		var members=draft.component();
		assertSame(members,draft.component());
		assertNull(draft.signedValue());
		for (int i=0;i<10_000;i++) members.add(CVMLong.create(i));
		assertEquals(10_000,members.sync().count());
		draft.persist(Persisters.UNCHANGED);
		owners.sync();
		assertNull(destination.get());
		assertNull(owners.get(OWNER));
		assertEquals(0,signatures.get());

		var snapshot=draft.signedValue();
		assertSame(snapshot,draft.signedValue());
		assertNull(owners.get(OWNER));
		draft.sync();
		draft.sync();
		assertSame(snapshot,owners.get(OWNER));
		assertNull(destination.get());
		owners.sync();
		assertSame(snapshot,destination.get().get(OWNER));
		assertEquals(1,signatures.get());
	}

	@Test void nestedForksTransactionsAndDeliveryStayUnsigned() {
		var destination=new Root<SignedData<ASet<CVMLong>>>();
		var signatures=new AtomicInteger();
		var draft=new SignedWrapper<>(RULE,destination,value -> {
			signatures.incrementAndGet();
			return KEY.signData(value);
		},UnionSet<CVMLong>::new);
		var nested=draft.fork();
		assertNotSame(draft.component(),nested.component());
		nested.execute(attempt -> {
			assertNotSame(nested.component(),attempt.component());
			attempt.component().add(CVMLong.ONE);
			nested.component().add(CVMLong.TWO);
		});
		assertNull(draft.value());
		draft.merge(AKeyPair.createSeeded(7331).signData(Sets.of(7)));
		draft.mergeAt(KEY.signData(Sets.of(8)),CVMLong.ZERO);
		assertNull(draft.value());
		draft.merge(KEY.signData(Sets.of(3)));
		nested.sync();
		assertEquals(Sets.of(1,2,3),draft.value());
		assertNull(destination.get());
		assertEquals(0,signatures.get());
		draft.sync();
		assertEquals(1,signatures.get());
		assertTrue(RULE.checkForeign(destination.get()));
	}

	/** The child's local additions reconcile differently from a max-register delivery. */
	private static final class Counter extends ALatticeComponent<AInteger> {
		Counter(AForkableCursor<AInteger> cursor) { super(cursor); }
		void increment() { cursor().updateAndGet(AInteger::inc); }
		@Override protected AInteger reconcile(AInteger base,AInteger own,AInteger other) {
			return AInteger.create(other.big().add(own.big()).subtract(base.big()));
		}
	}

	private static final PayloadMerge<AInteger> DELIVER_MAX=PayloadMerge.of(
		value -> value!=null && value.longValue()>=0,
		(own,other) -> own==null || own.longValue()<other.longValue()?other:own);

	@Test void sameCounterPolicyAtDraftAndCollectionBoundariesWithoutAPayloadLattice() {
		var root=new Root<AHashMap<AccountKey,SignedData<AInteger>>>();
		var counter=new Counter(new Root<>());
		assertSame(counter.reconciler(),counter.reconciler());
		var signatures=new AtomicInteger();
		var fork=new OwnedMap<AccountKey,AInteger>(root.fork(),DELIVER_MAX,AccountKey::equals,counter.reconciler()) {
			@Override protected BiFunction<AccountKey,AInteger,SignedData<AInteger>> signer() {
				return (owner,value) -> {
					signatures.incrementAndGet();
					return KEY.signData(value);
				};
			}
		};
		fork.mergeAt(KEY.signData(CVMLong.ONE),OWNER);
		fork.sync();
		var draft=fork.draft(OWNER,value -> {
			signatures.incrementAndGet();
			return KEY.signData(value);
		},Counter::new);
		draft.component().increment();
		var two=KEY.<AInteger>signData(CVMLong.TWO);
		fork.mergeAt(two,OWNER);
		assertEquals(0,signatures.get());
		assertEquals(CVMLong.create(3),draft.sync(),"two increments from the draft baseline of one");
		assertEquals(1,signatures.get());
		root.updateAndGet(map -> map.assoc(OWNER,two));
		assertEquals(CVMLong.create(4),fork.sync().get(OWNER).getValue(),"three increments from the collection baseline");
		assertEquals(2,signatures.get());
		assertTrue(fork.signingFor(OWNER).checkForeign(root.get().get(OWNER)));
	}

	@Test void deliveryAloneCannotDecideLocalConflicts() {
		var owners=new OwnerMapLattice<AccountKey,AInteger>(DELIVER_MAX,AccountKey::equals);
		var live=new OwnedMap<>(owners,new Root<>());
		live.mergeAt(KEY.signData(CVMLong.ONE),OWNER);
		var fork=live.fork();
		fork.mergeAt(KEY.signData(CVMLong.TWO),OWNER);
		live.mergeAt(KEY.signData(CVMLong.create(3)),OWNER);
		assertThrows(MergeConflictException.class,fork::sync);
		assertEquals(CVMLong.TWO,fork.get(OWNER).getValue());
		assertEquals(CVMLong.create(3),live.get(OWNER).getValue());
	}

	@Test void nonLatticeDeliveryChecksOwnerAndPayloadAndLeavesDraftUnsigned() {
		var index=new KeyOwnedIndex<>(new Root<>(),DELIVER_MAX,new Counter(new Root<>()).reconciler());
		index.mergeAt(KEY.signData(Strings.create("bad")),OWNER);
		index.mergeAt(KEY.signData(CVMLong.create(-1)),OWNER);
		index.mergeAt(AKeyPair.createSeeded(7331).signData(CVMLong.ONE),OWNER);
		assertNull(index.get(OWNER));
		index.mergeAt(KEY.signData(CVMLong.ONE),OWNER);
		var draft=index.draft(OWNER,value -> fail("unexpected signature"),Counter::new);
		assertEquals(CVMLong.TWO,draft.merge(KEY.signData(CVMLong.TWO)));
		assertEquals(CVMLong.TWO,draft.merge(KEY.signData(CVMLong.ONE)));
		assertEquals(CVMLong.ONE,index.get(OWNER).getValue());
		draft.cursor().set(CVMLong.create(-1));
		assertThrows(IllegalArgumentException.class,draft::sync);
		assertEquals(CVMLong.ONE,index.get(OWNER).getValue());
	}

	@Test void forksKeepChildRefusalEvenWhenDeliveryWouldSelectAWinner() {
		var child=new ALatticeComponent<AInteger>(new Root<>()) {};
		var index=new OwnedIndex<AccountKey,AInteger>(new Root<>(),MaxLattice.INSTANCE,AccountKey::equals,child.reconciler());
		index.mergeAt(KEY.signData(CVMLong.ONE),OWNER);
		var fork=index.fork();
		fork.mergeAt(KEY.signData(CVMLong.TWO),OWNER);
		index.mergeAt(KEY.signData(CVMLong.create(3)),OWNER);
		assertThrows(MergeConflictException.class,fork::sync);
		assertEquals(CVMLong.TWO,fork.get(OWNER).getValue());
		assertEquals(CVMLong.create(3),index.get(OWNER).getValue());
	}

	@Test void childReconcilesBeforeSigningAndFailedSyncKeepsTheBaseline() {
		var rule=OwnerKeyLattice.create(MaxLattice.INSTANCE).signingFor(OWNER);
		var destination=new Root<SignedData<AInteger>>(KEY.signData(CVMLong.ONE));
		var available=new AtomicBoolean();
		var attempts=new AtomicInteger();
		var draft=new SignedWrapper<>(rule,destination,value -> {
			assertEquals(CVMLong.create(3),value,"only the reconciled result needs signing");
			attempts.incrementAndGet();
			return available.get()?KEY.signData(value):null;
		},Counter::new);
		draft.component().increment();
		destination.set(KEY.signData(CVMLong.TWO));
		assertThrows(IllegalStateException.class,draft::sync);
		assertEquals(CVMLong.TWO,draft.value());
		assertEquals(CVMLong.TWO,destination.get().getValue());
		available.set(true);
		assertEquals(CVMLong.create(3),draft.sync());
		assertEquals(2,attempts.get());
		assertEquals(draft.value(),destination.get().getValue());
	}

	@Test void childCanRefuseAConflictEvenWhenTheLatticeWouldMerge() {
		var destination=new Root<SignedData<ASet<CVMLong>>>();
		var draft=new SignedWrapper<>(RULE,destination,value -> fail("unexpected signing"),SetComponent<CVMLong>::new);
		draft.component().add(CVMLong.ONE);
		destination.set(KEY.signData(Sets.of(2)));
		assertThrows(MergeConflictException.class,draft::sync);
		assertEquals(Sets.of(1),draft.value());
		assertEquals(Sets.of(2),destination.get().getValue());
	}

	@Test void rejectsADetachedChild() {
		var destination=new Root<SignedData<ASet<CVMLong>>>();
		assertThrows(IllegalArgumentException.class,() ->
			new SignedWrapper<>(RULE,destination,KEY::signData,cursor -> new UnionSet<>(cursor.fork())));
	}
}
