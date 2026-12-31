package convex.gui.social;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.Component;
import java.awt.Container;
import java.awt.EventQueue;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import javax.swing.DefaultListModel;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JTextArea;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.wallet.HotWalletEntry;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.store.MemoryStore;
import convex.gui.identity.Identity.Status;
import convex.gui.identity.IdentityChip.Form;
import convex.gui.identity.Names;
import convex.gui.keys.KeyRing;
import convex.gui.node.TestNodes;
import convex.gui.utils.Toolkit;
import convex.node.NodeConfig;
import convex.p2p.P2PLattice;
import convex.p2p.P2PNode;

/** The views render lattice rows, built on the EDT without a window. */
class SocialViewsTest {
	@RegisterExtension final TestNodes nodes=new TestNodes();
	private final AKeyPair alice=AKeyPair.createSeeded(7820);
	private final AString aliceDID=DID.forKey(alice.getAccountKey());

	private static <T> T edt(Callable<T> work) throws Exception {
		var task=new FutureTask<>(work);
		EventQueue.invokeLater(task);
		return task.get();
	}

	private SocialSession session() throws Exception {
		var node=nodes.node();
		return new SocialSession(node,TestNodes.addressBook(node));
	}

	/** All text shown in a component, in layout order. */
	private static String text(Component c) {
		List<String> found=new ArrayList<>();
		collect(c,found);
		return String.join("\n",found);
	}

	private static void collect(Component c,List<String> found) {
		if (!c.isVisible()) return;
		if (c instanceof JLabel label && label.getText()!=null && !label.getText().isEmpty()) found.add(label.getText());
		if (c instanceof JTextArea area) found.add(area.getText());
		if (c instanceof Container container) for (Component child:container.getComponents()) collect(child,found);
	}

	@Test void viewsShowWhatTheSessionHolds() throws Exception {
		Toolkit.init();
		try (var session=session()) {
			session.signIn(DID.forKey(alice.getAccountKey()),alice);
			session.setName("Alice");
			var room=session.createRoom("Gardening");
			session.postInRoom(room,"Which roses?",null);
			session.postInRoom(room,"Climbing ones",session.posts(room).get(0)); // its only post so far
			session.postToFeed("New greenhouse",null);
			var bob=DID.forKey(AKeyPair.createSeeded(7821).getAccountKey());
			session.follow(bob,true);

			String rooms=edt(() -> {
				var panel=new RoomsPanel(session);
				panel.rooms.select(room);
				panel.rooms.render(session.rooms());
				assertEquals(0,panel.rooms.list.getSelectedIndex());
				// A new post changes the row, and the room stays selected
				session.postInRoom(room,"Yes",null);
				panel.rooms.render(session.rooms());
				assertEquals(0,panel.rooms.list.getSelectedIndex());
				panel.rooms.close();
				return panel.rooms.model.get(0).get(SocialSession.COUNT).toString();
			});
			assertEquals("3",rooms);

			String conversation=edt(() -> {
				var panel=new ConversationPanel(session,() -> session.posts(room),(text,parent) -> {});
				panel.render(session.posts(room));
				assertEquals(3,panel.posts.size());
				panel.close();
				return text(panel);
			});
			assertTrue(conversation.contains("Which roses?") && conversation.contains("Alice"));
			assertTrue(conversation.contains("↪\nAlice\n"+Names.shortIdentifier(aliceDID)+"\nWhich roses?"),"A reply quotes the post it answers");

			String people=edt(() -> {
				var panel=new PeoplePanel(session);
				panel.render(session.people());
				panel.close();
				return text(panel);
			});
			assertTrue(people.contains(Names.shortIdentifier(bob)));

			String network=edt(() -> {
				var panel=new NetworkPanel(session);
				panel.render(session.node().routes().value());
				panel.close();
				return text(panel);
			});
			assertTrue(network.contains(session.node().getNodeKey().toChecksumHex()) && network.contains("To no one yet"));

			// The picker alone shows who is signed in, with the name they claim
			assertEquals(Strings.create("Alice"),session.claimedNames().name(aliceDID));
			assertNull(session.claimedNames().name(bob));
			edt(() -> {
				var panel=new IdentityPanel(session);
				panel.render(session.me());
				assertEquals(aliceDID,panel.picker.getSelected());
				assertFalse(text(panel).contains("Not signed in"));
				panel.render(null);
				assertNull(panel.picker.getSelected());
				assertTrue(text(panel).contains("Not signed in"));
				panel.close();
				return null;
			});
		}
	}

