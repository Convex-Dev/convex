package convex.lattice;

import static convex.lattice.SharedApplicationsExample.ALICE;
import static convex.lattice.SharedApplicationsExample.BOB;
import static convex.lattice.SharedApplicationsExample.nodeInfo;
import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.file.Files;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.Blob;
import convex.core.data.SignedData;
import convex.core.lang.RT;
import convex.etch.EtchStore;
import convex.lattice.SharedApplicationsExample.Node;
import convex.p2p.P2PLattice;
import convex.social.Social;

/** What an embedder can rely on; {@link SharedApplicationsExample} assembles the nodes. */
public class SharedApplicationsTest {
	private static final AKeyPair SOURCE_NODE=AKeyPair.createSeeded(7304);
	private static final AKeyPair TARGET_NODE=AKeyPair.createSeeded(7305);
	private static final String TEXT="A lattice-backed file.\n".repeat(500); // Large enough to replicate as a separate blob.

	@Test void alicesPostAndBobsFileReachTheOtherNode() throws Exception {
		try (var sourceStore=EtchStore.createTemp("shared-apps-source");
				var targetStore=EtchStore.createTemp("shared-apps-target");
				var source=Node.open(sourceStore,SOURCE_NODE,100);
				var target=Node.open(targetStore,TARGET_NODE,200)) {
			Blob post=source.social.feed(ALICE).post("Hello from Social + P2P");
			Files.writeString(source.files.drives(BOB.getAccountKey()).createDrive("home")
				.fileSystem().getPath("/hello.txt"),TEXT);
			source.p2p(ALICE).node().setNodeInfo(nodeInfo("social node",100));
			assertNull(source.root().get(Social.KEY_SOCIAL),"staged edits are not in the host until published");
			source.publish();

			target.pullFrom(source);
			// Each domain application admitted its region; P2P infrastructure remains live.
			assertNull(target.root().get(Keywords.FS),"incoming files remain staged until application sync");
			assertNull(target.root().get(Social.KEY_SOCIAL),"incoming social data follows the same policy");
			assertNotNull(target.social.feed(ALICE).getPost(post));
			assertEquals(TEXT,Files.readString(target.files.drives(BOB.getAccountKey())
				.drive("home").fileSystem().getPath("/hello.txt")));
			assertNotNull(target.p2p(ALICE).node().getNodeInfo());
		}
	}

	@Test void pendingEditsStayPrivateUntilTheirOwnerPublishes() throws Exception {
		try (var sourceStore=EtchStore.createTemp("shared-apps-source");
				var targetStore=EtchStore.createTemp("shared-apps-target");
				var source=Node.open(sourceStore,SOURCE_NODE,100);
				var target=Node.open(targetStore,TARGET_NODE,200)) {
			Blob remotePost=source.social.feed(ALICE).post("Published elsewhere");
			Files.writeString(source.files.drives(BOB.getAccountKey()).createDrive("home")
				.fileSystem().getPath("/hello.txt"),TEXT);
			source.publish();

			// Local edits on the target, not yet published.
			var feed=target.social.feed(ALICE);
			var draft=feed.events().fork();
			Blob localPost=draft.include(convex.social.SignedSocialEvent.post(ALICE,200,"Not published yet").value());
			var localDrive=target.files.drives(BOB.getAccountKey()).createDrive("home");
			Files.writeString(localDrive.fileSystem().getPath("/local.txt"),"A pending local file");

			target.pullFrom(source);
			var published=target.social.publishedFeed(ALICE);
			assertNull(published.getPost(remotePost),"incoming data has not been published");
			assertNull(published.getPost(localPost),"the pending post is not");
			assertNotNull(feed.getPost(remotePost),"incoming data reconciles in the working region");
			draft.sync();
			assertTrue(Files.exists(localDrive.fileSystem().getPath("/hello.txt")),"the working drive reconciles too");

			// Each owner reconciles at its own boundary. Publishing one region leaves the other alone.
			ACell receivedFiles=target.root().get(Keywords.FS);
			target.social.sync();
			assertEquals(2,feed.count(),"the staged feed now holds both posts");
			assertEquals(2,published.count(),"and the host publishes both");
			assertNotNull(published.getPost(localPost));
			assertEquals(receivedFiles,target.root().get(Keywords.FS));
			target.files.sync();
			assertEquals(TEXT,Files.readString(localDrive.fileSystem().getPath("/hello.txt")));
			assertEquals("A pending local file",Files.readString(localDrive.fileSystem().getPath("/local.txt")));

			// The reconciled regions are signed by their owners, not by the host or node.
			SignedData<?> signedSocial=RT.getIn(target.root(),Social.KEY_SOCIAL,DID.forKey(ALICE.getAccountKey()),convex.social.SocialLattice.KEY_FEED);
			SignedData<?> signedFiles=RT.getIn(target.root(),Keywords.FS,BOB.getAccountKey());
			assertTrue(signedSocial.checkSignature());
			assertTrue(signedFiles.checkSignature());
		}
	}

	@Test void applicationsShareP2PLiveAndNeverDisturbEachOthersRegions() throws Exception {
		try (var store=EtchStore.createTemp("shared-apps-single");
				var node=Node.open(store,SOURCE_NODE,100)) {
			node.social.feed(ALICE).post("A post");
			Files.writeString(node.files.drives(BOB.getAccountKey()).createDrive("home")
				.fileSystem().getPath("/hello.txt"),"A file");
			node.p2p(BOB).node().setNodeInfo(nodeInfo("files node",100));
			assertNotNull(node.root().get(P2PLattice.KEY_P2P),"the P2P region is live on the host");
			assertNull(node.root().get(Social.KEY_SOCIAL));
			assertNull(node.root().get(Keywords.FS));

			node.social.sync();
			ACell social=node.root().get(Social.KEY_SOCIAL);
			assertNotNull(social);
			assertNull(node.root().get(Keywords.FS),"publishing the social region publishes nothing else");
			node.files.sync();
			assertEquals(social,node.root().get(Social.KEY_SOCIAL),"publishing files leaves social untouched");
			assertNotNull(node.root().get(Keywords.FS));
			node.social.sync();
			assertNotNull(node.root().get(Keywords.FS),"and vice versa");
		}
	}

	@Test void everythingSurvivesReopeningTheStore() throws Exception {
		File file;
		Blob post;
		try (var store=EtchStore.createTemp("shared-apps-reopen");
				var node=Node.open(store,SOURCE_NODE,100)) {
			file=store.getFile();
			post=node.social.feed(ALICE).post("Durable");
			Files.writeString(node.files.drives(BOB.getAccountKey()).createDrive("home")
				.fileSystem().getPath("/hello.txt"),TEXT);
			node.p2p(ALICE).node().setNodeInfo(nodeInfo("durable node",100));
			node.publish();
			node.flush();
		}
		try (var store=EtchStore.create(file);
				var node=Node.open(store,SOURCE_NODE,300)) {
			assertNotNull(node.social.feed(ALICE).getPost(post));
			assertEquals(TEXT,Files.readString(node.files.drives(BOB.getAccountKey())
				.drive("home").fileSystem().getPath("/hello.txt")));
			assertNotNull(node.p2p(ALICE).node().getNodeInfo());
		}
	}
}
