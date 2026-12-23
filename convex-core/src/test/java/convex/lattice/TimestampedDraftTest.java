package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Root;
import convex.test.Persisters;

class TimestampedDraftTest {
	private static final AKeyPair KEY=AKeyPair.createSeeded(672);
	private static final AccountKey OWNER=KEY.getAccountKey();
	private static final Keyword NAME=Keyword.intern("name");
	private static final Keyword TS=ATimestampedComponent.TIMESTAMP;
	private static final TimestampOrder<AVector<ACell>> ORDER=new TimestampOrder<>(
		record -> record.count()==3?record.get(1):null);

	private static UnaryOperator<AVector<ACell>> stamp(Supplier<CVMLong> clock) {
		return ATimestampedComponent.stamping(ORDER,clock,(v,time) -> v.assoc(1,time));
	}

	private static ProjectedComponent<AVector<ACell>,ASet<CVMLong>,UnionSet<CVMLong>> sets(AForkableCursor<AVector<ACell>> cursor) {
		return new ProjectedComponent<>(cursor,v -> v==null?null:RT.ensureSet(v.get(0)),
			(v,set) -> v==null?Vectors.create(set,null,CVMLong.ZERO):v.assoc(0,set),UnionSet<CVMLong>::new);
	}

	@Test void projectionWorksIndependentlyOfTimestampingAndSigning() {
		var root=new Root<AVector<ACell>>(Vectors.create(Sets.of(1),NAME,CVMLong.ZERO));
		var parent=sets(root);
		var fork=parent.fork();
		fork.component().add(CVMLong.TWO);
		root.set(Vectors.create(Sets.of(1,3),TS,NAME));
		assertEquals(Vectors.create(Sets.of(1,2,3),TS,NAME),fork.sync());
		assertSame(root.get(),parent.value());
	}

	@Test void mapStaysFlatAndSignsOnlyOnRequestOrPublication() throws Exception {
		var order=ATimestampedComponent.mapOrder();
		var owners=new KeyOwnedIndex<>(new Root<>(),order);
		var ticks=new AtomicInteger();
		var signs=new AtomicInteger();
		var draft=owners.timestampedDraft(OWNER,r -> {
			signs.incrementAndGet();
			return KEY.signData(r);
		},ATimestampedComponent.stamping(order,() -> CVMLong.create(ticks.incrementAndGet()),ATimestampedComponent::stamp),
			MapComponent<Keyword,ACell>::new);
		assertNull(draft.signedValue());
		var child=draft.component();
		for (int i=0;i<10_000;i++) child.put(NAME,CVMLong.create(i));
		child.sync();
		draft.persist(Persisters.UNCHANGED);
		var frozen=draft.snapshot();
		assertSame(child.value(),frozen.value());
		assertEquals(0,ticks.get());
		assertEquals(0,signs.get());
		assertFalse(child.containsKey(TS));
		var first=draft.signedValue();
		assertEquals(Maps.of(NAME,CVMLong.create(9999),TS,CVMLong.ONE),first.getValue());
		assertSame(first,draft.signedValue());
		assertNull(owners.get(OWNER));
		assertSame(first.getValue(),draft.sync());
		assertSame(first,owners.get(OWNER));
		assertSame(first,draft.signedValue());
		child.put(NAME,CVMLong.create(9999));
		draft.sync();
		assertEquals(1,ticks.get());
		assertEquals(1,signs.get());
		child.put(NAME,CVMLong.ZERO);
		draft.sync();
		assertEquals(2,ticks.get());
		assertEquals(2,signs.get());
		assertEquals(Maps.of(NAME,CVMLong.create(9999)),frozen.value());
		assertThrows(ReadOnlyCursorException.class,() -> frozen.put(NAME,NAME));
		assertTrue(owners.get(OWNER).checkSignature());
	}