	@Test void leavingTheSelectedRoomSelectsAnother() throws Exception {
		try (var session=session()) {
			session.signIn(DID.forKey(alice.getAccountKey()),alice);
			var first=session.createRoom("Gardening");
			var second=session.createRoom("Cooking");
			edt(() -> {
				var panel=new RoomsPanel(session);
				var list=panel.rooms.list;
				panel.rooms.render(session.rooms());
				assertEquals(0,list.getSelectedIndex());
				var chosen=session.rooms().get(0).get(SocialSession.ID);
				session.leaveRoom((Blob)chosen);
				panel.rooms.render(session.rooms());
				assertEquals(chosen.equals(first)?second:first,list.getSelectedValue().get(SocialSession.ID));
				session.leaveRoom(chosen.equals(first)?second:first);
				panel.rooms.render(session.rooms());
				assertTrue(list.isSelectionEmpty());
				panel.rooms.close();
				return null;
			});
		}
	}

	@Test void windowsShareANodeThatOutlivesThem() throws Exception {
		var node=nodes.node();
		var addressBook=TestNodes.addressBook(node);
		var first=edt(() -> new SocialBrowser(node,addressBook));
		var second=edt(() -> new SocialBrowser(node,addressBook));
		first.close();
		second.close();
		assertTrue(node.isRunning());
	}

	@Test void updatesKeepRowsThatDidNotChange() throws Exception {
		edt(() -> {
			var model=new DefaultListModel<CVMLong>();
			for (long[] rows:new long[][] {{1,2,3},{2,3,4},{2,3,4},{2,9,4},{5},{},{7,8}}) {
				AVector<CVMLong> wanted=Vectors.empty();
				for (long row:rows) wanted=wanted.conj(CVMLong.create(row));
				SocialWidgets.update(model,wanted);
				assertEquals(wanted,Vectors.of(model.toArray()));
			}
			return null;
		});
	}

	/** A name someone claims comes with who they are, and gives way to the user's own name for them. */
	@Test void namesNeverHideWhoSomeoneIs() throws Exception {
		try (var session=session()) {
			session.signIn(DID.forKey(alice.getAccountKey()),alice);
			session.setName("Bob\u202E\nadmin\u0000");
			edt(() -> {
				var chip=SocialWidgets.chip(Form.COMPACT,session,aliceDID,session.me());
				assertEquals("Bob admin",chip.getNameText());
				assertTrue(chip.isNameClaimed());
				assertEquals(Names.shortIdentifier(aliceDID),chip.getIdentifierText());

				session.addressBook().setName(aliceDID,"Mallory");
				chip=SocialWidgets.chip(Form.COMPACT,session,aliceDID,session.me());
				assertEquals("Mallory",chip.getNameText());
				assertFalse(chip.isNameClaimed());
				return null;
			});
		}
	}

	/** The user's identities are theirs to sign in as, whether or not a key names them. */
	@Test void choosingAnIdentitySignsInAsIt() throws Exception {
		var agent=aliceDID.append(":g:scout");
		var entry=HotWalletEntry.create(alice,"test");
		KeyRing.get().add(entry);
		try (var session=session()) {
			session.addressBook().setName(agent,"Scout");
			var panel=edt(() -> new IdentityPanel(session));
			var signedIn=new CompletableFuture<Void>();
			Runnable stop=edt(() -> session.changes().subscribe(() -> {
				if (session.me()!=null) signedIn.complete(null);
			}));
			edt(() -> {
				@SuppressWarnings("unchecked")
				var combo=(JComboBox<Object>)panel.picker.getComponent(0);
				combo.getModel().setSelectedItem(Vectors.of(agent,Strings.create("Scout")));
				return null;
			});
			signedIn.get(10,TimeUnit.SECONDS);
			assertEquals(agent,session.me().get(SocialSession.ID));
			edt(() -> {
				stop.run();
				panel.render(session.me());
				assertEquals(agent,panel.picker.getSelected());
				return null;
			});
			panel.close();
		} finally {
			KeyRing.get().remove(entry);
		}
	}

	/** What the user can do as someone is what the session's node would accept, not what another might. */
	@Test void statusIsWhatTheNodeWouldAccept() throws Exception {
		var agent=aliceDID.append(":g:scout");
		var entry=HotWalletEntry.create(alice,"test");
		KeyRing.get().add(entry);
		try (var store=new MemoryStore();
				var strict=P2PNode.create(store,NodeConfig.localNetwork(),AKeyPair.generate(),P2PLattice.NODE_ROOT,DIDKeyAuthorizer.STRICT);
				var usual=session()) {
			var session=new SocialSession(strict,TestNodes.addressBook(strict));
			edt(() -> {
				AHashMap<Keyword,ACell> unnamed=Maps.empty();
				assertEquals(Status.CAN_SIGN,SocialWidgets.chip(Form.FULL,usual,agent,unnamed).getStatus());
				assertEquals(Status.WATCH_ONLY,SocialWidgets.chip(Form.FULL,session,agent,unnamed).getStatus());
				assertEquals(Status.CAN_SIGN,SocialWidgets.chip(Form.FULL,session,aliceDID,unnamed).getStatus());
				return null;
			});
		} finally {
			KeyRing.get().remove(entry);
		}
	}
}
