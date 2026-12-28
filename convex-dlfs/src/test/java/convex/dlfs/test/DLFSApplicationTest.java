package convex.dlfs.test;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.RefDirect;
import convex.core.data.RefSoft;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.store.MemoryStore;
import convex.dlfs.DLFSApplication;
import convex.dlfs.DLFSDrive;
import convex.dlfs.DLFSRegion;
import convex.etch.EtchStore;
import convex.lattice.fs.DLFSLattice;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.DLFileSystem;
import convex.lattice.fs.DLPath;
import convex.lattice.LatticeHost;
import convex.lattice.Regions;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Root;
import convex.test.lattice.ComponentChecks;

/** Component boundaries, independent of transport or disk-store lifecycle. */
public class DLFSApplicationTest {
	private static final AKeyPair OWNER=AKeyPair.createSeeded(821);
	private static final AKeyPair OTHER=AKeyPair.createSeeded(822);
	private static final Keyword UNRELATED=Keyword.intern("unrelated");

	/** Hosts this test created, closed after it */
	private final List<LatticeHost<?>> hosts=new ArrayList<>();

	@AfterEach
	void closeHosts() {
		List<Executable> cleanup=new ArrayList<>();
		for (LatticeHost<?> host:hosts) cleanup.add(host::close);
		assertAll("Close this test's hosts",cleanup);
	}

	/** Records a host this test created, so it closes after the test */
	private <V extends ACell> LatticeHost<V> owned(LatticeHost<V> host) {
		hosts.add(host);
		return host;
	}

	private static DLFSApplication files(LatticeHost<Index<Keyword,ACell>> host) {
		return host.addApplication(new DLFSApplication(host,OWNER::signData,() -> CVMLong.create(100),
			DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW));
	}

	@Test void emptyApplicationAndUnknownDeliveriesDoNotChangeTheRoot() {
		var host=owned(LatticeHost.create());
		var before=host.cursor().get();
		var app=files(host);
		assertSame(before,host.cursor().get(),"construction is read-only");
		app.sync();
		host.merge(Index.of(UNRELATED,CVMLong.ONE));
		host.mergeAt(CVMLong.TWO,UNRELATED);
		assertSame(before,host.cursor().get());
	}

	@Test void reboundApplicationWorksOnItsOwnStorage() {
		var host=owned(LatticeHost.create());
		var before=host.cursor().get();
		var app=files(host);
		var draft=new Root<>(before);
		var rebound=app.rebind(draft);
		assertNotSame(app.dlfs(),rebound.dlfs());
		rebound.drives(OWNER.getAccountKey()).createDrive("home");
		assertNotNull(draft.get().get(Keywords.FS));
		assertSame(before,host.cursor().get());
	}

	@Test void keepsTheComponentRules() throws Exception {
		var app=files(owned(LatticeHost.create()));
		var mine=files(owned(LatticeHost.create()));
		Files.writeString(mine.drives(OWNER.getAccountKey()).createDrive("home").fileSystem().getPath("/mine"),"mine");
		var other=new DLFSApplication(owned(LatticeHost.create()),OTHER::signData,() -> CVMLong.create(100),
			DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW);
		Files.writeString(other.drives(OTHER.getAccountKey()).createDrive("home").fileSystem().getPath("/other"),"other");
		assertNull(ComponentChecks.checkCommutingDeliveries(app,mine.value(),other.value()));

		// The other owner's envelope under this owner's key
		Index<Keyword,ACell> misfiled=Index.of(Keywords.FS,
			Maps.of(OWNER.getAccountKey(),other.dlfs().value().get(OTHER.getAccountKey())));
		assertNull(ComponentChecks.checkRefusedDeliveries(app,mine.value(),misfiled,CVMLong.ONE,Maps.empty()));
		// A delivery for the region at :fs merges as the region alone merges it
		assertNull(ComponentChecks.checkChildDeliveries(mine,Keywords.FS,mine.dlfs(),
			other.dlfs().value(),misfiled.get(Keywords.FS),CVMLong.ONE));

		// Each side writes another file in the owner's drive, which the author signs again
		assertNull(ComponentChecks.checkConcurrentEdits(app,mine.value(),writes("/a","a"),writes("/b","b")));
	}

