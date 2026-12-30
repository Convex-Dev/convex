package convex.db.lattice;

import convex.core.data.ACell;
import convex.core.data.AVector;

/**
 * Optional native writes on a table handle. Each call consumes its input once
 * and applies all changes atomically within the handle's current draft.
 * Secondary uniqueness is checked on the result, allowing exchanges.
 */
public interface BulkTable {
	/** Insert new rows only. A repeated or occupied primary key aborts the batch. */
	long insertAll(Iterable<? extends AVector<ACell>> rows);

	/** Upsert in input order, last row per key wins. Returns the number of distinct keys supplied. */
	long putAll(Iterable<? extends AVector<ACell>> rows);

	/** Delete existing keys once each, returning the number of rows removed. */
	long deleteAll(Iterable<? extends ACell> keys);
}
