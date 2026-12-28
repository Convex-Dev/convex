package convex.dlfs.test;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardWatchEventKinds;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.dlfs.DLFSDrive;
import convex.dlfs.DLFSDriveRecord;
import convex.dlfs.DLFSRegion;
import convex.lattice.MergeConflictException;
import convex.lattice.OwnedMap;
import convex.lattice.TimestampOrder;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.Root;
import convex.lattice.fs.DLFSLattice;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.DLPath;
import convex.lattice.fs.impl.DLFSLocal;
import convex.test.lattice.ComponentChecks;

/** The ownership boundary is independent of context, filesystem views and publication. */
public class DLFSOwnershipTest {
	private static final AKeyPair ALICE=AKeyPair.createSeeded(831);
	private static final AKeyPair BOB=AKeyPair.createSeeded(832);
	private static final Supplier<CVMLong> CLOCK=() -> CVMLong.create(100);

	private static DLFSRegion author() {
		return DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,ALICE::signData,CLOCK);
	}

	@Test void readOnlyDirectoryWatchSeesOnlyPublishedEditsWithinItsScope() throws Exception {
		var region=author();
		var owner=ALICE.getAccountKey();
		var drive=region.drives(owner).createDrive("home");
		drive.createDirectory("docs");
		var signatures=new AtomicInteger();
		var draft=region.draftDrives(owner,value->{
			signatures.incrementAndGet();
			return ALICE.signData(value);
		});
		try (var view=drive.subtree("docs");var service=view.fileSystem().newWatchService()) {
			var fs=view.fileSystem();
			var key=fs.getRoot().register(service,StandardWatchEventKinds.ENTRY_CREATE);
			var work=draft.component().drive("home");
			work.createFile("outside");
			work.resolve("docs").createFile("inside");
			assertNull(service.poll());
			assertEquals(0,signatures.get());
			draft.sync();
			assertEquals(1,signatures.get());
			assertSame(key,service.poll());
			var batch=key.pollEvents();
			assertEquals(1,batch.size());
			assertEquals(fs.getPath("inside"),batch.getFirst().context());
		}
	}

	@Test void anExplicitSignerCannotFallBackToTheRegionsDefaultSigner() {
		var region=author();
		var owner=ALICE.getAccountKey();
		var before=region.value();
		var scoped=region.drives(owner,BOB::signData);
		assertThrows(IllegalStateException.class,() -> scoped.createDrive("home"));
		assertSame(before,region.value());
		assertNotNull(region.drives(owner).createDrive("home"));
	}

	@Test void aCachedDraftSignatureMustStillBeAuthorisedAtPublication() {
		var owner=Strings.create("project");
		var current=new AtomicReference<>(ALICE);
		var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,
			(id,key) -> owner.equals(id) && current.get().getAccountKey().equals(key),null,CLOCK,30);
		var draft=region.draftDrives(owner,ALICE::signData);
		draft.component().createDrive("home");
		var signed=draft.signedValue();
		current.set(BOB);
		assertThrows(IllegalStateException.class,draft::signedValue);
		assertThrows(IllegalStateException.class,draft::sync);
		assertNull(region.get(owner));
		assertSame(signed.getValue(),draft.component().value());
		current.set(ALICE);
		draft.sync();
		assertEquals(signed,region.get(owner));
	}

	@Test void explicitAuthorsShareLiveLocationsWithoutGivingTheRelayASigner() throws Exception {
		var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,null,CLOCK);
		var owner=ALICE.getAccountKey();
		var alice=region.drives(owner,ALICE::signData);
		var drive=alice.createDrive("home");
		var first=drive.fileSystem();
		var other=region.drives(owner,ALICE::signData).drive("home").fileSystem();
		assertNotSame(first,other);
		assertTrue(first.isSameDrive(other));
		assertTrue(first.isSameDrive(region.drives(owner).drive("home").fileSystem()));
		var dir=first.getPath("/docs");
		Files.createDirectory(dir);
		var source=first.getPath("/docs/before");
		Files.writeString(source,"one");
		var destination=other.getPath("docs/temp/../after");
		assertNotEquals(dir,other.getPath("/docs"));
		assertSame(dir,first.localPath(dir));
		assertEquals(dir,first.localPath(other.getPath("/docs")));
		assertTrue(first.localPath(destination).startsWith(dir));
		assertEquals(first.getPath("/docs/after"),first.localPath(destination));
		assertFalse(first.localPath(other.getPath("/docs/../outside")).startsWith(dir));
		Files.move(source,destination,StandardCopyOption.ATOMIC_MOVE);
		assertFalse(Files.exists(source));
		assertEquals("one",Files.readString(destination));
		assertEquals(CLOCK.get(),drive.timestamp());

		var bob=region.drives(BOB.getAccountKey(),BOB::signData).createDrive("home");
		for (var distinct:new DLFSDrive[]{bob,alice.createDrive("archive"),drive.fork(),drive.snapshot(),
				region.fork().drives(owner,ALICE::signData).drive("home")}) {
			assertFalse(first.isSameDrive(distinct.fileSystem()));
			assertNull(first.localPath(distinct.fileSystem().getPath("/docs")));
		}
		assertThrows(AtomicMoveNotSupportedException.class,() ->
			Files.move(destination,bob.fileSystem().getPath("/after"),StandardCopyOption.ATOMIC_MOVE));
		var before=region.value();
		assertThrows(IllegalStateException.class,() -> region.drives(owner).createDrive("unsigned"));
		assertThrows(IllegalStateException.class,() -> region.drives(owner,BOB::signData).createDrive("wrong-key"));
		assertSame(before,region.value());
		other.close();
		assertThrows(ClosedFileSystemException.class,() -> first.localPath(destination));
		assertThrows(ClosedFileSystemException.class,() -> other.localPath(dir));
	}

	@Test void explicitDraftSignersUseTheRegionsVerifierAndIndependentWorkingLocations() throws Exception {
		var owner=Strings.create("project");
		var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,
			(id,key) -> owner.equals(id) && ALICE.getAccountKey().equals(key),null,CLOCK,30);
		var live=region.drives(owner,ALICE::signData).createDrive("home");
		var calls=new AtomicInteger();
		var draft=region.draftDrives(owner,value -> {
			calls.incrementAndGet();
			return ALICE.signData(value);
		});
		var working=draft.component().drive("home");
		var independent=region.draftDrives(owner,BOB::signData);
		var other=independent.component().drive("home");
		assertFalse(working.fileSystem().isSameDrive(live.fileSystem()));
		assertFalse(working.fileSystem().isSameDrive(other.fileSystem()));
		working.createFile("note").setMetadata(CVMLong.ONE);
		assertEquals(CLOCK.get(),working.timestamp());
		assertFalse(live.resolve("note").exists());
		assertEquals(0,calls.get());
		draft.sync();
		assertEquals(1,calls.get());
		assertTrue(live.resolve("note").exists());
		assertFalse(other.resolve("note").exists());
		other.createFile("private");
		var before=region.value();
		assertThrows(IllegalStateException.class,independent::signedValue);
		assertSame(before,region.value());
	}

	/** A separate backup register can sign an entire drive record with its own timestamp. */
	@Test void replicateOneDriveUsingItsOwnTimestamp() throws Exception {
		var now=new AtomicReference<>(CVMLong.ONE);
		var drive=DLFSDrive.create(now::get);
		var owner=DID.forKey(ALICE.getAccountKey());
		var name=Strings.create("home");
		drive.setIdentity(owner,"home");
		var order=new TimestampOrder<AHashMap<Keyword,ACell>>(record ->
			DLFSDriveRecord.isValid(record) && owner.equals(record.get(DLFSDriveRecord.OWNER))
				&& name.equals(record.get(DLFSDriveRecord.NAME))?DLFSDriveRecord.timestamp(record):null);
		var publisher=new OwnedMap<AString,AHashMap<Keyword,ACell>>(new Root<>(),order,
			(subject,key) -> owner.equals(subject) && ALICE.getAccountKey().equals(key));
		var backup=publisher.rebind(new Root<>());
		publisher.mergeAt(ALICE.signData(drive.value()),owner);
		backup.merge(publisher.value());
		var initial=backup.get(owner);
		var draft=publisher.draft(owner,ALICE::signData,drive::rebind);
		assertSame(initial,draft.signedValue());
		now.set(CVMLong.TWO);
		var fs=draft.component().fileSystem();
		Files.writeString(fs.getPath("/file"),"private");
		var snapshot=draft.signedValue();
		assertSame(draft.component().value(),snapshot.getValue());
		assertEquals(CVMLong.TWO,DLFSDriveRecord.timestamp(snapshot.getValue()));
		assertSame(initial,publisher.get(owner));
		draft.sync();
		backup.merge(publisher.value());
		backup.mergeAt(initial,owner);
		var newer=snapshot.getValue().assoc(DLFSDriveRecord.TIMESTAMP,CVMLong.create(3));
		backup.mergeAt(BOB.signData(newer),owner);
		backup.mergeAt(ALICE.signData(newer.assoc(DLFSDriveRecord.NAME,Strings.create("wrong"))),owner);
		backup.mergeAt(ALICE.signData(newer.assoc(DLFSDriveRecord.OWNER,DID.forKey(BOB.getAccountKey()))),owner);
		assertSame(snapshot,backup.get(owner));
	}

	@Test void draftBatchesFileAndRegistryEditsUntilTheOwnerNeedsASignature() throws Exception {
		var signatures=new AtomicInteger();
		var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,value -> {
			signatures.incrementAndGet();
			return ALICE.signData(value);
		},CLOCK);
		var owner=ALICE.getAccountKey();
		var draft=region.draftDrives(owner);
		var drives=draft.component();
		var drive=drives.createDrive("home");
		var fs=drive.fileSystem();
		Files.writeString(fs.getPath("/first"),"first");
		Files.writeString(fs.getPath("/second"),"second");
		fs.sync();
		drives.execute(batch -> batch.createDrive("archive"));
		drives.sync();
		assertEquals(CLOCK.get(),DLFSNode.getUTime(drive.root()));
		assertEquals(0,signatures.get());
		assertNull(region.get(owner));

		var snapshot=draft.signedValue();
		assertNull(region.get(owner));
		assertEquals(1,signatures.get());
		draft.sync();
		assertSame(snapshot,region.get(owner));
		assertEquals(1,signatures.get());
		var live=region.drives(owner);
		assertNotNull(live.drive("archive"));
		assertNotEquals(live.drive("home").location(),drive.location());
		assertEquals("second",Files.readString(live.drive("home").fileSystem().getPath("/second")));

		var concurrent=region.draftDrives(owner);
		concurrent.component().createDrive("other");
		concurrent.sync();
		Files.writeString(fs.getPath("/third"),"third");
		assertEquals(2,signatures.get());
		draft.sync();
		assertEquals(3,signatures.get(),"sign only the reconciled registry");
		assertNotNull(live.drive("other"));
		assertEquals("third",Files.readString(live.drive("home").fileSystem().getPath("/third")));
	}

	@Test void relayReusesEnvelopesButOnlyAnAuthorCanCombineDivergentFiles() throws Exception {
		var left=author();
		Files.writeString(left.drives(ALICE.getAccountKey()).createDrive("home")
			.fileSystem().getPath("/left"),"left");
		var right=author();
		Files.writeString(right.drives(ALICE.getAccountKey()).createDrive("home")
			.fileSystem().getPath("/right"),"right");
		var relay=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null);
		relay.merge(left.value());
		var before=relay.value();
		// A relay cannot sign a merged value; it can only adopt existing envelopes.
		relay.merge(right.value());
		assertSame(before,relay.value());
		assertThrows(IllegalStateException.class,() -> relay.drives(ALICE.getAccountKey()).createDrive("no"));

		left.merge(right.value());
		var combined=left.value().get(ALICE.getAccountKey());
		assertTrue(combined.checkSignature());
		relay.mergeAt(combined,ALICE.getAccountKey());
		assertSame(combined,relay.value().get(ALICE.getAccountKey()));
		var fs=relay.drives(ALICE.getAccountKey()).drive("home").fileSystem();
		assertEquals("left",Files.readString(fs.getPath("/left")));
		assertEquals("right",Files.readString(fs.getPath("/right")));
	}

	@Test void keepsTheComponentMergeRules() throws Exception {
		var left=author();
		Files.writeString(left.drives(ALICE.getAccountKey()).createDrive("home")
			.fileSystem().getPath("/left"),"left");
		var right=author();
		Files.writeString(right.drives(ALICE.getAccountKey()).createDrive("home")
			.fileSystem().getPath("/right"),"right");
		var bobs=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,BOB::signData,CLOCK);
		Files.writeString(bobs.drives(BOB.getAccountKey()).createDrive("home")
			.fileSystem().getPath("/bob"),"bob");
		var relay=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,null,CLOCK);
		assertNull(ComponentChecks.checkCommutingDeliveries(author(),left.value(),bobs.value()));
		// The author signs the merge of an owner's divergent values; a relay keeps its own
		assertNull(ComponentChecks.checkDeliveries(author(),left.value(),right.value()));
		assertNull(ComponentChecks.checkDeliveries(relay,left.value(),right.value()));

		var signed=left.value().get(ALICE.getAccountKey());
		// Stamped beyond the clock's admission bound, in a drive the held value has
		var future=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,ALICE::signData,
			() -> CVMLong.create(CLOCK.get().longValue()+DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW+1));
		Files.writeString(future.drives(ALICE.getAccountKey()).createDrive("home")
			.fileSystem().getPath("/future"),"future");
		ACell[] refused={
			Maps.of(BOB.getAccountKey(),signed),
			Maps.of(ALICE.getAccountKey(),bobs.value().get(BOB.getAccountKey())),
			Maps.of(ALICE.getAccountKey(),SignedData.create(ALICE.getAccountKey(),signed.getSignature(),Ref.get(Maps.empty()))),
			Maps.of(ALICE.getAccountKey(),ALICE.signData(CVMLong.ONE)),
			future.value(),
			CVMLong.ONE};
		assertNull(ComponentChecks.checkRefusedDeliveries(author(),left.value(),refused));
		assertNull(ComponentChecks.checkRefusedDeliveries(relay,left.value(),refused));
	}

	@Test void customOwnerRuleControlsExistingViewsAndIncomingEnvelopes() throws Exception {
		var owner=Strings.create("team-files");
		var key=new AtomicReference<>(ALICE);
		var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,
			(identity,signer) -> owner.equals(identity) && key.get().getAccountKey().equals(signer),
			(identity,value) -> key.get().signData(value),CLOCK,30);
		var drive=region.drives(owner).createDrive("home");
		var fs=drive.fileSystem();
		Files.writeString(fs.getPath("/before"),"Alice");
		var old=region.value().get(owner);
		assertEquals(ALICE.getAccountKey(),old.getAccountKey());
		assertThrows(IllegalStateException.class,() -> region.drives(Strings.create("unknown")).createDrive("no"));

		// Authority may rotate without rebuilding views; both callbacks see the same local rule.
		key.set(BOB);
		Files.writeString(fs.getPath("/after"),"Bob");
		var current=region.value();
		assertEquals(BOB.getAccountKey(),current.get(owner).getAccountKey());
		assertTrue(current.get(owner).checkSignature());
		region.mergeAt(old,owner);
		assertSame(current,region.value());
		for (boolean whole:new boolean[]{false,true}) {
			var receiver=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,
				(identity,signer) -> owner.equals(identity) && BOB.getAccountKey().equals(signer),
				null,CLOCK,30);
			if (whole) receiver.merge(current);
			else receiver.mergeAt(current.get(owner),owner);
			assertEquals(current,receiver.value());
		}
		var relay=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null);
		relay.merge(current);
		assertTrue(relay.value().isEmpty(),"indirect ownership needs an explicit verifier");
	}

	@Test void failedAuthoringDuringForkSyncChangesNeitherSnapshot() throws Exception {
		var fail=new AtomicBoolean();
		var available=new AtomicBoolean(true);
		var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,value -> {
			if (fail.get()) throw new IllegalStateException("signer unavailable");
			return available.get()?ALICE.signData(value):null;
		},CLOCK);
		region.drives(ALICE.getAccountKey()).createDrive("home");
		var fork=region.fork();
		Files.writeString(region.drives(ALICE.getAccountKey()).drive("home").fileSystem().getPath("/live"),"live");
		Files.writeString(fork.drives(ALICE.getAccountKey()).drive("home").fileSystem().getPath("/draft"),"draft");
		var live=region.value();
		var draft=fork.value();
		fail.set(true);
		assertThrows(IllegalStateException.class,fork::sync);
		assertSame(live,region.value());
		assertSame(draft,fork.value());
		fail.set(false);
		available.set(false);
		assertThrows(MergeConflictException.class,fork::sync);
		assertSame(live,region.value());
		assertSame(draft,fork.value());
		available.set(true);
		fork.sync();
		var fs=region.drives(ALICE.getAccountKey()).drive("home").fileSystem();
		assertEquals("live",Files.readString(fs.getPath("/live")));
		assertEquals("draft",Files.readString(fs.getPath("/draft")));
	}

	@Test void clockReachesDrivesFilesForksAndSnapshots() throws Exception {
		var time=new AtomicReference<>(CVMLong.create(100));
		var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,ALICE::signData,time::get);
		var drive=region.drives(ALICE.getAccountKey()).createDrive("home");
		assertEquals(time.get(),DLFSNode.getUTime(drive.root()));
		time.set(CVMLong.create(125));
		Files.createDirectory(drive.fileSystem().getPath("/original-clock"));
		assertEquals(time.get(),DLFSNode.getUTime(drive.root()));
		// The NIO adapter owns the same explicit clock policy for its derived views.
		var replacement=new AtomicReference<>(CVMLong.create(150));
		((DLFSLocal)drive.fileSystem()).setClock(replacement::get);
		var fork=drive.fork();
		var snapshot=((DLFSLocal)drive.fileSystem()).clone();
		replacement.set(CVMLong.create(200));
		for (var fs:new DLFSLocal[]{(DLFSLocal)drive.fileSystem(),(DLFSLocal)fork.fileSystem(),snapshot}) {
			var path=fs.getPath("/file");
			Files.writeString(path,"clock");
			assertEquals(replacement.get(),DLFSNode.getUTime(fs.getNode((DLPath)path)));
		}
	}

	@Test void futureTimestampAdmissionSurvivesContextRemoval() throws Exception {
		var signatures=new AtomicInteger();
		var region=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,
			(owner,key) -> key.equals(owner),
			(owner,value) -> { signatures.incrementAndGet(); return ALICE.signData(value); },CLOCK,30);
		var local=region.drives(ALICE.getAccountKey()).createDrive("home").fileSystem();
		Files.writeString(local.getPath("/file"),"current");
		var future=DLFSRegion.connect(Cursors.root(DLFSRegion.LATTICE.zero()),null,
			ALICE::signData,() -> CVMLong.create(131));
		Files.writeString(future.drives(ALICE.getAccountKey()).createDrive("home")
			.fileSystem().getPath("/file"),"future");
		var before=region.value();
		int signed=signatures.get();
		region.merge(future.value());
		assertSame(before,region.value());
		assertEquals(signed,signatures.get(),"rejected input does not invoke the signer");
		assertEquals("current",Files.readString(local.getPath("/file")));
	}
}
