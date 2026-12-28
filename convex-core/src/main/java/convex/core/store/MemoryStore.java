package convex.core.store;

import java.io.IOException;
import java.util.HashSet;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import convex.core.cvm.CVMEncoder;
import convex.core.data.ACell;
import convex.core.data.AEncoder;
import convex.core.data.Blob;
import convex.core.data.Cells;
import convex.core.data.Format;
import convex.core.data.Hash;
import convex.core.data.Ref;
import convex.core.data.RefDirect;
import convex.core.exceptions.BadFormatException;
import convex.core.exceptions.MissingDataException;

/**
 * Class implementing direct in-memory caching and storage of hashed node data. 
 * 
 * Does not release storage unless closed or entire store is GC'd: mainly useful for testing
 * 
 * Persists refs as direct refs, i.e. retains fully in memory
 */
public class MemoryStore extends AStore {
	public static final MemoryStore DEFAULT = new MemoryStore();

	/**
	 * Encoder whose branch references resolve against this store.
	 */
	protected final CVMEncoder encoder=new CVMEncoder(this);

	/**
	 * Storage of persisted Refs for each hash value. Peers' threads read and write
	 * it concurrently.
	 */
	private final ConcurrentHashMap<Hash, Ref<ACell>> hashRefs = new ConcurrentHashMap<>();

	// Publish only after the entire tree is available to readers in hashRefs.
	private volatile Hash rootHash;

	@Override
	@SuppressWarnings("unchecked")
	public <T extends ACell> Ref<T> refForHash(Hash hash) {
		Ref<T> ref = (Ref<T>) hashRefs.get(hash);
		if (ref!=null) return ref;
		if (hash==Hash.NULL_HASH) return (Ref<T>) RefDirect.NULL_VALUE;
		return null;
	}
	
	@Override
	public <T extends ACell> Ref<T> storeRef(Ref<T> r2, int status, Consumer<Ref<ACell>> noveltyHandler) {
		return persistRef(r2,noveltyHandler,status,false); 
	}

	@Override
	public <T extends ACell> Ref<T> storeTopRef(Ref<T> ref, int status,Consumer<Ref<ACell>> noveltyHandler) {
		return persistRef(ref,noveltyHandler,status,true); 
	}
	
	@Override
	@SuppressWarnings("unchecked")
	public final <T extends ACell> T decode(Blob encoding) throws BadFormatException {
		Hash hash=(encoding.count()<=Format.MAX_EMBEDDED_LENGTH)
			?encoding.cachedContentHash():encoding.getContentHash();
		Ref<?> cached=(hash==null)?null:hashRefs.get(hash);
		if (cached!=null) return (T) CVMEncoder.specialise(cached.getValue());

		// Branches are bound to this store by the encoder.
		ACell decoded = encoder.decode(encoding);
		return (T)decoded;
	}
	

	@Override
	public AEncoder<ACell> getEncoder() {
		return encoder;
	}
	
	public <T extends ACell> Ref<T> persistRef(Ref<T> ref, Consumer<Ref<ACell>> noveltyHandler, int requiredStatus, boolean topLevel) {
		return persistRef(ref,noveltyHandler,requiredStatus,topLevel,false,0);
	}