	/** An edit writing a file in the owner's home drive. */
	private static Consumer<DLFSApplication> writes(String path,String text) {
		return app -> {
			try {
				Files.writeString(app.drives(OWNER.getAccountKey()).drive("home").fileSystem().getPath(path),text);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		};
	}

	@Test void applicationsOnOneHostHaveIndependentTimestampAdmission() {
		var strictKey=Keyword.intern("strict");
		var tolerantKey=Keyword.intern("tolerant");
		var time=new java.util.concurrent.atomic.AtomicReference<>(CVMLong.create(100));
		var host=owned(LatticeHost.create());
		var strict=host.addApplication(new DLFSApplication(host,null,time::get,0,strictKey));
		var tolerant=host.addApplication(new DLFSApplication(host,null,time::get,30,tolerantKey));
		var source=new DLFSApplication(owned(LatticeHost.create()),OWNER::signData,() -> CVMLong.create(90),30);
		source.drives(OWNER.getAccountKey()).createDrive("home");
		var baseline=source.dlfs().value();
		host.merge(Index.of(strictKey,baseline,tolerantKey,baseline));
		var later=new DLFSApplication(owned(LatticeHost.create()),OWNER::signData,() -> CVMLong.create(130),30);
		later.drives(OWNER.getAccountKey()).createDrive("home");
		var region=later.dlfs().value();
		var signed=region.get(OWNER.getAccountKey());
		// A root delivery gives the same envelope to two different application policies.
		host.merge(Index.of(strictKey,region,tolerantKey,region));
		assertEquals(baseline,strict.dlfs().value());
		assertSame(signed,tolerant.dlfs().value().get(OWNER.getAccountKey()));
		// Path delivery uses the same rule. Advancing only the component clock admits it.
		host.mergeAt(signed,strictKey,OWNER.getAccountKey());
		assertEquals(baseline,strict.dlfs().value());
		time.set(CVMLong.create(130));
		host.mergeAt(signed,strictKey,OWNER.getAccountKey());
		assertSame(signed,strict.dlfs().value().get(OWNER.getAccountKey()));
	}

	@Test void rootRegionAndOwnerDeliveryEnforceTheSameSignedBoundary() throws Exception {
		var source=files(owned(LatticeHost.create()));
		Files.writeString(source.drives(OWNER.getAccountKey()).createDrive("home")
			.fileSystem().getPath("/hello"),"hello");
		var region=source.dlfs().value();
		var signed=region.get(OWNER.getAccountKey());
		var forged=SignedData.create(OWNER.getAccountKey(),signed.getSignature(),Ref.get(Maps.empty()));

		for (int depth=0;depth<=2;depth++) {
			var host=owned(LatticeHost.create());
			var app=files(host);
			host.cursor().updateAndGet(root -> root.assoc(UNRELATED,CVMLong.ONE));
			if (depth==0) host.merge(source.value().assoc(UNRELATED,CVMLong.TWO));
			else if (depth==1) host.mergeAt(region,Keywords.FS);
			else host.mergeAt(signed,Keywords.FS,OWNER.getAccountKey());
			assertEquals(region,app.dlfs().value());
			var before=host.cursor().get();

			// Replays, wrong signers, corrupt signatures and unsigned interiors are inert.
			host.mergeAt(signed,Keywords.FS,OWNER.getAccountKey());
			host.mergeAt(Maps.of(OTHER.getAccountKey(),signed),Keywords.FS);
			host.mergeAt(signed,Keywords.FS,OTHER.getAccountKey());
			host.mergeAt(forged,Keywords.FS,OWNER.getAccountKey());
			host.mergeAt(Maps.of(OWNER.getAccountKey(),forged),Keywords.FS);
			host.mergeAt(CVMLong.ONE,Keywords.FS);
			host.mergeAt(CVMLong.ONE,Keywords.FS,OWNER.getAccountKey());
			host.mergeAt(Maps.empty(),Keywords.FS,OWNER.getAccountKey(),Keywords.VALUE);
			assertSame(before,host.cursor().get());
			assertEquals(CVMLong.ONE,host.cursor().get().get(UNRELATED));
		}
	}

	@Test void stagedApplicationReconcilesIncomingFilesWithoutPublishingPendingEdits() throws Exception {
		var host=owned(LatticeHost.create());
		var staged=host.addApplication(new DLFSApplication(host,OWNER::signData,() -> CVMLong.create(100),
			DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW).fork());
		var viewer=host.addApplication(new Regions(host.cursor()));
		var published=view(viewer,null);
		var local=staged.drives(OWNER.getAccountKey()).createDrive("home").fileSystem();
		Files.writeString(local.getPath("/local"),"local");

		var remoteHost=owned(LatticeHost.create());
		var remote=files(remoteHost).drives(OWNER.getAccountKey()).createDrive("home").fileSystem();
		Files.writeString(remote.getPath("/remote"),"remote");
		host.merge(remoteHost.cursor().get());
		assertEquals("remote",Files.readString(local.getPath("/remote")));
		assertEquals("local",Files.readString(local.getPath("/local")));
		assertNull(host.cursor().get().get(Keywords.FS),"delivery must not publish the staged application");

		host.cursor().updateAndGet(root -> root.assoc(UNRELATED,CVMLong.ONE));
		viewer.sync();
		assertNull(host.cursor().get().get(Keywords.FS),"an application viewing the files does not publish them");
		staged.sync();
		var home=published.drives(OWNER.getAccountKey()).drive("home").fileSystem();
		assertEquals("local",Files.readString(home.getPath("/local")));
		assertEquals("remote",Files.readString(home.getPath("/remote")));
		assertTrue(signedFiles(host).checkSignature());
		assertEquals(CVMLong.ONE,host.cursor().get().get(UNRELATED));

		// A later delivery still reaches the working copy
		Files.writeString(remote.getPath("/later"),"later");
		host.merge(remoteHost.cursor().get());
		assertEquals("later",Files.readString(local.getPath("/later")));

		// Both sides change: another application writes live while this one has pending edits
		var writer=view(new Regions(host.cursor()),OWNER::signData);
		Files.writeString(writer.drives(OWNER.getAccountKey()).drive("home").fileSystem().getPath("/live"),"live");
		Files.writeString(local.getPath("/pending"),"pending");
		staged.sync();
		assertEquals("live",Files.readString(local.getPath("/live")));
		assertEquals("live",Files.readString(home.getPath("/live")));
		assertEquals("pending",Files.readString(home.getPath("/pending")));
		assertEquals("later",Files.readString(home.getPath("/later")));
		assertTrue(signedFiles(host).checkSignature());
		assertEquals(CVMLong.ONE,host.cursor().get().get(UNRELATED));
	}

	/** The files region as another application on the host views it */
	private static DLFSRegion view(Regions application,
			Function<AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer) {
		return application.view(Keywords.FS,(AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> region) ->
			DLFSRegion.connect(region,null,signer,() -> CVMLong.create(100)));
	}

	/** The owner's signed drives as the host holds them */
	private static SignedData<?> signedFiles(LatticeHost<Index<Keyword,ACell>> host) {
		return RT.getIn(host.cursor().get(),Keywords.FS,OWNER.getAccountKey());
	}

	@Test void nestedRegionsCreateOnlyTheirOwnPathAndPreserveSiblingValues() throws Exception {
		var projects=Keyword.intern("projects");
		var documents=Keyword.intern("documents");
		var host=owned(LatticeHost.<Index<Keyword,ACell>>create(null,new MemoryStore()));
		var app=host.addApplication(new DLFSApplication(host,OWNER::signData,() -> CVMLong.create(100),
			DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW,projects,documents));
		assertNull(host.cursor().get());
		var drive=app.drives(OWNER.getAccountKey()).createDrive("home");
		assertEquals(List.of(projects,documents,OWNER.getAccountKey(),Strings.create("home")),
			drive.location().path());
		host.cursor().<Index<Keyword,ACell>>path(projects)
			.updateAndGet(value -> value.assoc(UNRELATED,CVMLong.ONE));
		var source=files(owned(LatticeHost.create()));
		source.drives(OWNER.getAccountKey()).createDrive("remote");
		host.mergeAt(source.dlfs().value(),projects,documents);
		assertNotNull(app.drives(OWNER.getAccountKey()).drive("remote"));
		assertEquals(CVMLong.ONE,host.cursor().<Index<Keyword,ACell>>path(projects).get().get(UNRELATED));
	}

	@Test void directAndNestedApplicationsHonourRootCreationPolicy() {
		for (Keyword[] path:List.of(new Keyword[0],new Keyword[] {Keyword.intern("projects"),Keywords.FS})) {
			var host=owned(LatticeHost.<Index<Keyword,ACell>>create(null,null));
			var app=host.addApplication(new DLFSApplication(host,OWNER::signData,() -> CVMLong.create(100),
				DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW,path) {
				@Override protected Index<Keyword,ACell> createContainer() {
					throw new UnsupportedOperationException("Explicit initialisation required");
				}
			});
			var drives=app.drives(OWNER.getAccountKey());
			assertNull(drives.drive("home"));
			app.sync();
			host.mergeAt(CVMLong.ONE,UNRELATED);
			assertNull(host.cursor().get());
			assertThrows(UnsupportedOperationException.class,() -> drives.createDrive("home"));
			assertNull(host.cursor().get(),"A refused write must not leave partial containers or signed state");
			host.cursor().set(Index.of(UNRELATED,CVMLong.TWO));
			assertNotNull(drives.createDrive("home"),"The same view works after explicit initialisation");
			assertEquals(CVMLong.TWO,host.cursor().get().get(UNRELATED));
		}
	}

	@Test void seededRootPreservesOpaqueRegionsAndMalformedNestedStorageIsNotReplaced() {
		var projects=Keyword.intern("projects");
		var opaque=Strings.intern("future region");
		var host=owned(LatticeHost.<Index<Keyword,ACell>>create(null,null));
		var app=host.addApplication(new DLFSApplication(host,OWNER::signData,() -> CVMLong.create(100),
			DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW,projects,Keywords.FS) {
			@Override protected Index<Keyword,ACell> createContainer() {
				return Index.of(UNRELATED,opaque);
			}
		});
		var drives=app.drives(OWNER.getAccountKey());
		assertNotNull(drives.createDrive("home"));
		assertSame(opaque,host.cursor().get().get(UNRELATED));
		for (ACell bad:List.<ACell>of(CVMLong.ONE,Maps.empty())) {
			host.cursor().set(Index.of(projects,bad,UNRELATED,opaque));
			var before=host.cursor().get();
			assertThrows(IllegalStateException.class,() -> drives.drive("home"));
			assertThrows(IllegalStateException.class,() -> drives.createDrive("other"));
			assertSame(before,host.cursor().get());
		}
	}

	/** The content of a file, as the drive holds it */
	private static ABlob content(DLFSDrive drive,String path) throws IOException {
		DLFileSystem files=drive.fileSystem();
		return DLFSNode.getData(files.getNode((DLPath)files.getPath(path)));
	}

	@SuppressWarnings("unchecked")
	@Test void aStagedDrivePersistsItsOwnFilesAndTheApplicationPersistsThemAll() throws Exception {
		// Below the interval at which content is saved as it is written
		byte[] payload=new byte[DLFileSystem.BLOB_PERSIST_INTERVAL-1];
		for (int i=0;i<payload.length;i++) payload[i]=(byte)(i*31);
		try (EtchStore store=EtchStore.createTemp("dlfs-staged-persist");
				LatticeHost<Index<Keyword,ACell>> host=LatticeHost.create(store)) {
			host.sync();
			var staged=host.addApplication(new DLFSApplication(host,OWNER::signData,() -> CVMLong.create(100),
				DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW).fork());
			var drives=staged.drives(OWNER.getAccountKey());
			DLFSDrive first=drives.createDrive("first");
			DLFSDrive second=drives.createDrive("second");
			Files.write(first.fileSystem().getPath("/a.bin"),payload);
			Files.write(second.fileSystem().getPath("/b.bin"),payload);
			assertInstanceOf(RefDirect.class,content(first,"/a.bin").getRef(0));

			first.persist(host::persist);
			assertInstanceOf(RefSoft.class,content(first,"/a.bin").getRef(0));
			assertInstanceOf(RefDirect.class,content(second,"/b.bin").getRef(0),"Another drive keeps its cells");

			staged.persist(host::persist);
			assertInstanceOf(RefSoft.class,content(second,"/b.bin").getRef(0));
			assertArrayEquals(payload,Files.readAllBytes(second.fileSystem().getPath("/b.bin")));
			var owners=(AHashMap<ACell,SignedData<ACell>>)staged.value().get(Keywords.FS);
			assertTrue(owners.get(OWNER.getAccountKey()).checkSignature());
			assertNull(host.cursor().get().get(Keywords.FS),"Persisting publishes nothing");
		}
	}
}
