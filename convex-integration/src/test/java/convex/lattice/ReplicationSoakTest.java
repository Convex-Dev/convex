package convex.lattice;

import static convex.lattice.SharedApplicationsExample.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.crypto.AKeyPair;
import convex.core.data.Blob;
import convex.core.data.prim.CVMLong;
import convex.etch.EtchStore;
import convex.lattice.SharedApplicationsExample.Node;
import convex.lattice.fs.DLFileSystem;

/**
 * Long random runs of three real nodes over TCP, each on its own Etch store. Alice posts and Bob
 * edits the same files on every node, while nodes publish, pull from each other and restart in
 * random order. At every step a node must hold at least what it is known to have received, and
 * at the end all nodes must hold the same root, with the last edit of each file.
 *
 * <p>Runs with {@code -Dconvex.soak=true}. One thread makes every choice, all from the seed, which
 * {@code -Dconvex.soak.seed} replaces. A clock that ticks on each reading orders all edits.</p>
 */
@EnabledIfSystemProperty(named="convex.soak", matches="true")
class ReplicationSoakTest {
	private static final long SEED=Long.getLong("convex.soak.seed",20261227L);
	private static final int NODES=3;
	private static final int STEPS=Integer.getInteger("convex.soak.operations",500);
	private static final int FILES=12;

	/** The posts and the latest edit of each file a node must have, an edit being its number. */
	private static final class Known {
		final Set<Blob> posts=new TreeSet<>();
		int publication=-1;
		final TreeMap<Integer,Integer> files=new TreeMap<>();

		void learn(Known other) {
			// The latest complete declaration determines membership, including omissions.
			if (other.publication>publication) {
				publication=other.publication;
				posts.clear();
				posts.addAll(other.posts);
			}
			other.files.forEach((file,edit) -> files.merge(file,edit,Math::max));
		}

		Known copy() {
			var copy=new Known();
			copy.learn(this);
			return copy;
		}
	}

	/** A node, its store file, and what it holds in working copies and in its published root. */
	private static final class Member {
		final AKeyPair key;
		File file;
		EtchStore store;
		Node node;
		Known working=new Known();
		Known published=new Known();

		Member(int number) { key=AKeyPair.createSeeded(8100+number); }

		DLFileSystem files() {
			return node.files.drives(BOB.getAccountKey()).getOrCreateDrive("home").fileSystem();
		}
	}

	private final AtomicLong time=new AtomicLong(1000);
	private final Member[] members=new Member[NODES];
	/** The text each edit left, or null if it deleted the file */
	private final TreeMap<Integer,String> edits=new TreeMap<>();
	private final TreeMap<Integer,Integer> editedFile=new TreeMap<>();

	@ParameterizedTest
	@ValueSource(ints= {0,1})
	void nodesConverge(int run) throws Exception {
		long seed=SEED+run;
		var random=new Random(seed);
		int restarts=0,pulls=0;
		try {
			for (int i=0;i<NODES;i++) {
				var member=members[i]=new Member(i);
				member.store=EtchStore.createTemp("replication-soak-"+i);
				member.file=member.store.getFile();
				start(member);
			}
			for (int step=0;step<STEPS;step++) {
				String where="at step "+step+" with seed "+seed;
				int chosen=random.nextInt(NODES);
				var member=members[chosen];
				int choice=random.nextInt(100);
				if (choice<20) {
					member.working.posts.add(member.node.social.feed(ALICE).post("post "+step));
					member.working.publication=step;
				} else if (choice<60) {
					edit(member,random.nextInt(FILES),step,random);
				} else if (choice<70) {
					publish(member);
				} else if (choice<97) {
					// The source publishes first, so what the target must receive is known. It stays in the
					// target's working copies until the target publishes
					var source=members[(chosen+1+random.nextInt(NODES-1))%NODES];
					publish(source);
					member.node.pullFrom(source.node);
					member.working.learn(source.published);
					pulls++;
				} else {
					// Closing saves what the host holds; edits and deliveries not yet published are lost
					stop(member);
					member.store=EtchStore.create(member.file);
					start(member);
					member.working=member.published.copy();
					restarts++;
				}
				check(member,where);
			}
			converge("with seed "+seed);
			System.out.println("Replication soak: "+edits.size()+" file edits, "+pulls+" pulls, "+restarts+" restarts");
		} finally {
			for (var member:members) if (member!=null) stop(member);
		}
	}

	private void start(Member member) throws Exception {
		member.node=Node.open(member.store,member.key,() -> CVMLong.create(time.incrementAndGet()));
	}

	private static void stop(Member member) throws Exception {
		try (var store=member.store; var node=member.node) {
			member.store=null;
			member.node=null;
		}
	}

	private static Path path(DLFileSystem fs,int file) { return fs.getPath("/f"+file); }

	private void edit(Member member,int file,int step,Random random) throws Exception {
		var fs=member.files();
		Path path=path(fs,file);
		if (Files.exists(path)&&random.nextInt(4)==0) {
			Files.delete(path);
			edits.put(step,null);
		} else {
			// Sometimes long enough to span several cells
			String text="edit "+step+" "+"x".repeat(random.nextInt(4)==0?20_000:20);
			Files.writeString(path,text);
			edits.put(step,text);
		}
		editedFile.put(step,file);
		member.working.files.put(file,step);
	}

	private static void publish(Member member) throws Exception {
		member.node.publish();
		member.published=member.working.copy();
	}

	private static String read(Member member,int file) throws Exception {
		Path path=path(member.files(),file);
		return Files.exists(path)?Files.readString(path):null;
	}

	/**
	 * A node holds the edit it is known to have, or a later one: an open connection may also
	 * have delivered something newer.
	 */
	private void check(Member member,String where) throws Exception {
		var feed=member.node.social.feed(ALICE);
		for (Blob post:member.working.posts) assertNotNull(feed.getPost(post),() -> "lost post "+where);
		for (var e:member.working.files.entrySet()) {
			int file=e.getKey();
			String held=read(member,file);
			boolean valid=edits.tailMap(e.getValue(),true).entrySet().stream()
				.anyMatch(edit -> editedFile.get(edit.getKey())==file&&java.util.Objects.equals(edit.getValue(),held));
			assertTrue(valid,() -> "file "+file+" should hold edit "+e.getValue()+" or later but holds "
				+((held==null)?"nothing":held.substring(0,Math.min(20,held.length())))+" "+where);
		}
	}

	/** Exchanges everything both ways round the ring, after which all nodes must agree exactly. */
	private void converge(String where) throws Exception {
		var all=new Known();
		for (var member:members) {
			publish(member);
			all.learn(member.working);
		}
		for (int pass=0;pass<2;pass++) for (int i=0;i<NODES;i++) {
			members[(i+1)%NODES].node.pullFrom(members[i].node);
			members[(i+1)%NODES].node.publish();
		}
		for (var member:members) {
			assertEquals(all.posts.size(),member.node.social.feed(ALICE).count(),"posts "+where);
			for (Blob post:all.posts) assertNotNull(member.node.social.feed(ALICE).getPost(post),"post "+where);
			for (var e:all.files.entrySet()) {
				assertEquals(edits.get(e.getValue()),read(member,e.getKey()),"final file "+e.getKey()+" "+where);
			}
			assertEquals(members[0].node.root().get(convex.core.cvm.Keywords.FS),
				member.node.root().get(convex.core.cvm.Keywords.FS),"files "+where);
			assertEquals(members[0].node.root().get(convex.social.Social.KEY_SOCIAL),
				member.node.root().get(convex.social.Social.KEY_SOCIAL),"feeds "+where);
		}
	}
}
