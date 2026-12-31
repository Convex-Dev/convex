package convex.gui.node;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Keyword;
import convex.core.data.SignedData;
import convex.core.store.Persister;
import convex.core.util.ThreadUtils;
import convex.dlfs.DLFSRegion;
import convex.lattice.LatticeHost;
import convex.lattice.cursor.AForkableCursor;
import convex.p2p.LocalRecord;
import convex.p2p.P2PNode;

/**
 * The user's drives, which Convex Desktop's windows share. The desktop's node keeps them
 * as a private record of its own: it neither publishes them nor lets another node request
 * them.
 *
 * <pre>
 * [:local &lt;node key&gt; :drives]
 * {:timestamp t
 *  :fs        {&lt;owner key&gt; &lt;signed {name drive}&gt;}}
 * </pre>
 *
 * <p>Edits are saved shortly after they are made, and when the node closes.</p>
 */
public final class UserDrives {
	private static final Logger log=LoggerFactory.getLogger(UserDrives.class);

	static final Keyword KEY=Keyword.intern("drives");
	/** How long to gather edits into one save */
	private static final Executor SOON=CompletableFuture.delayedExecutor(1,TimeUnit.SECONDS,
		task -> ThreadUtils.runVirtual("drives-save",task));

	private final P2PNode node;
	private final LatticeHost<?> host;
	private final LocalRecord record;
	/** One cursor for every window, which tells drives that they are the same */
	private final AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor;
	private final Executor saver;
	private final AtomicBoolean saving=new AtomicBoolean();

	/** Opens the drives a node keeps, once. */
	UserDrives(P2PNode node) {
		this(node,SOON);
	}

	/** Opens the drives a node keeps, saving them with an executor that waits first. */
	UserDrives(P2PNode node,Executor saver) {
		this.node=node;
		this.saver=saver;
		this.host=node.getNodeServer().getHost();
		this.record=node.getApplication().addLocal(KEY);
		this.cursor=record.field(Keywords.FS,DLFSRegion.LATTICE.zero());
		record.watch((before,after) -> changed());
	}

	/** Every owner's signed drives, live. */
	public AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor() {
		return cursor;
	}

	/** Writes to the store that holds the drives. */
	public Persister persister() { return host::persist; }

	private void changed() {
		if (saving.compareAndSet(false,true)) saver.execute(this::save);
	}

	private void save() {
		saving.set(false); // first, so that an edit during this save starts another
		if (!node.getNodeServer().isRunning()) return; // it saved the drives as it closed
		try {
			// Persisted before it is signed, so that files need not stay in memory
			record.persist(host::persist);
			record.sync();
			host.sync();
		} catch (Exception e) {
			log.warn("Unable to save drives",e);
		}
	}
}