	@Test void projectedChildReconcilesBeforeStampingAndKeepsDestinationMetadata() {
		var root=new Root<AVector<ACell>>(Vectors.create(Sets.of(1),CVMLong.ONE,CVMLong.ZERO));
		var ticks=new AtomicInteger(3);
		var draft=ATimestampedComponent.draft(root,stamp(() -> CVMLong.create(ticks.incrementAndGet())),TimestampedDraftTest::sets);
		var fork=draft.fork();
		fork.execute(attempt -> attempt.component().component().add(CVMLong.TWO));
		fork.sync();
		assertEquals(3,ticks.get());
		assertEquals(Sets.of(1,2),draft.component().component().get());
		root.set(Vectors.create(Sets.of(1,3),CVMLong.TWO,NAME));
		assertSame(draft.sync(),root.get());
		assertEquals(Vectors.create(Sets.of(1,2,3),CVMLong.create(4),NAME),root.get());
		assertSame(root.get(),draft.record());
		draft.sync();
		assertEquals(4,ticks.get());
		assertThrows(IllegalStateException.class,draft::signedValue);
	}

	@Test void relaySelectsWholeRecordsWithoutOpeningThePayload() {
		var opaque=new TimestampOrder<AVector<ACell>>(v -> v.get(1));
		var relay=new KeyOwnedIndex<>(new Root<>(),opaque);
		var first=KEY.signData(Vectors.<ACell>of(1,10));
		var second=KEY.signData(Vectors.<ACell>of(2,11));
		relay.mergeAt(KEY.signData(Vectors.of(3)),OWNER);
		relay.mergeAt(KEY.signData(Maps.of(TS,CVMLong.ONE)),OWNER);
		relay.mergeAt(KEY.signData(Vectors.of(3,"oops")),OWNER);
		assertNull(relay.get(OWNER));
		relay.mergeAt(first,OWNER);
		assertSame(first,relay.get(OWNER));
		relay.mergeAt(second,OWNER);
		relay.mergeAt(first,OWNER);
		relay.mergeAt(KEY.signData(Vectors.of(3,11)),OWNER);
		relay.mergeAt(AKeyPair.createSeeded(673).signData(Vectors.of(4,12)),OWNER);
		relay.mergeAt(SignedData.create(OWNER,first.getSignature(),Ref.get(Vectors.of(5,13))),OWNER);
		assertSame(second,relay.get(OWNER));
	}

	@Test void childSuppliedTimestampNeedsNoClockOrRecordRebuild() {
		var order=new TimestampOrder<AVector<ACell>>(v -> v.get(1));
		var root=new Root<AVector<ACell>>();
		var draft=ATimestampedComponent.draft(root,order::requireTimestamp,ValueComponent::new);
		var value=Vectors.<ACell>of("opaque",42);
		draft.component().cursor().set(value);
		assertSame(value,draft.record());
		assertSame(value,draft.sync());
		assertSame(value,root.get());
		draft.component().cursor().set(Vectors.of("invalid"));
		assertThrows(IllegalArgumentException.class,draft::sync);
		assertSame(value,root.get());
	}

	@Test void existingTimestampAndSignatureNeedOnlyTheReader() {
		var authorised=new AtomicBoolean(true);
		var owners=new OwnedMap<AccountKey,AVector<ACell>>(new Root<>(),ORDER,
			(owner,key) -> authorised.get() && owner.equals(key));
		var held=KEY.signData(Vectors.<ACell>of(1,2,3));
		owners.mergeAt(held,OWNER);
		var signs=new AtomicInteger();
		var draft=owners.draft(OWNER,v -> { signs.incrementAndGet(); return null; },ValueComponent::new);
		assertSame(held,draft.signedValue());
		draft.sync();
		assertEquals(0,signs.get());
		authorised.set(false);
		assertThrows(IllegalStateException.class,draft::signedValue);
		assertEquals(1,signs.get());
		assertSame(held,owners.get(OWNER));
	}

	@Test void liveComponentCanUseTheDomainTimestampDirectly() {
		var root=new Root<AVector<ACell>>();
		var live=new ATimestampedComponent<>(root,null,ORDER) {};
		var value=Vectors.<ACell>of(1,2,3);
		live.cursor().set(value);
		assertSame(value,root.get());
		assertThrows(IllegalArgumentException.class,() -> live.cursor().set(Vectors.of(1)));
		assertSame(value,root.get());
	}

