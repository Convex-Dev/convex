package convex.p2p;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.util.ArrayList;
import java.util.Map;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.etch.EtchStore;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.LazyCursor;
import convex.lattice.cursor.ReadOnlyCursorException;
import convex.lattice.cursor.Transactions;

class P2PBookmarksTest {
	private static final AccountKey A=AccountKey.dummy("aa");
	private static final AccountKey B=AccountKey.dummy("bb");
	private static final AString LABEL=Strings.create("Local name");

	@Test
	void membershipAndName() {
		var slot=Cursors.<ACell>root(null);
		var peers=P2PBookmarks.bind(slot);
		assertTrue(peers.list().isEmpty());
		assertFalse(peers.forget(A));
		assertNull(slot.get());
		peers.save(A,null);
		assertEquals(Map.of(A,Strings.EMPTY),peers.list());
		peers.save(A,LABEL);
		peers.save(B,Strings.EMPTY);
		var listed=peers.list();
		var snapshot=peers.snapshot();
		assertThrows(UnsupportedOperationException.class,() -> listed.remove(A));
		assertThrows(ReadOnlyCursorException.class,() -> snapshot.forget(B));
		peers.save(A,null);
		assertEquals(Strings.EMPTY,peers.list().get(A));
		assertTrue(peers.forget(B));
		assertFalse(peers.forget(B));
		assertEquals(Map.of(A,LABEL,B,Strings.EMPTY),listed);
		assertEquals(listed,snapshot.list());
		assertTrue(peers.forget(A));
		assertEquals(Maps.empty(),slot.get());
	}

	@Test
	void watchOnlyCommittedPrivateEdits() {
		var slot=LazyCursor.<ACell>create(Cursors.root(Maps.empty()),Strings.create("private"));
		var peers=P2PBookmarks.bind(slot);
		var snapshots=new ArrayList<P2PBookmarks>();
		try (var watch=peers.getWatcher().watch((old,next) -> snapshots.add(next))) {
			assertFalse(slot.exists());
			peers.save(A,null);
			assertThrows(IllegalArgumentException.class,() -> Transactions.execute(slot,draft -> {
				P2PBookmarks.bind(draft).save(B,LABEL);
				throw new IllegalArgumentException("abort");
			}));
			Transactions.execute(slot,draft -> {
				var edits=P2PBookmarks.bind(draft);
				edits.save(A,Strings.create("draft"));
				edits.save(A,LABEL);
				assertEquals(1,snapshots.size());
			});
			peers.save(A,LABEL);
			peers.save(A,null);
			peers.forget(A);
		}
		peers.save(B,null);
		assertEquals(4,snapshots.size());
		assertEquals(Map.of(A,Strings.EMPTY),snapshots.get(0).list());
		assertEquals(Map.of(A,LABEL),snapshots.get(1).list());
		assertEquals(Map.of(A,Strings.EMPTY),snapshots.get(2).list());
		assertTrue(snapshots.get(3).list().isEmpty());
		assertThrows(ReadOnlyCursorException.class,() -> snapshots.get(0).forget(A));
	}

	@Test
	void absentSlotCreatedOnlyOnSave() {
		var root=Cursors.root(Maps.empty());
		var slot=LazyCursor.<ACell>create(root,Strings.create("private"));
		var peers=P2PBookmarks.bind(slot);
		assertTrue(peers.list().isEmpty());
		assertFalse(peers.forget(A));
		assertFalse(slot.exists());
		peers.save(A,LABEL);
		assertEquals(Map.of(A,LABEL),peers.list());
	}

	@Test
	void unrelatedSettingsDoNotSaveAPeer() {
		var settings=Maps.of(Keyword.intern("colour"),Strings.create("blue"));
		var initial=Maps.of(A,settings,B,settings);
		var slot=Cursors.<ACell>root(initial);
		var peers=P2PBookmarks.bind(slot);
		assertTrue(peers.list().isEmpty());
		assertFalse(peers.forget(B));
		peers.save(A,null);
		peers.save(A,LABEL);
		assertEquals(Map.of(A,LABEL),peers.list());
		assertTrue(peers.forget(A));
		assertEquals(initial,slot.get());
	}

	@Test
	void principalSlotsAndTransactionRollback() {
		var alice=Strings.create("alice");
		var bob=Strings.create("bob");
		var root=Cursors.root(Maps.of(alice,null,bob,null));
		var first=P2PBookmarks.bind(root.path(alice));
		var second=P2PBookmarks.bind(root.path(bob));
		assertThrows(IllegalStateException.class,() -> Transactions.execute(root,draft -> {
			P2PBookmarks.bind(draft.path(alice)).save(A,LABEL);
			throw new IllegalStateException("abort");
		}));
		assertTrue(first.list().isEmpty());
		Transactions.execute(root,draft -> P2PBookmarks.bind(draft.path(alice)).save(A,LABEL));
		assertTrue(second.list().isEmpty());
		second.save(A,null);
		assertEquals(Map.of(A,LABEL),first.list());
		assertEquals(Map.of(A,Strings.EMPTY),second.list());
		assertThrows(UnsupportedOperationException.class,() -> second.merge(first.value()));
	}

	@Test
	void malformedStorageIsNotOverwritten() {
		for (ACell invalid:new ACell[] {CVMBool.TRUE,Maps.of(A,LABEL)}) {
			var slot=Cursors.root(invalid);
			var peers=P2PBookmarks.bind(slot);
			assertThrows(IllegalStateException.class,peers::list);
			assertThrows(IllegalStateException.class,() -> peers.save(A,LABEL));
			assertThrows(IllegalStateException.class,() -> peers.forget(A));
			assertSame(invalid,slot.get());
		}
	}

	@Test
	void offlineAfterEtchRestart() throws Exception {
		File file;
		try (var store=EtchStore.createTemp("bookmarks")) {
			file=store.getFile();
			var slot=Cursors.<ACell>root(null);
			var peers=P2PBookmarks.bind(slot);
			peers.save(A,LABEL);
			peers.save(B,null);
			store.setRootData(slot.get());
		}
		try (var store=EtchStore.create(file)) {
			var peers=P2PBookmarks.bind(Cursors.root(store.getRootData()));
			assertEquals(Map.of(A,LABEL,B,Strings.EMPTY),peers.list());
			assertTrue(peers.forget(A));
			assertEquals(Map.of(B,Strings.EMPTY),peers.list());
		}
	}
}
