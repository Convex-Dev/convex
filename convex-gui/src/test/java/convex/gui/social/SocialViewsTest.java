package convex.gui.social;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.Component;
import java.awt.Container;
import java.awt.EventQueue;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

import javax.swing.DefaultListModel;
import javax.swing.JLabel;
import javax.swing.JTextArea;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.gui.node.TestNodes;
import convex.gui.utils.Toolkit;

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

	/** All text shown in a component, in layout order. */
	private static String text(Component c) {
		List<String> found=new ArrayList<>();
		collect(c,found);
		return String.join("\n",found);
	}

	private static void collect(Component c,List<String> found) {
		if (c instanceof JLabel label && label.getText()!=null) found.add(label.getText());
		if (c instanceof JTextArea area) found.add(area.getText());
		if (c instanceof Container container) for (Component child:container.getComponents()) collect(child,found);
	}

	@Test void viewsShowWhatTheSessionHolds() throws Exception {
		Toolkit.init();
		try (var session=new SocialSession(nodes.node())) {
			session.signIn(alice);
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
			assertTrue(conversation.contains("↪ Alice"),"A reply quotes the post it answers");

			String people=edt(() -> {
				var panel=new PeoplePanel(session);
				panel.render(session.people());
				panel.close();
				return text(panel);
			});
			assertTrue(people.contains(SocialWidgets.shortDID(bob)));

			String network=edt(() -> {
				var panel=new NetworkPanel(session);
				panel.render(session.node().routes().value());
				panel.close();
				return text(panel);
			});
			assertTrue(network.contains(session.node().getNodeKey().toChecksumHex()) && network.contains("To no one yet"));

			String identity=edt(() -> {
				var panel=new IdentityPanel(session);
				panel.render(session.me());
				String signedIn=text(panel);
				panel.render(null);
				panel.close();
				assertTrue(text(panel).contains("Not signed in"));
				return signedIn;
			});
			assertTrue(identity.contains("Alice"));
		}
	}

	@Test void leavingTheSelectedRoomSelectsAnother() throws Exception {
		try (var session=new SocialSession(nodes.node())) {
			session.signIn(alice);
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
		var first=edt(() -> new SocialBrowser(node));
		var second=edt(() -> new SocialBrowser(node));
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

	@Test void namesNeverHideWhoSomeoneIs() {
		String did=aliceDID.toString(), tail=did.substring(did.length()-8);
		ACell disguised=Strings.create("Bob\u202E\nadmin\u0000");
		assertEquals("Bob admin  …"+tail,SocialWidgets.person(disguised,aliceDID));
		assertEquals("…"+tail,SocialWidgets.person(Strings.create("\u200B\t"),aliceDID));
		assertEquals("…"+tail,SocialWidgets.person(null,aliceDID));
		assertEquals("…"+tail+":g:scout",SocialWidgets.person(null,aliceDID.append(":g:scout")));
		assertEquals("did:convex:13",SocialWidgets.shortDID(Strings.create("did:convex:13")));
	}
}
