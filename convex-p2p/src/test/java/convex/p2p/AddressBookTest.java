package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.etch.EtchStore;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.LazyCursor;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Transactions;

class AddressBookTest {
	private static final AccountKey NODE=AccountKey.dummy("aa");
	private static final AString PEER=DID.forKey(NODE);
	private static final AString PERSON=Strings.create("did:web:example.com%3A8080");
	private static final Keyword TAGS=Keyword.intern("tags");

	@Test
	void editsStampOnlyChangesAndKeepApplicationKeysNested() {
		var time=new AtomicLong(20);
		var book=AddressBook.bind(Cursors.root(null),() -> CVMLong.create(time.getAndIncrement()));
		var payload=Maps.of(Keywords.TIMESTAMP,999L,Keywords.METADATA,"mine");
		book.put(PEER,payload);
		var record=book.record(PEER);
		assertEquals(Maps.of(Keywords.TIMESTAMP,20L,Keywords.METADATA,payload),record);
		book.put(PEER,Maps.of(Keywords.TIMESTAMP,999L,Keywords.METADATA,"mine"));
		book.update(PEER,metadata -> metadata);
		assertEquals(record,book.record(PEER));
		assertEquals(21,time.get());
		assertEquals(payload,book.update(PEER,m -> m.assoc(TAGS,PERSON)));
		assertEquals(CVMLong.create(21),book.record(PEER).get(Keywords.TIMESTAMP));
		book.remove(PEER);
		assertEquals(Maps.of(Keywords.TIMESTAMP,22L),book.record(PEER));
		assertNull(book.get(PEER));
		assertTrue(book.entries().isEmpty());
		assertFalse(book.remove(PEER));
		assertEquals(23,time.get());
		book.put(PEER,Maps.empty());
		assertEquals(Maps.empty(),book.get(PEER));
		assertEquals(CVMLong.create(23),book.record(PEER).get(Keywords.TIMESTAMP));
	}

	@Test
	void mergeSelectsWholeRecordsAndRetainsDeletionsAcrossReplays() {
		var clock=new AtomicLong(10);
		var first=AddressBook.bind(Cursors.root(null),() -> CVMLong.create(clock.getAndIncrement()));
		var second=AddressBook.bind(Cursors.root(null),() -> CVMLong.create(clock.getAndIncrement()));
		first.put(PEER,Maps.of("old",true));
		second.put(PERSON,Maps.of("name","Alice"));
		second.put(PEER,Maps.of("new",true));
		var old=second.value();
		first.mergeReplica(old);
		second.mergeReplica(first.value());
		assertEquals(13,clock.get());
		assertEquals(first.value(),second.value());
		assertEquals(Maps.of("new",true),first.get(PEER));
		assertEquals(2,first.entries().count());
		first.remove(PEER);
		first.mergeReplica(old);
		second.mergeReplica(first.value());
		second.mergeReplica(old);
		assertEquals(first.value(),second.value());
		assertNull(second.get(PEER));
		assertEquals(1,second.entries().count());
		second.put(PEER,Maps.empty());
		first.mergeReplica(second.value());
		assertEquals(Maps.empty(),first.get(PEER));
		assertEquals(15,clock.get());
	}

	@Test
	void equalTimesKeepTheHeldValueAndLaterEditsPreserveExtensionFields() {
		var time=new AtomicLong(10);
		var book=AddressBook.bind(Cursors.root(null),() -> CVMLong.create(time.get()));
		var extra=Keyword.intern("future");
		var incoming=Maps.of(Keywords.TIMESTAMP,10L,Keywords.METADATA,Maps.empty(),extra,PERSON);
		book.mergeReplica(Maps.of(PEER,incoming));
		book.mergeReplica(Maps.of(PEER,Maps.of(Keywords.TIMESTAMP,10L)));
		assertEquals(incoming,book.record(PEER));
		time.set(11);
		book.put(PEER,Maps.of("revision",2L));
		assertEquals(PERSON,book.record(PEER).get(extra));
		assertEquals(CVMLong.create(11),book.record(PEER).get(Keywords.TIMESTAMP));
	}

	@Test
	void invalidIncomingRecordsCannotReplaceMetadataOrBecomeRemovals() {
		var book=AddressBook.bind(Cursors.root(null),() -> CVMLong.ONE);
		book.put(PERSON,Maps.empty());
		var initial=book.value();
		for (ACell bad:new ACell[] {PERSON,Maps.empty(),Maps.of(Keywords.TIMESTAMP,"bad"),
				Maps.of(Keywords.TIMESTAMP,2L,Keywords.METADATA,null),
				Maps.of(Keywords.TIMESTAMP,2L,Keywords.METADATA,"bad"),
				Maps.of(Keywords.TIMESTAMP,2L,"other","bad")}) {
			book.mergeReplica(Maps.of(PERSON,bad,PEER,bad));
			assertEquals(initial,book.value());
		}
		book.mergeReplica(Maps.of("invalid",book.record(PERSON),null,book.record(PERSON)));
		assertEquals(initial,book.value());
		assertThrows(IllegalArgumentException.class,() -> book.mergeReplica(PERSON));
	}

