package convex.db.lattice;

import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;

/**
 * A changed catalogue entry, with its fixed visible views. Either side may
 * be absent. Inspecting the change does not require enumerating any rows.
 * An index-only change can have no logical row differences.
 */
public record TableChange(String name, TableView before, TableView after) {
	public enum Kind { CREATE, DROP, MODIFY, REPLACE }

	public TableChange {
		Objects.requireNonNull(name);
		if (before == null && after == null) throw new IllegalArgumentException("Missing both views");
	}

	/** Only equal bindings with declared keys support matching rows across snapshots. */
	public Kind kind() {
		if (before == null) return Kind.CREATE;
		if (after == null) return Kind.DROP;
		var binding = before.getBinding();
		return binding.equals(after.getBinding()) && !binding.primaryKey().isEmpty() ? Kind.MODIFY : Kind.REPLACE;
	}

	/**
	 * Visit changed visible rows once per logical key, with null for absence.
	 * Replacements emit all removals then all additions, preserving duplicates.
	 * Order within a group is unspecified. Exceptions propagate without retry.
	 */
	public void visitRows(BiConsumer<AVector<ACell>, AVector<ACell>> visitor) {
		Objects.requireNonNull(visitor);
		if (kind() != Kind.MODIFY) {
			if (before != null) before.forEachRow(row -> visitor.accept(row, null));
			if (after != null) after.forEachRow(row -> visitor.accept(null, row));
			return;
		}
		if (before.tryVisitDifferences(after, visitor)) return;

		// A scan-only provider needs no special index, ordering or physical row ID.
		var columns = before.getBinding().primaryKey();
		var old = new HashMap<ACell, AVector<ACell>>();
		before.forEachRow(row -> old.put(key(row, columns), row));
		after.forEachRow(row -> {
			var previous = old.remove(key(row, columns));
			if (!row.equals(previous)) visitor.accept(previous, row);
		});
		old.values().forEach(row -> visitor.accept(row, null));
	}

	private static ACell key(AVector<ACell> row, List<Integer> columns) {
		if (columns.size() == 1) return row.get(columns.getFirst());
		var values = new ACell[columns.size()];
		for (int i = 0; i < values.length; i++) values[i] = row.get(columns.get(i));
		return Vectors.create(values);
	}
}