	/**
	 * @param checked True if the cell is inside a tree already recorded as persisted
	 *        in this store, so its structure has been checked
	 */
	@SuppressWarnings("unchecked")
	private <T extends ACell> Ref<T> persistRef(Ref<T> ref, Consumer<Ref<ACell>> noveltyHandler, int requiredStatus, boolean topLevel, boolean checked, int depth) {
		// Convert to direct Ref if possible
		try {
			ref = ref.toDirect();
		} catch (MissingDataException e) {
			// Data not yet available (e.g. during remote acquisition), return unchanged
			return ref;
		}

		final T o=ref.getValue();
		if (o==null) return (Ref<T>) RefDirect.NULL_VALUE;

		ACell cell = (ACell) o;
		boolean embedded=cell.isEmbedded();

		Hash hash=null;
		if (!embedded) {
			// check store for existing ref first. Return this is we have it
			hash = ref.getHash();
			Ref<T> existing = refForHash(hash);
			if ((existing != null)) {
				if (existing.getStatus()>=requiredStatus) return existing;
				ref=existing;
				if (existing.getStatus()>=Ref.PERSISTED) checked=true;
			}
		}

		// Recursively persist children, tracking if all were fully resolved
		final int[] minChildStatus = {requiredStatus};
		final boolean childrenChecked=checked;
		cell  = cell.updateRefs(r -> {
			Ref<ACell> result = persistChild(r,noveltyHandler,requiredStatus,childrenChecked,depth+1);
			if (result.getStatus()<requiredStatus) {
				minChildStatus[0]=Math.min(minChildStatus[0], result.getStatus());
			}
			return result;
		});

		ref=ref.withValue((T)cell);

		// Only claim full status if all children achieved it;
		// otherwise cap at STORED (this cell is stored but descendants may be incomplete)
		int achievedStatus = (minChildStatus[0]>=requiredStatus) ? requiredStatus : Math.max(Ref.STORED, minChildStatus[0]);
		// Children are now persisted: check this cell against them before it is
		// recorded as persisted for the first time
		if (!checked && (achievedStatus>=Ref.PERSISTED) && (cell.getRefCount()>0)) Cells.checkStructure(cell);
		if (topLevel||!embedded) {
			// Persist at top level
			final Hash fHash = (hash!=null)?hash:ref.getHash();

			// Only what this write achieved: a status carried in on the ref is another store's
			ref=ref.withStatus(achievedStatus);
			// Another write of this value may have recorded it since the check above
			ref=(Ref<T>) hashRefs.merge(fHash, (Ref<ACell>) ref, MemoryStore::higher);
		} else {
			ref=ref.withMinimumStatus(achievedStatus);
		}
		// A rebuilt cell starts with no Ref: updateRefs carries only facts about the value,
		// and leaves the Ref to the store that knows the status. Hand it over, as EtchStore
		// does, so the cell's hash and status are known without another walk.
		cell.attachRef(ref);
		// Outside the merge: a handler may write to this store
		if ((topLevel||!embedded) && (noveltyHandler != null)) noveltyHandler.accept((Ref<ACell>) ref);
		return ref;
	}

	/**
	 * Merges a write into the entry held for its hash, so that the entry's status
	 * never falls.
	 *
	 * @param held Ref the store holds for the hash
	 * @param written Ref the write achieved for the same value
	 * @return Ref carrying the flags of both
	 */
	private static Ref<ACell> higher(Ref<ACell> held, Ref<ACell> written) {
		int flags=Ref.mergeFlags(held.getFlags(), written.getFlags());
		return (held.getFlags()==flags) ? held : written.withFlags(flags);
	}

	/**
	 * Persists a child Ref at the given nesting depth, persisting what lies beneath it
	 * bottom up first if that depth is too deep to recurse further.
	 */
	@SuppressWarnings("unchecked")
	private Ref<ACell> persistChild(Ref<ACell> ref, Consumer<Ref<ACell>> noveltyHandler, int requiredStatus, boolean checked, int depth) {
		if (depth>=MAX_PERSIST_DEPTH) {
			ACell cell;
			try {
				cell=ref.getValue();
			} catch (MissingDataException e) {
				cell=null; // persistRef handles missing data
			}
			if (cell!=null) {
				// Everything beneath a checked cell lies in the same persisted tree
				persistBeneath(cell,r->isPersisted(r,requiredStatus),r->persistRef(r,noveltyHandler,requiredStatus,false,checked,0));
			}
			depth=0;
		}
		return persistRef(ref,noveltyHandler,requiredStatus,false,checked,depth);
	}

	/**
	 * Tests whether this store holds a branch Ref at the given status or above, as
	 * persistRef checks before recursing.
	 */
	private boolean isPersisted(Ref<ACell> ref, int requiredStatus) {
		// The Ref's own status may come from another store, so look in this one
		if (ref.isEmbedded()) return false;
		Ref<ACell> existing=refForHash(ref.getHash());
		return (existing!=null)&&(existing.getStatus()>=requiredStatus);
	}

	@Override
	public Hash getRootHash() throws IOException {
		return rootHash;
	}

	/**
	 * Persists the tree before replacing the root. Previously stored entries
	 * remain in memory until the store is closed.
	 * @throws MissingDataException if the tree is incomplete
	 */
	@Override
	public <T extends ACell> Ref<T> setRootData(T data) {
		Ref<T> ref=storeTopRef(Ref.get(data),Ref.PERSISTED,null);
		// Partial writes are useful during acquisition but cannot become roots.
		if (!ref.isPersisted()) {
			HashSet<Hash> missing=new HashSet<>();
			ref.findMissing(missing,1);
			throw new MissingDataException(this,missing.isEmpty()?ref.getHash():missing.iterator().next());
		}
		rootHash=ref.getHash();
		return ref;
	}

	@Override
	public void flush() {
		// Volatile store: there is no physical durability barrier.
	}

	@Override
	public void close() {
		rootHash=null;
		hashRefs.clear();
	}

	@Override
	public <T extends ACell> Ref<T> checkCache(Hash h) {
		return refForHash(h);
	}

	@Override
	public String shortName() {
		return "Memory Store "+Objects.toIdentityString(this);
	}

}
