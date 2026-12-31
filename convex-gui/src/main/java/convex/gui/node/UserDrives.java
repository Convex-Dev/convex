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
import convex.lattice.cursor.LazyCursor;
import convex.p2p.LocalRecord;
import convex.p2p.P2PNode;

/**
 * The user's drives, which Convex Desktop's windows share. The desktop's node keeps them
 * in up to two places, each holding every owner's signed drives: a local record, which it
 * does not publish, and its {@code :fs} region, if it holds one.
 *
 * <pre>
 * [:local &lt;node key&gt; :drives :fs]  {&lt;owner key&gt; &lt;signed {name drive}&gt;}
 * [:fs]                            {&lt;owner key&gt; &lt;signed {name drive}&gt;}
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

	/**
	 * One place the node keeps drives.
	 *
	 * @param description where it is, in words for the user
	 * @param cursor every owner's signed drives, live: always the same cursor, which tells
	 *        windows that their drives are the same
	 * @param persister writes to the store that holds the drives
	 */
	public record Place(String description,
			AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor,
			Persister persister) {}

	private final P2PNode node;
	private final LatticeHost<?> host;
	private final LocalRecord record;
	private final Place local;
	/** Null if the node does not hold the region */
	private final Place region;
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
		this.local=place("Your P2P node, local drives",record.field(Keywords.FS,DLFSRegion.LATTICE.zero()));
		boolean held=node.getApplication().getLattice().path(Keywords.FS)!=null;
		this.region=held?place("Your P2P node, :fs region",
			LazyCursor.create(node.getCursor(),Keywords.FS,DLFSRegion.LATTICE.zero())):null;
	}

	private Place place(String description,
			AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> cursor) {
		cursor.watch((before,after) -> changed());
		return new Place(description,cursor,host::persist);
	}

	/** The drives in the node's local record. */
	public Place local() { return local; }

	/** The drives in the node's {@code :fs} region, or null if it does not hold one. */
	public Place region() { return region; }

	private void changed() {
		if (saving.compareAndSet(false,true)) saver.execute(this::save);
	}

	private void save() {
		saving.set(false); // first, so that an edit during this save starts another
		if (!node.getNodeServer().isRunning()) return; // it saved the drives as it closed
		try {
			// Persisted before it is signed, so that files need not stay in memory. The region
			// is in the host's root, which the host sync saves.
			record.persist(host::persist);
			record.sync();
			host.sync();
		} catch (Exception e) {
			log.warn("Unable to save drives",e);
		}
	}
}
