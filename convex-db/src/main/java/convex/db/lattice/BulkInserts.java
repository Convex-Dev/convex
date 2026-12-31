package convex.db.lattice;

import java.util.ArrayList;
import java.util.Iterator;

import convex.core.data.ACell;
import convex.core.data.AVector;

/** Consume a one-shot input on an unpublished draft, outside any retry loop. */
final class BulkInserts {
	private BulkInserts() {}

	static long drain(BulkTable draft, Iterator<? extends AVector<ACell>> rows, int batchSize) {
		if (batchSize <= 0) throw new IllegalArgumentException("Expected a positive batch size");
		var batch = new ArrayList<AVector<ACell>>();
		long count = 0;
		while (rows.hasNext()) {
			batch.add(rows.next());
			if (batch.size() == batchSize) {
				count = Math.addExact(count, draft.insertAll(batch));
				batch.clear();
			}
		}
		return batch.isEmpty() ? count : Math.addExact(count, draft.insertAll(batch));
	}
}