	@Test
	void concurrentLocalForksUseTheSameClockAndMergeByDID() {
		var time=new AtomicLong(1);
		var root=AddressBook.bind(Cursors.root(Maps.empty()),() -> CVMLong.create(time.getAndIncrement()));
		var fork=root.fork();
		fork.put(PEER,Maps.empty());
		root.put(PERSON,Maps.empty());
		fork.sync();
		assertEquals(2,root.entries().count());
		assertEquals(CVMLong.ONE,root.record(PEER).get(Keywords.TIMESTAMP));
		assertEquals(3,time.get());
	}

	@Test
	void exactDIDsAndOpenMetadata() {
		var slot=Cursors.<ACell>root(null);
		var book=AddressBook.bind(slot);
		assertNull(book.get(PEER));
		assertFalse(book.remove(PERSON));
		assertNull(slot.get());
		var notes=Maps.of(TAGS,Vectors.of("work","review"),"settings",Maps.of("nested",42L));
		book.put(PERSON,notes);
		assertNull(book.get(Strings.create("did:web:example.com:8080")));
		assertNull(book.get(Strings.create("did:web:example.com%3A8080:g:reviewer")));
		var snapshot=book.snapshot();
		assertEquals(notes,book.update(PERSON,m -> m.assoc(PEER,Strings.EMPTY)));
		assertEquals(notes,snapshot.get(PERSON));
		assertEquals(notes,book.get(PERSON).dissoc(PEER));
		assertThrows(ReadOnlyCursorException.class,() -> snapshot.remove(PERSON));
		book.put(PEER,Maps.empty());
		assertEquals(2,book.entries().count());
		assertTrue(book.remove(PEER));
		assertFalse(book.remove(PEER));
		assertNotNull(book.get(PERSON));
	}

	@Test
	void ownersBookmarksAndPublishedStateStaySeparate() {
		var root=Cursors.root(Maps.of("alice",null,"bob",null,"bookmarks",null,"public",Maps.empty()));
		var alice=AddressBook.bind(root.path(Strings.create("alice")));
		var bob=AddressBook.bind(root.path(Strings.create("bob")));
		var bookmarks=P2PBookmarks.bind(root.path(Strings.create("bookmarks")));
		var note=Maps.of("name","Local description","saved",true);
		alice.put(PEER,note);
		assertTrue(bookmarks.list().isEmpty());
		assertNull(bob.get(PEER));
		bookmarks.save(NODE,Strings.create("Bookmark label"));
		assertTrue(bookmarks.forget(NODE));
		assertEquals(note,alice.get(PEER));
		assertTrue(bob.entries().isEmpty());
		assertEquals(Maps.empty(),root.path(Strings.create("public")).get());
		assertThrows(UnsupportedOperationException.class,() -> bob.merge(alice.value()));
	}

	@Test
	void watchersObserveOnlyCommits() {
		var root=Cursors.<ACell>root(Maps.empty());
		var key=Strings.create("private");
		var slot=LazyCursor.<ACell>create(root,key);
		var book=AddressBook.bind(slot);
		var snapshots=new ArrayList<AddressBook>();
		try (var watch=book.getWatcher().watch((old,next) -> snapshots.add(next))) {
			assertThrows(IllegalStateException.class,() -> Transactions.execute(root,draft -> {
				AddressBook.bind(LazyCursor.create(draft,key)).put(PERSON,Maps.empty());
				throw new IllegalStateException("abort");
			}));
			assertFalse(slot.exists());
			Transactions.execute(root,draft -> {
				var edits=AddressBook.bind(LazyCursor.create(draft,key));
				edits.put(PERSON,Maps.empty());
				edits.put(PEER,Maps.empty());
			});
			assertEquals(1,snapshots.size());
			book.remove(PERSON);
			assertEquals(2,snapshots.get(0).entries().count());
			assertEquals(1,snapshots.get(1).entries().count());
		}
	}

	@Test
	void invalidKeysAndCorruptEntriesFailClosed() {
		var slot=Cursors.<ACell>root(null);
		var book=AddressBook.bind(slot);
		for (String raw:new String[] {"alice","did:web:","did:example:%61","did:web:a/path","did:web:a#key","did:web:a?query"}) {
			AString did=Strings.create(raw);
			assertThrows(IllegalArgumentException.class,() -> book.put(did,Maps.empty()));
			assertThrows(IllegalArgumentException.class,() -> book.get(did));
			assertThrows(IllegalArgumentException.class,() -> book.remove(did));
		}
		assertNull(slot.get());
		for (ACell bad:new ACell[] {Strings.EMPTY,Maps.of(PEER,null),Maps.of(PEER,PERSON)}) {
			slot.set(bad);
			assertThrows(IllegalStateException.class,book::entries);
			assertThrows(IllegalStateException.class,() -> book.put(PEER,Maps.empty()));
			assertSame(bad,slot.get());
		}
	}

	@Test
	void privateRecordsPersistOffline() throws Exception {
		File file;
		var did=Strings.create("did:convex:13");
		var metadata=Maps.of(TAGS,Vectors.of("work"));
		try (var store=EtchStore.createTemp("address-book")) {
			file=store.getFile();
			var slot=Cursors.<ACell>root(null);
			AddressBook.bind(slot).put(did,metadata);
			store.setRootData(slot.get());
		}
		try (var store=EtchStore.create(file)) {
			var book=AddressBook.bind(Cursors.root(store.getRootData()));
			assertEquals(metadata,book.get(did));
		}
	}
}
