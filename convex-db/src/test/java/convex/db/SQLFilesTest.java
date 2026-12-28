package convex.db;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.calcite.jdbc.CalciteConnection;
import org.junit.jupiter.api.Test;

import convex.core.data.ABlob;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.db.calcite.DirectoryTable;
import convex.db.lattice.RowLWW;
import convex.db.lattice.SQLSchema;
import convex.lattice.cursor.Cursors;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLFSEntryComponent;
import convex.lattice.fs.DLFSSnapshot;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.DLFSView;

class SQLFilesTest {
	@Test void aCapturedSchemaResolvesRowsAfterTheLiveTableAndMountAreGone() throws Exception {
		var tables=SQLSchema.create();
		var users=Strings.create("users");
		tables.createTable("users",new String[]{"id","name"});
		tables.insert("users",1,"Ada");
		DLFSView<?> frozen;
		DLFSEntryComponent<?> table;
		try (var drive=tables.asDrive()) {
			assertTrue(drive.isReadOnly());
			assertNull(drive.resolve("users/1.cvx").child(users));
			frozen=drive.snapshot();
			table=drive.resolve("users").snapshot();
			tables.dropTable("users");
			assertNull(drive.child(users));
		}
		try (frozen) {
			var key=Strings.create("1.cvx");
			var row=frozen.child(users).child(key);
			assertEquals(Strings.create("[1 \"Ada\"]").toBlob(),row.data());
			assertEquals(row.data(),table.child(key).data());
			assertEquals(row.value(),table.resolve(key).value());
		}
	}

	@Test void tableAndRowViewsAreLiveButOpenReadersKeepTheirSnapshot() throws Exception {
		var tables=SQLSchema.create();
		try (var drive=tables.asDrive()) {
			var fs=drive.fileSystem();
			var path=fs.getPath("/users/1.cvx");
			assertFalse(Files.exists(path));
			tables.createTable("users",new String[]{"id","name"});
			tables.insert("users",1,"Ada");
			assertEquals("[1 \"Ada\"]",Files.readString(path));
			try (var in=Files.newInputStream(path)) {
				tables.insert("users",1,"Grace");
				assertEquals("[1 \"Ada\"]",new String(in.readAllBytes(),StandardCharsets.UTF_8));
			}
			assertEquals("[1 \"Grace\"]",Files.readString(path));
			assertFalse(Files.exists(fs.getPath("/users/01.cvx")));
			assertThrows(ReadOnlyFileSystemException.class,() -> Files.writeString(path,"no"));
			assertTrue(DLFSNode.isDirectory(fs.getNode(fs.getRoot())));
			tables.deleteByKey("users",CVMLong.ONE);
			assertFalse(Files.exists(path));
			try (var names=Files.list(path.getParent())) { assertEquals(0,names.count()); }
			tables.dropTable("users");
			assertFalse(Files.exists(path.getParent()));
		}
	}

	@Test void pathsRoundTripNamesAndKeysThatContainSlashes() throws Exception {
		var tables=SQLSchema.create();
		tables.createTable("a/b",new String[]{"key"});
		tables.insert("a/b","../b");
		tables.insert("a/b","x".repeat(150));
		try (var drive=tables.asDrive();var paths=Files.walk(drive.fileSystem().getRoot())) {
			var files=paths.filter(Files::isRegularFile).toList();
			assertEquals(2,files.size());
			for (var file:files) {
				assertEquals(2,file.getNameCount());
				assertTrue(Files.readString(file).startsWith("[\""));
			}
		}
	}

	@Test void longTableNameHasOnlyItsListedPath() throws Exception {
		var tables=SQLSchema.create();
		String prefix="a".repeat(DLFS.MAX_NAME_LENGTH);
		tables.createTable(prefix+"b",new String[]{"id"});
		try (var drive=tables.asDrive();var names=Files.list(drive.fileSystem().getRoot())) {
			var path=names.findFirst().orElseThrow();
			assertTrue(path.getFileName().toString().startsWith("~"));
			assertTrue(Files.isDirectory(path));
			assertFalse(Files.exists(drive.fileSystem().getPath("/"+prefix)));
		}
	}

