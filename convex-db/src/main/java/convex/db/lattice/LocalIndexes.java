package convex.db.lattice;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.BTree;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.lattice.cursor.ACursor;
import convex.lattice.cursor.DefaultCursor;

/**
 * Node-local, non-unique indexes for one standard SQL database. Bind with
 * {@link SQLDatabase#withLocalIndexes}. Keep the writable cursor private and
 * outside replicated state. Its trusted contents can be persisted or discarded.
 * Names are local to a table. Definitions apply only to the original binding.
 */
public final class LocalIndexes {
	// table name -> [source table state, descriptors by name, roots by name].
	// Retaining the source makes the old row trie available after reopen.
	private final ACursor<AHashMap<AString, AVector<ACell>>> cache;
	private final SQLSchema live;

	// Reuse comparators across reads without retaining any rows or roots.
	private record Compiled(TableView.Binding binding, ACell descriptors, TableView.ColumnType[] types,
			Map<String, SecondaryIndex> indexes) {}
	private volatile Compiled compiled;

	/** Supply a dedicated writable location, initially absent or empty, or reopen trusted local state. */
	public LocalIndexes(ACursor<AHashMap<AString, AVector<ACell>>> cache) {
		this(DefaultCursor.create(cache, Maps.empty()), null);
	}

	private LocalIndexes(ACursor<AHashMap<AString, AVector<ACell>>> cache, SQLSchema live) {
		this.cache = cache;
		this.live = live;
	}

	LocalIndexes bind(SQLSchema live) { return new LocalIndexes(cache, live); }

	@SuppressWarnings("unchecked")
	private static AVector<ACell> basis(AVector<ACell> entry) { return (AVector<ACell>) entry.get(0); }

	@SuppressWarnings("unchecked")
	private static AHashMap<AString, AVector<ACell>> definitions(AVector<ACell> entry) {
		return (AHashMap<AString, AVector<ACell>>) entry.get(1);
	}

	@SuppressWarnings("unchecked")
	private static AHashMap<AString, AVector<ACell>> roots(AVector<ACell> entry) {
		return (AHashMap<AString, AVector<ACell>>) entry.get(2);
	}

	private static SecondaryIndex compile(AString name, AVector<ACell> descriptor, TableView.ColumnType[] types) {
		// The primary suffix only breaks ties. Even an ANY key has a unique storage
		// key among visible rows. Never advertise the trie as SQL ordered.
		var primary = StandardType.orderFor(types[0].typeName());
		return SecondaryIndex.compile(name, descriptor, types, primary != null ? primary
				: (a, b) -> SQLSchema.toKey(a).compareTo(SQLSchema.toKey(b)));
	}

	/**
	 * Build an index on the supplied snapshot. Returns false for an occupied name.
	 * Creating on a different binding replaces the obsolete definitions for that table.
	 * The caller owns this administrative capability independently of SQL write grants.
	 */
	public boolean createIndex(SQLSchema tables, String table, String name, List<BTreeTable.Order> columns) {
		var key = Strings.create(table);
		var id = Strings.create(name);
		var descriptor = SecondaryIndex.descriptor(false, columns);
		for (;;) {
			var all = cache.get();
			var entry = all.get(key);
			var state = tables.table(key).getState();
			var rows = SQLTable.view(key, state);
			if (rows == null) throw new IllegalArgumentException("Unknown table " + table);
			var binding = rows.getBinding();
			var types = binding.columnTypes();
			if (entry == null || !binding.equals(SQLTable.binding(basis(entry)))) {
				entry = Vectors.create(state, Maps.empty(), Maps.empty());
			}
			var definitions = definitions(entry);
			if (definitions.containsKey(id)) return false;
			var index = compile(id, descriptor, types);
			var current = advance(key, entry, state, rows, compileAll(definitions, types));
			var next = Vectors.<ACell>create(state, definitions.assoc(id, descriptor),
					roots(current).assoc(id, index.pack(rows).getData()));
			if (cache.compareAndSet(all, all.assoc(key, next))) return true;
		}
	}

