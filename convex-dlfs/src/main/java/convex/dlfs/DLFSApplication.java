package convex.dlfs;

import java.util.function.Function;
import java.util.function.BiPredicate;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AccountKey;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.SignedData;
import convex.core.data.prim.CVMLong;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.fs.DLFSLattice;
import convex.lattice.LatticeHost;
import convex.lattice.Regions;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.fs.DLFSLocation;

/**
 * Root application serving a multi-owner DLFS region, normally at {@code :fs}.
 *
 * <p>The registered region defines delivery and publication policy; no separate
 * root lattice is required. The region is a live view of the supplied cursor. To
 * stage edits, register a {@link #fork() fork} of the application: deliveries reach
 * its working copy, and its {@link #sync()} publishes. Another application that uses
 * the same files views the region rather than merging it.</p>
 *
 * <p>Authoring is explicit, normally {@code new DLFSApplication(host, keyPair::signData)}.
 * Without a signer the application is a relay. Host and application contexts do
 * not confer signing authority or replace the region's clock and owner rule.</p>
 *
 * <p>The host's store is the persister drives use for incremental blob checkpoints.
 * The application owns neither the host nor the store lifecycle. Host sync
 * persists and announces the root; host flush makes it durable.</p>
 */
public class DLFSApplication extends Regions {

	private final Persister persister;
	private final DLFSRegion dlfs;
	/** Builds this application over other storage */
	private final Function<AForkableCursor<Index<Keyword,ACell>>,DLFSApplication> rebuild;

	/** Creates a live DLFS relay at {@code :fs}, or an explicit path, without signing authority. */
	public DLFSApplication(LatticeHost<Index<Keyword,ACell>> host,Keyword... path) {
		this(host,null,Utils::getCurrentTimestampCell,DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW,path);
	}

	/** Creates a direct-key application with one explicit candidate signer. */
	public DLFSApplication(LatticeHost<Index<Keyword,ACell>> host,
			Function<AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer,
			Keyword... path) {
		this(host,signer,Utils::getCurrentTimestampCell,DLFSLattice.DEFAULT_MAX_FUTURE_TIMESTAMP_SKEW,path);
	}

	/** Creates an application with explicit authoring and timestamp admission policy. */
	public DLFSApplication(LatticeHost<Index<Keyword,ACell>> host,
			Function<AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer,
			Supplier<CVMLong> clock,long maxFutureSkew,Keyword... path) {
		this(host.cursor(),host.store(),signer,clock,maxFutureSkew,path);
	}

	/**
	 * Creates a live application at an arbitrary path with explicit owner authority.
	 * Verification uses local authority data; the signer may return null for owners
	 * it cannot author. Neither node identity nor HTTP authentication supplies these policies.
	 */
	public DLFSApplication(LatticeHost<Index<Keyword,ACell>> host,
			BiPredicate<ACell,AccountKey> verifier,
			BiFunction<ACell,AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer,
			Supplier<CVMLong> clock,long maxFutureSkew,Keyword... path) {
		this(host.cursor(),host.store(),verifier,signer,clock,maxFutureSkew,path);
	}

	/**
	 * Binds a live view to a root cursor, including a transaction draft.
	 * Region construction uses the standard container policy: missing indexes are
	 * created only by a changed write, and this application's {@link #createContainer()}
	 * controls creation of an absent root.
	 */
	public DLFSApplication(AForkableCursor<Index<Keyword,ACell>> cursor,Persister persister,
			Function<AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer,
			Supplier<CVMLong> clock,long maxFutureSkew,Keyword... path) {
		this(cursor,persister,DLFSRegion.KEY_OWNER,signer==null?null:(owner,value) -> signer.apply(value),
			clock,maxFutureSkew,path);
	}

	/** Binds custom owner authority to an explicit working cursor, including a transaction draft. */
	public DLFSApplication(AForkableCursor<Index<Keyword,ACell>> cursor,Persister persister,
			BiPredicate<ACell,AccountKey> verifier,
			BiFunction<ACell,AHashMap<AString,AVector<ACell>>,SignedData<AHashMap<AString,AVector<ACell>>>> signer,
			Supplier<CVMLong> clock,long maxFutureSkew,Keyword... path) {
		super(cursor);
		this.persister=persister;
		Keyword[] keys=path.length==0?new Keyword[]{Keywords.FS}:path.clone();
		Regions parent=this;
		for (int i=0;i<keys.length-1;i++) {
			parent=parent.<Index<Keyword,ACell>,Regions>create(keys[i],Regions::new);
		}
		dlfs=parent.create(keys[keys.length-1],
			(AForkableCursor<AHashMap<ACell,SignedData<AHashMap<AString,AVector<ACell>>>>> destination) ->
				new DLFSRegion(destination,persister,DLFSLocation.at(cursor,keys),verifier,
					signer,clock,maxFutureSkew));
		rebuild=draft -> new DLFSApplication(draft,persister,verifier,signer,clock,maxFutureSkew,keys);
	}

	/** Rebuilds this application and its region over the supplied storage. */
	@Override
	public DLFSApplication rebind(AForkableCursor<Index<Keyword,ACell>> cursor) {
		return rebuild.apply(cursor);
	}

	/** Capture the application root once for a consistent view across owners and drives. */
	@Override public DLFSApplication snapshot() { return rebind(storage.snapshot()); }

	@Override
	public DLFSApplication fork() {
		return (DLFSApplication)super.fork();
	}

	/** Returns the persister for new components' blob checkpoints. */
	protected Persister persister() {
		return persister;
	}

	/** Returns the exact registered region, for both domain edits and incoming merges. */
	public final DLFSRegion dlfs() {
		return dlfs;
	}

	/** Returns one owner's named drives in this application's working region. */
	public DLFSDrives drives(ACell owner) {
		return dlfs.drives(owner);
	}
}
