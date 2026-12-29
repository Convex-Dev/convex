package convex.db.lattice;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.db.calcite.BTreeDatabaseView;
import convex.db.calcite.ConvexType;
import convex.db.calcite.DatabaseWriter.StatementChanges;
import convex.db.calcite.IndexDdl;
import convex.lattice.cursor.AForkableCursor;

/** Standard catalogue provider with an ordered, non-null primary key. */
public enum BTreeTableProvider implements TableProvider<AVector<ACell>,BTreeTable> {
	INSTANCE;

	static final String LEGACY_TYPE = "btree-v1";
	private static final AString COLUMNS = Strings.create("columns");
	private static final AString PRIMARY = Strings.create("primary");
	@Override public String type() { return "btree-v2"; }

	/** Store key ordinals in declared order. Original vector definitions remain readable. */
	public static ACell definition(String[] names, TableView.ColumnType[] types, List<Integer> primaryKey) {
		return Maps.of(COLUMNS, definition(names, types), PRIMARY, Vectors.of(primaryKey.toArray()));
	}

	/** Encode the logical columns without capturing a Java comparator or binding. */
	public static AVector<ACell> definition(String[] names, TableView.ColumnType[] types) {
		if (names.length == 0 || names.length != types.length) throw new IllegalArgumentException("Expected typed columns");
		AVector<ACell> columns = Vectors.empty();
		var seen = new HashSet<String>();
		for (int i = 0; i < names.length; i++) {
			if (names[i].isEmpty() || !seen.add(names[i])) throw new IllegalArgumentException("Invalid column " + names[i]);
			var type = types[i];
			String name = ConvexType.fromName(type.typeName()).name();
			columns = columns.append(Vectors.of(names[i], name, type.precision(), type.scale()));
		}
		return columns;
	}

	private record Type(String typeName, int precision, int scale) implements TableView.ColumnType {}

	// Cell equality gives the same logical binding after a reopen.
	private record Schema(AVector<?> columns, List<Integer> primaryKey) implements TableView.Binding {
		@Override public String[] columnNames() {
			String[] names = new String[columns.size()];
			for (int i = 0; i < names.length; i++) {
				names[i] = ((AString) ((AVector<?>) columns.get(i)).get(0)).toString();
			}
			return names;
		}
		@Override public TableView.ColumnType[] columnTypes() {
			var types = new TableView.ColumnType[columns.size()];
			for (int i = 0; i < types.length; i++) {
				var column = (AVector<?>) columns.get(i);
				types[i] = new Type(((AString) column.get(1)).toString(),
						Math.toIntExact(((AInteger) column.get(2)).longValue()),
						Math.toIntExact(((AInteger) column.get(3)).longValue()));
			}
			return types;
		}
	}

	@Override public BTreeTable open(AForkableCursor<ACell> definition, AForkableCursor<AVector<ACell>> state) {
		ACell data = definition.get();
		List<Integer> keys = List.of(0);
		if (data instanceof AHashMap<?, ?> map) {
			data = map.get(COLUMNS);
			if (!(map.get(PRIMARY) instanceof AVector<?> primary)) throw new IllegalArgumentException("Missing primary key");
			keys = primary.stream().map(i -> Math.toIntExact(((AInteger) i).longValue())).toList();
		}
		if (!(data instanceof AVector<?> columns) || columns.isEmpty()) {
			throw new IllegalArgumentException("Expected a B-tree table definition");
		}
		return BTreeTable.forSql(state, new Schema(columns, keys));
	}

	@Override public BTreeTable.View view(BTreeTable table) { return table.view(); }
	@Override public Set<String> indexNames(BTreeTable table) { return table.view().indexNames(); }

	@Override public long apply(BTreeTable table, String name, StatementChanges changes) throws SQLException {
		return BTreeDatabaseView.apply(table, name, table.view().getBinding(), changes);
	}

	@Override public boolean createIndex(BTreeTable table, String name, List<IndexDdl.Column> columns,
			boolean unique) throws SQLException {
		return BTreeDatabaseView.createIndex(table, name, columns, unique);
	}

	@Override public boolean dropIndex(BTreeTable table, String name) { return table.dropIndex(name); }
}