	/** Drop the named index, releasing the retained basis when the last index is dropped. */
	public boolean dropIndex(String table, String name) {
		var key = Strings.create(table);
		var id = Strings.create(name);
		var old = cache.getAndUpdate(all -> {
			var entry = all.get(key);
			if (entry == null || !definitions(entry).containsKey(id)) return all;
			var remaining = definitions(entry).dissoc(id);
			return remaining.isEmpty() ? all.dissoc(key)
					: all.assoc(key, Vectors.create(basis(entry), remaining, roots(entry).dissoc(id)));
		});
		return old.containsKey(key) && definitions(old.get(key)).containsKey(id);
	}

	private static Map<String, SecondaryIndex> compileAll(AHashMap<AString, AVector<ACell>> definitions,
			TableView.ColumnType[] types) {
		var indexes = new LinkedHashMap<String, SecondaryIndex>();
		definitions.forEach((id, descriptor) -> indexes.put(id.toString(), compile(id, descriptor, types)));
		return indexes;
	}

	private static AVector<ACell> advance(AString key, AVector<ACell> entry, AVector<ACell> state,
			TableView.Keyed target, Map<String, SecondaryIndex> indexes) {
		if (basis(entry).get(SQLTable.POS_ROWS) == state.get(SQLTable.POS_ROWS)) return entry;
		var before = SQLTable.view(key, basis(entry));
		var updated = SecondaryIndex.advance(indexes.values(), roots(entry), before, target);
		return Vectors.create(state, definitions(entry), updated);
	}

	TableView view(AString key, AVector<ACell> state) {
		var rows = SQLTable.view(key, state);
		if (rows == null) return null;
		var all = cache.get();
		var entry = all.get(key);
		if (entry == null || !rows.getBinding().equals(SQLTable.binding(basis(entry)))) return rows;
		var binding = rows.getBinding();
		var descriptors = definitions(entry);
		var plan = compiled;
		if (plan == null || plan.descriptors != descriptors || !plan.binding.equals(binding)) {
			var types = binding.columnTypes();
			compiled = plan = new Compiled(binding, descriptors, types, compileAll(descriptors, types));
		}
		return new IndexedTableView(binding.primaryKey(), plan.types, List.of(), plan.indexes) {
			private volatile AVector<ACell> current = basis(entry).get(SQLTable.POS_ROWS) == state.get(SQLTable.POS_ROWS)
					? entry : null;

			@Override boolean ready() { return current != null; }

			@Override BTree<AVector<ACell>, ACell> secondary(String name) {
				var value = current;
				if (value == null) {
					value = advance(key, entry, state, rows, indexes);
					current = value;
					// The query owns its result even if another reader or a definition
					// change wins publication. Never publish a draft or historical basis.
					if (live.table(key).getState() == state) cache.compareAndSet(all, all.assoc(key, value));
				}
				var index = indexes.get(name);
				return BTree.wrap(roots(value).get(index.name), index.order);
			}

			// Preserve the standard table's exact column-zero lookup, including ANY.
			@Override int primaryPrefixLength(Map<Integer, ACell> values, Set<Integer> parameters) {
				return values.containsKey(0) || parameters.contains(0) ? 1 : 0;
			}

			@Override public Binding getBinding() { return rows.getBinding(); }
			@Override public long getRowCount() { return rows.getRowCount(); }
			@Override public void forEachRow(Consumer<AVector<ACell>> action) { rows.forEachRow(action); }
			@Override public AVector<ACell> selectByKey(ACell pk) { return rows.selectByKey(pk); }
			@Override TableView.Keyed source() { return rows; }
			@Override public boolean tryVisitDifferences(TableView after, BiConsumer<AVector<ACell>, AVector<ACell>> visitor) {
				return rows.tryVisitDifferences(after, visitor);
			}
		};
	}
}
