package convex.db.lattice;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Index;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.kv.KVCounter;
import convex.lattice.kv.KVEntry;
import convex.lattice.kv.LatticeKV;

/**
 * Read-only relational projection of a Convex KV store. Each opening of ENTRIES
 * captures the store and its expiry clock. Supply a snapshot to hold both fixed
 * across queries. Mutations and replication remain native KV operations.
 */
public final class KVDatabaseView implements DatabaseView {
	private final LatticeKV store;

	public KVDatabaseView(LatticeKV store) {
		this.store = Objects.requireNonNull(store);
	}

	@Override
	public String[] getTableNames() { return new String[] {"ENTRIES"}; }

	@Override
	public TableView.Keyed getTableView(String name) {
		return "ENTRIES".equals(name) ? new Entries(store.snapshot()) : null;
	}

	private enum Definition implements TableView.Binding {
		INSTANCE;

		@Override public String[] columnNames() {
			return new String[] {"KEY_NAME", "ENTRY_TYPE", "ITEM_VALUE", "UPDATED_AT", "EXPIRES_AT"};
		}

		@Override public TableView.ColumnType[] columnTypes() {
			return new TableView.ColumnType[] {() -> "VARCHAR", () -> "VARCHAR", () -> "ANY",
					() -> "INTEGER", () -> "INTEGER"};
		}

		@Override public List<Integer> primaryKey() { return List.of(0); }
	}

	private record Entries(LatticeKV snapshot) implements TableView.Keyed {
		@Override public Binding getBinding() { return Definition.INSTANCE; }

		private Index<AString, AVector<ACell>> entries() {
			return snapshot.exists() ? snapshot.value() : null;
		}

		@Override
		public void forEachRow(Consumer<AVector<ACell>> action) {
			var entries = entries();
			if (entries == null) return;
			entries.forEach((key, entry) -> {
				var row = row(key, entry);
				if (row != null) action.accept(row);
			});
		}

		@Override
		public AVector<ACell> selectByKey(ACell key) {
			var entries = entries();
			if (!(key instanceof AString name) || entries == null) return null;
			var entry = entries.get(name);
			return entry == null ? null : row(name, entry);
		}

		private AVector<ACell> row(AString key, AVector<ACell> entry) {
			String name = key.toString();
			String type = snapshot.type(name);
			if (type == null) return null;
			// Show logical contents, never per-replica totals or deletion markers.
			ACell value = switch (type) {
				case "value", "list" -> KVEntry.getValue(entry);
				case "counter" -> CVMLong.create(KVCounter.getValue(KVEntry.getValue(entry)));
				case "hash" -> snapshot.hgetall(name);
				case "set" -> snapshot.smembers(name);
				case "zset" -> snapshot.zrange(name, 0, -1);
				default -> throw new IllegalStateException("Unsupported KV type " + type);
			};
			return Vectors.of(key, type, value, KVEntry.getUTime(entry), KVEntry.getExpire(entry));
		}
	}
}
