package convex.p2p;

import java.util.function.Function;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.prim.CVMLong;
import convex.lattice.ALocalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.DefaultCursor;
import convex.lattice.cursor.LazyCursor;

/**
 * One service's private state on a node, kept as its own record at
 * {@code [:local <node key> <service>]}, which the node never shares. The service binds
 * its components to the record's fields. {@link P2PApplication#addLocal} makes one.
 *
 * <p>Edits change a working copy, as for every {@link ALocalComponent}. {@link #sync()}
 * signs the copy into the node's slot with the node's key, and the application does the
 * same for all of its records when it syncs.</p>
 */
public class LocalRecord extends ALocalComponent {

	/** Only the application makes records, so it alone holds the slot's signer. */
	LocalRecord(AForkableCursor<Index<Keyword,ACell>> root,Keyword service,AccountKey owner,
			Function<AHashMap<Keyword,ACell>,SignedData<AHashMap<Keyword,ACell>>> signer,Supplier<CVMLong> clock) {
		super(root,service,owner,signer,clock);
	}

	/**
	 * A field of this record, which its first changed write creates with the record.
	 *
	 * @param key field name, other than {@code :timestamp}, which the record sets itself
	 * @param defaultValue value read while the field is absent
	 */
	public final <T extends ACell> AForkableCursor<T> field(Keyword key,T defaultValue) {
		return LazyCursor.create(DefaultCursor.create(cursor(),Maps.empty()),key,defaultValue);
	}
}
