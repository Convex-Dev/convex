package convex.db.lattice;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Maps;
import convex.core.data.AOrderedTree;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.BTree;
import convex.core.data.MapEntry;
import convex.core.data.VectorComparator;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBool;
import convex.db.lattice.BTreeTable.Column;
import convex.db.lattice.BTreeTable.Index;
import convex.db.lattice.BTreeTable.Order;

/** A compiled index definition. The table owns publication and the source of rows. */
final class SecondaryIndex {
	final Index spec;
	final AString name;
	final VectorComparator order;
	final List<Order> sqlOrder;

	SecondaryIndex(Index spec, AString name, VectorComparator order, List<Order> sqlOrder) {
		this.spec = spec;
		this.name = name;
		this.order = order;
		this.sqlOrder = sqlOrder;
	}

	static AVector<ACell> descriptor(boolean unique, List<Order> columns) {
		ACell[] parts = new ACell[columns.size() + 1];
		parts[0] = CVMBool.create(unique);
		for (int i = 0; i < columns.size(); i++) {
			var column = columns.get(i);
			parts[i + 1] = Vectors.of(column.ordinal(), column.descending());
		}
		return Vectors.create(parts);
	}

	// Each descriptor holds [unique? [column descending?] ...]. Only these
	// reproducible orders may be added at runtime. Custom orders stay in Java.
	static SecondaryIndex compile(AString name, AVector<ACell> spec, TableView.ColumnType[] types, Comparator<ACell> primary) {
		var columns = new ArrayList<Column>();
		var ordering = new ArrayList<Order>();
		for (int i = 1; i < spec.count(); i++) {
			var part = (AVector<?>) spec.get(i);
			int ordinal = Math.toIntExact(((AInteger) part.get(0)).longValue());
			String type = types[Objects.checkIndex(ordinal, types.length)].typeName();
			var order = Comparator.nullsLast(sqlOrder(type));
			boolean descending = CVMBool.TRUE.equals(part.get(1));
			columns.add(new Column(ordinal, descending ? order.reversed() : order));
			ordering.add(new Order(ordinal, descending));
		}
		var index = new Index(name.toString(), CVMBool.TRUE.equals(spec.get(0)), columns);
		return new SecondaryIndex(index, name, index.order(primary), List.copyOf(ordering));
	}

	static Comparator<ACell> sqlOrder(String type) {
		var order = StandardType.orderFor(type);
		if (order == null) throw new UnsupportedOperationException("No stored index order for " + type);
		return order;
	}

	/** Sparse edits preserve untouched subtrees. Remove before adding for unique swaps. */
	private final class Changes {
		AOrderedTree<AVector<ACell>, ACell> result;

		Changes(AOrderedTree<AVector<ACell>, ACell> root) { result = root; }

		AString name() { return name; }

		void apply(ACell oldKey, AVector<ACell> before, ACell newKey, AVector<ACell> after,
				boolean remove, boolean add) {
			if (before != null && after != null && oldKey.equals(newKey) && !spec.changed(before, after)) return;
			if (remove && before != null) result = result.dissoc(spec.key(before, oldKey));
			if (add && after != null) {
				var key = spec.key(after, newKey);
				if (spec.requiresUniqueKey(after)) spec.checkUnique(result, key, after);
				result = result.assoc(key, null);
			}
		}

		void apply(MapEntry<ACell, AVector<ACell>> a, MapEntry<ACell, AVector<ACell>> b, boolean remove, boolean add) {
			apply(a == null ? null : a.getKey(), a == null ? null : a.getValue(),
					b == null ? null : b.getKey(), b == null ? null : b.getValue(), remove, add);
		}
	}

	AOrderedTree<AVector<ACell>, ACell> update(AOrderedTree<ACell, AVector<ACell>> source,
			AOrderedTree<ACell, AVector<ACell>> current, AOrderedTree<AVector<ACell>, ACell> root) {
		var changes = new Changes(root);
		source.visitDifferences(current, (a, b) -> changes.apply(a, b, true, !spec.unique()));
		if (spec.unique()) source.visitDifferences(current, (a, b) -> changes.apply(a, b, false, true));
		return changes.result;
	}

	BTree<AVector<ACell>, ACell> pack(AOrderedTree<ACell, AVector<ACell>> rows) {
		var keys = new ArrayList<AVector<ACell>>(Math.toIntExact(rows.count()));
		rows.forEach((key, row) -> keys.add(spec.key(row, key)));
		return pack(keys, rows::get);
	}

	/** Refresh all non-unique roots from one traversal of the visible row changes.
	 * If the provider cannot diff, build directly from the target alone. */
	static AHashMap<AString, AVector<ACell>> advance(Iterable<SecondaryIndex> indexes,
			AHashMap<AString, AVector<ACell>> roots, TableView.Keyed before, TableView.Keyed target) {
		long count = before.getRowCount();
		long growth = Math.abs(target.getRowCount() - count);
		if (!BTreeTable.dense(growth, count)) {
			var edits = new ArrayList<Changes>();
			for (var index : indexes) {
				edits.add(index.new Changes(BTree.wrap(roots.get(index.name), index.order)));
			}
			var columns = target.getBinding().primaryKey();
			if (before.tryVisitDifferences(target, (a, b) -> {
				var oldKey = a == null ? null : TableChange.key(a, columns);
				var newKey = b == null ? null : TableChange.key(b, columns);
				for (var edit : edits) edit.apply(oldKey, a, newKey, b, true, true);
			})) {
				for (var edit : edits) roots = roots.assoc(edit.name(), edit.result.getData());
				return roots;
			}
		}
		roots = Maps.empty();
		for (var index : indexes) roots = roots.assoc(index.name, index.pack(target).getData());
		return roots;
	}

	BTree<AVector<ACell>, ACell> pack(TableView.Keyed rows) {
		var keys = new ArrayList<AVector<ACell>>();
		var columns = rows.getBinding().primaryKey();
		rows.forEachRow(row -> keys.add(spec.key(row, TableChange.key(row, columns))));
		return pack(keys, rows::selectByKey);
	}

	private BTree<AVector<ACell>, ACell> pack(ArrayList<AVector<ACell>> keys,
			Function<ACell, AVector<ACell>> lookup) {
		keys.sort(order);
		var builder = new BTree.Builder<AVector<ACell>, ACell>(order);
		AVector<ACell> previous = null;
		for (var key : keys) {
			if (spec.unique() && !key.contains(null)) {
				var prefix = key.slice(0, spec.columns().size());
				if (previous != null && order.comparePrefix(previous, prefix) == 0) {
					throw new DuplicateKeyException(lookup.apply(key.get(spec.columns().size())), spec.name());
				}
				previous = key;
			}
			builder.add(MapEntry.create(key, null));
		}
		return builder.build();
	}
}
