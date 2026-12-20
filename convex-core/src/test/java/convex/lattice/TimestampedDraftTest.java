package convex.lattice;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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
import convex.lattice.cursor.Root;
import convex.test.Persisters;

class TimestampedDraftTest {
	private static final AKeyPair KEY=AKeyPair.createSeeded(672);
	private static final AccountKey OWNER=KEY.getAccountKey();
	private static final Keyword NAME=Keyword.intern("name");
	private static final Keyword TS=ATimestampedComponent.TIMESTAMP;
	private static final TimestampedFormat<AVector<ACell>,ASet<CVMLong>> SETS=TimestampedFormat.create(
		record -> record.count()==3?record.get(1):null,
		record -> RT.ensureSet(record.get(0)),
		(previous,value,time) -> Vectors.create(value,time,previous==null?CVMLong.ZERO:previous.get(2)));

	@Test void identityDoesNotWrapTheMapAndSignsOnlyOnRequestOrPublication() throws Exception {
		var format=ATimestampedComponent.mapFormat();
		var owners=new KeyOwnedIndex<>(new Root<>(),format);
		var ticks=new AtomicInteger();
		var signs=new AtomicInteger();
		var draft=owners.timestampedDraft(OWNER,r -> {
			signs.incrementAndGet();
			return KEY.signData(r);
		},format,() -> CVMLong.create(ticks.incrementAndGet()),MapComponent<Keyword,ACell>::new);
		assertNull(draft.signedValue());
		var child=draft.component();
		for (int i=0;i<10_000;i++) child.put(NAME,CVMLong.create(i));
		child.sync();
		draft.persist(Persisters.UNCHANGED);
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
		assertTrue(owners.get(OWNER).checkSignature());
	}

	@Test void projectedChildReconcilesBeforeStampingAndKeepsDestinationMetadata() {
		var root=new Root<AVector<ACell>>(Vectors.create(Sets.of(1),CVMLong.ONE,CVMLong.ZERO));
		var ticks=new AtomicInteger(3);
		var draft=ATimestampedComponent.draft(root,SETS,() -> CVMLong.create(ticks.incrementAndGet()),UnionSet<CVMLong>::new);
		var fork=draft.fork();
		fork.execute(attempt -> attempt.component().add(CVMLong.TWO));
		fork.sync();
		assertEquals(3,ticks.get());
		assertEquals(Sets.of(1,2),draft.component().get());
		root.set(Vectors.create(Sets.of(1,3),CVMLong.TWO,NAME));
		assertEquals(Sets.of(1,2,3),draft.sync());
		assertEquals(Vectors.create(Sets.of(1,2,3),CVMLong.create(4),NAME),root.get());
		assertSame(root.get(),draft.record());
		draft.sync();
		assertEquals(4,ticks.get());
		assertThrows(IllegalStateException.class,draft::signedValue);
	}

	@Test void relaySelectsWholeRecordsWithoutOpeningThePayload() {
		TimestampedFormat<AVector<ACell>,ACell> opaque=TimestampedFormat.create(
			v -> v.get(1),v -> fail("replica opened the payload"),(old,value,time) -> fail("replica authored a record"));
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
		var format=TimestampedFormat.<AVector<ACell>>existing(v -> v.get(1));
		var root=new Root<AVector<ACell>>();
		var draft=ATimestampedComponent.draft(root,format,() -> fail("unexpected clock"),ValueComponent::new);
		var value=Vectors.<ACell>of("opaque",42);
		draft.component().cursor().set(value);
		assertSame(value,draft.record());
		assertSame(value,draft.sync());
		assertSame(value,root.get());
		draft.component().cursor().set(Vectors.of("invalid"));
		assertThrows(IllegalArgumentException.class,draft::sync);
		assertSame(value,root.get());
	}

	@Test void customLiveComponentCanStampAndOrderVectors() {
		var format=TimestampedFormat.<AVector<ACell>>identity(v -> v.get(1),(v,t) -> v.assoc(1,t));
		var root=new Root<AVector<ACell>>();
		var live=new ATimestampedComponent<>(root,null,() -> CVMLong.TWO,format) {};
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
		var draft=ATimestampedComponent.draft(root,SETS,() -> fail("no local edits"),UnionSet<CVMLong>::new);
		var remote=Vectors.<ACell>create(Sets.of(2),CVMLong.TWO,TS);
		root.set(remote);
		assertSame(previous,draft.record());
		assertEquals(Sets.of(2),draft.sync());
		assertSame(remote,draft.record());
	}

	@Test void badPublisherCannotInstallOrSignABrokenRecord() {
		var format=TimestampedFormat.<AVector<ACell>,CVMLong>create(v -> v.get(1),v -> (CVMLong)v.get(0),
			(old,value,time) -> Vectors.create(CVMLong.ZERO,time));
		var owners=new KeyOwnedIndex<>(new Root<>(),format);
		var draft=owners.timestampedDraft(OWNER,r -> fail("bad projection"),format,() -> CVMLong.TWO,ValueComponent::new);
		draft.component().cursor().set(CVMLong.ONE);
		assertThrows(IllegalArgumentException.class,draft::sync);
		assertNull(owners.get(OWNER));
		assertEquals(CVMLong.ONE,draft.value());
	}

	@Test void failedSigningIsAtomicAndRetrySignsTheReconciledValue() {
		var owners=new KeyOwnedIndex<>(new Root<>(),SETS);
		var unavailable=new AtomicBoolean(true);
		var draft=owners.timestampedDraft(OWNER,v -> unavailable.get()?null:KEY.signData(v),SETS,
			() -> CVMLong.TWO,UnionSet<CVMLong>::new);
		draft.component().add(CVMLong.ONE);
		assertThrows(IllegalStateException.class,draft::sync);
		assertNull(owners.get(OWNER));
		assertEquals(Sets.of(1),draft.value());
		unavailable.set(false);
		var snapshot=draft.signedValue();
		owners.mergeAt(KEY.signData(Vectors.create(Sets.of(2),CVMLong.ONE,NAME)),OWNER);
		assertEquals(Sets.of(1,2),draft.sync());
		assertNotSame(snapshot,owners.get(OWNER));
		assertEquals(Vectors.create(Sets.of(1,2),CVMLong.TWO,NAME),owners.get(OWNER).getValue());
	}

	@Test void privateSnapshotDoesNotBypassLaterRevocation() {
		var authorised=new AtomicBoolean(true);
		var owners=new OwnedMap<AccountKey,AVector<ACell>>(new Root<>(),SETS,
			(owner,key) -> authorised.get() && owner.equals(key));
		var draft=owners.timestampedDraft(OWNER,KEY::signData,SETS,() -> CVMLong.ONE,UnionSet<CVMLong>::new);
		draft.component().add(CVMLong.ONE);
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