	@Test void nativeFilesAndLiveDatabaseShareAMount() throws Exception {
		var tables=SQLSchema.create();
		try (var nativeFiles=DLFS.create();var db=tables.asDrive();
				var fs=DLFS.mount(() -> DLFSEntry.directory(Map.of(
					Strings.create("files"),DLFSEntry.of(nativeFiles.getCursor().get()),
					Strings.create("db"),db.entry())))) {
			Files.writeString(nativeFiles.getPath("/readme"),"native");
			tables.createTable("items",new String[]{"id"});
			tables.insert("items",42);
			assertEquals("native",Files.readString(fs.getPath("/files/readme")));
			assertEquals("[42]",Files.readString(fs.getPath("/db/items/42.cvx")));
			try (var snapshot=fs.clone()) {
				tables.deleteByKey("items",CVMLong.create(42));
				assertFalse(Files.exists(fs.getPath("/db/items/42.cvx")));
				assertEquals("[42]",Files.readString(snapshot.getPath("/db/items/42.cvx")));
			}
		}
	}

	@Test void queryNativeFilesAndSkipContentOnMetadataScans() throws Exception {
		var db=ConvexDB.create(RowLWW::merge);
		try (var fs=DLFS.create();var c=db.getConnection("test");var stmt=c.createStatement()) {
			var schema=c.unwrap(CalciteConnection.class).getRootSchema();
			var reads=new AtomicInteger();
			schema.add("GENERATED",new DirectoryTable(() -> DLFSEntry.directory(Map.of(
				Strings.create("hello"),new DLFSSnapshot() {
					@Override public boolean isDirectory() { return false; }
					@Override public long size() { return 5; }
					@Override public ABlob data() { reads.incrementAndGet(); return Strings.create("bytes").toBlob(); }
				}))));
			try (var rows=stmt.executeQuery("SELECT NAME FROM GENERATED")) {
				assertTrue(rows.next());
				assertEquals("hello",rows.getString(1));
			}
			try (var rows=stmt.executeQuery("SELECT SIZE_BYTES FROM GENERATED")) {
				assertTrue(rows.next());
				assertEquals(5,rows.getLong(1));
			}
			assertEquals(0,reads.get());

			schema.add("NATIVE_FILES",new DirectoryTable(() -> DLFSEntry.of(fs.getCursor().get())));
			Files.writeString(fs.getPath("/data"),"abc");
			try (var rows=stmt.executeQuery("SELECT NAME, SIZE_BYTES FROM NATIVE_FILES")) {
				assertTrue(rows.next());
				assertEquals("data",rows.getString(1));
				assertEquals(3,rows.getLong(2));
			}
		}
	}

	@Test void queryAComposedDirectoryFromJDBC() throws Exception {
		var db=ConvexDB.create(RowLWW::merge);
		var state=Cursors.root(Strings.create("hello"));
		try (var drive=new DLFSView<>(state,text -> DLFSEntry.directory(Map.of(
				Strings.create("note"),DLFSEntry.file(text.toBlob(),CVMLong.ONE),
				Strings.create("sub"),DLFSEntry.directory(Map.of()))));
				var connection=db.getConnection("test"); var stmt=connection.createStatement()) {
			var calcite=connection.unwrap(CalciteConnection.class);
			calcite.getRootSchema().add("FILES",new DirectoryTable(() -> drive));
			try (var rows=stmt.executeQuery("SELECT NAME, SIZE_BYTES, CONTENT FROM FILES WHERE NOT IS_DIRECTORY")) {
				assertTrue(rows.next());
				assertEquals("note",rows.getString(1));
				assertEquals(5,rows.getLong(2));
				assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8),rows.getBytes(3));
				assertFalse(rows.next());
			}
			state.set(Strings.create("changed"));
			try (var rows=stmt.executeQuery("SELECT SUM(SIZE_BYTES) FROM FILES")) {
				assertTrue(rows.next());
				assertEquals(7,rows.getLong(1));
			}
		}
	}
}