	@Test void customLiveComponentCanStampAndOrderVectors() {
		var order=new TimestampOrder<AVector<ACell>>(v -> v.get(1));
		var root=new Root<AVector<ACell>>();
		var live=new ATimestampedComponent<>(root,null,order,() -> CVMLong.TWO,(v,t) -> v.assoc(1,t)) {};
		live.cursor().set(Vectors.of("edit",0));
		assertEquals(Vectors.of("edit",2),root.get());
		live.merge(Vectors.of("old",1));
		live.merge(Strings.create("invalid"));
		assertEquals(Vectors.of("edit",2),root.get());
		var remote=Vectors.<ACell>of("remote",3);
		assertSame(remote,live.merge(remote));
	}

	@Test void snapshotUsesTheLastAgreedRecordUntilSync() {
		var previous=Vectors.<ACell>create(Sets.of(1),CVMLong.ONE,NAME);
		var root=new Root<>(previous);
		var draft=ATimestampedComponent.draft(root,stamp(() -> fail("no local edits")),TimestampedDraftTest::sets);
		var remote=Vectors.<ACell>create(Sets.of(2),CVMLong.TWO,TS);
		root.set(remote);
		assertSame(previous,draft.record());
		assertSame(remote,draft.sync());
		assertSame(remote,draft.record());
	}

	@Test void invalidProjectionFailsBeforeChangingEvenThePrivateRecord() {
		var root=new Root<AVector<ACell>>(Vectors.of(0,1));
		var projected=new ProjectedComponent<>(root,v -> (CVMLong)v.get(0),(v,value) -> v,ValueComponent<CVMLong>::new);
		assertThrows(IllegalArgumentException.class,() -> projected.component().cursor().set(CVMLong.ONE));
		assertEquals(Vectors.of(0,1),root.get());
	}

	@Test void invalidStampCannotBeSignedOrInstalled() {
		var owners=new KeyOwnedIndex<>(new Root<>(),ORDER);
		var invalid=ATimestampedComponent.stamping(ORDER,() -> CVMLong.TWO,(v,time) -> v);
		var draft=owners.timestampedDraft(OWNER,r -> fail("bad stamp"),invalid,ValueComponent::new);
		var edited=Vectors.<ACell>of(0,1,2);
		draft.component().cursor().set(edited);
		assertThrows(IllegalArgumentException.class,draft::sync);
		assertNull(owners.get(OWNER));
		assertSame(edited,draft.value());
	}

	@Test void failedSigningIsAtomicAndRetrySignsTheReconciledValue() {
		var owners=new KeyOwnedIndex<>(new Root<>(),ORDER);
		var unavailable=new AtomicBoolean(true);
		var draft=owners.timestampedDraft(OWNER,v -> unavailable.get()?null:KEY.signData(v),
			stamp(() -> CVMLong.TWO),TimestampedDraftTest::sets);
		draft.component().component().add(CVMLong.ONE);
		assertThrows(IllegalStateException.class,draft::sync);
		assertNull(owners.get(OWNER));
		assertEquals(Sets.of(1),draft.component().component().get());
		unavailable.set(false);
		var snapshot=draft.signedValue();
		owners.mergeAt(KEY.signData(Vectors.create(Sets.of(2),CVMLong.ONE,NAME)),OWNER);
		assertSame(draft.sync(),owners.get(OWNER).getValue());
		assertNotSame(snapshot,owners.get(OWNER));
		assertEquals(Vectors.create(Sets.of(1,2),CVMLong.TWO,NAME),owners.get(OWNER).getValue());
	}

	@Test void privateSnapshotDoesNotBypassLaterRevocation() {
		var authorised=new AtomicBoolean(true);
		var owners=new OwnedMap<AccountKey,AVector<ACell>>(new Root<>(),ORDER,
			(owner,key) -> authorised.get() && owner.equals(key));
		var draft=owners.timestampedDraft(OWNER,KEY::signData,stamp(() -> CVMLong.ONE),TimestampedDraftTest::sets);
		draft.component().component().add(CVMLong.ONE);
		var snapshot=draft.signedValue();
		authorised.set(false);
		assertThrows(IllegalStateException.class,draft::sync);
		assertNull(owners.get(OWNER));
		assertSame(snapshot.getValue(),draft.record());
		authorised.set(true);
		draft.sync();
		assertSame(snapshot,owners.get(OWNER));
	}
}
