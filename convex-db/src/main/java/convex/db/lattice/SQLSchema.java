package convex.db.lattice;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.db.calcite.ConvexColumnType;
import convex.db.calcite.ConvexType;
import convex.lattice.AMapComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.fs.DLFSView;

/**
 * A SQL-like table store built on Convex lattice technology.
 *
 * <p>Provides basic table operations (CREATE TABLE, DROP TABLE, INSERT, SELECT, DELETE)
 * over a live view of a database's table store. It defines no merge: the containing
 * {@link SQLDatabase} merges with the policy its wrapper supplies.
 *
 * <p>Primary keys must be blob-like types (Blob, AString, AccountKey, etc.) as
 * required by the Index data structure for ordering.
 *
 * <p>Usage:
 * <pre>
 * SQLSchema schema = SQLSchema.create();
 *
 * // Create a table
 * schema.createTable("users", new String[]{"id", "name", "email"});
 *
 * // Insert rows (first column is primary key)
 * schema.insert("users", 1, "Alice", "alice@example.com");
 *
 * // Query rows
 * AVector&lt;ACell&gt; row = schema.selectByKey("users", CVMLong.create(1));
 *
 * // Delete rows
 * schema.deleteByKey("users", CVMLong.create(1));
 *
 * // Drop table
 * schema.dropTable("users");
 * </pre>
 *
 * <p>Writes are stamped with an explicit clock, read once per write and passed on to
 * the tables. The application supplies the clock; how it orders a writer's writes, for
 * example strictly increasing stamps, is the application's policy.
 */
public class SQLSchema extends AMapComponent<AString, AVector<ACell>, Index<AString, AVector<ACell>>> implements DatabaseView.Differentiable<SQLSchema> {

	private final Supplier<CVMLong> clock;
	private final LocalIndexes local;

	/** Binds a table store to its cursor, stamping writes with the runtime clock. */
	public SQLSchema(AForkableCursor<Index<AString, AVector<ACell>>> cursor) {
		this(cursor, Utils::getCurrentTimestampCell);
	}

	/**
	 * Binds a table store to its cursor. Construction reads and writes nothing.
	 *
	 * @param cursor Cursor of the table store, which may be absent
	 * @param clock Clock that stamps writes to this store and its tables
	 */
	public SQLSchema(AForkableCursor<Index<AString, AVector<ACell>>> cursor, Supplier<CVMLong> clock) {
		this(cursor, clock, null);
	}

	SQLSchema(AForkableCursor<Index<AString, AVector<ACell>>> cursor, Supplier<CVMLong> clock, LocalIndexes local) {
		super(cursor);
		this.local = local;
		this.clock = Objects.requireNonNull(clock, "Clock must not be null");
	}

	/**
	 * Creates a new empty table store, stamping writes with the runtime clock.
	 *
	 * @return New SQLSchema instance
	 */
	public static SQLSchema create() {
		AForkableCursor<Index<AString, AVector<ACell>>> cursor = Cursors.root(Index.none());
		return new SQLSchema(cursor);
	}

	/**
	 * Connects to an existing cursor for cursor chain integration, stamping writes with
	 * the runtime clock.
	 *
	 * @param cursor Lattice cursor (e.g. from a SignedCursor path)
	 * @return New SQLSchema instance connected to the cursor
	 */
	public static SQLSchema connect(AForkableCursor<Index<AString, AVector<ACell>>> cursor) {
		return new SQLSchema(cursor);
	}

	/** Returns the clock that stamps writes to this store and its tables. */
	public Supplier<CVMLong> getClock() {
		return clock;
	}

	/** Live read-only filesystem with one directory per table and one CVX file per live row. */
	public DLFSView<Index<AString,AVector<ACell>>> asDrive() {
		return new DLFSView<>(storage,SQLFiles::directory);
	}

	// ========== Tables ==========

	@Override
	protected Index<AString, AVector<ACell>> requireMap(ACell value) {
		if (value == null) return null;
		Index<AString, AVector<ACell>> store = RT.ensureIndex(value);
		if (store == null) throw new IllegalStateException("Table store must be an index");
		return store;
	}

	@Override
	protected Index<AString, AVector<ACell>> createContainer() {
		return Index.none();
	}

	/** Table names are strings; nil is not a table name. */
	@Override
	protected <T extends AVector<ACell>> AForkableCursor<T> entry(AString name) {
		if (name == null) throw new IllegalArgumentException("Table name must not be nil");
		return super.entry(name);
	}

	/**
	 * Returns the component for a named table, which may be absent. Construction reads
	 * and writes nothing; a missing table store is created only by a changed write.
	 * Table operations use this component.
	 *
	 * @param name Table name
	 * @return Table component bound to the named entry, with this store's clock
	 */
	protected SQLTable table(AString name) {
		return new SQLTable(entry(name), clock);
	}

	@Override
	public TableView getTableView(String name) {
		AString key = Strings.create(name);
		var state = table(key).getState();
		return local == null ? SQLTable.view(key, state) : local.view(key, state);
	}

	/** Compare stored tables, exposing only versions visible in the catalogue. */
	@Override public void visitDifferences(SQLSchema after, Consumer<TableChange> visitor) {
		var left = cursor().getOrDefault(null);
		var right = after.cursor().getOrDefault(null);
		if (left == null) left = Index.none();
		if (right == null) right = Index.none();
		left.visitDifferences(right, (a, b) -> {
			var name = (a == null ? b : a).getKey();
			var old = a == null ? null : visibleView(name, a.getValue());
			var next = b == null ? null : visibleView(name, b.getValue());
			if (old != null || next != null) visitor.accept(new TableChange(name.toString(), old, next));
		});
	}

	private static TableView visibleView(AString name, AVector<ACell> state) {
		if (!SQLTable.isLiveState(state) || !SQLTable.isSupportedVersion(SQLTable.getVersion(state))) return null;
		return SQLTable.view(name, state);
	}

	// ========== Internal Helpers ==========

	/**
	 * Gets a cursor-backed table by name, returning null if not found.
	 */
	public SQLTable getTable(AString name) {
		SQLTable table = table(name);
		return (table.getState() == null) ? null : table;
	}

	/** Convenience overload. */
	public SQLTable getTable(String name) {
		return getTable(Strings.create(name));
	}

	/**
	 * Gets a live (non-tombstone) table, returning null if not found or dropped.
	 *
	 * @throws IllegalStateException if the table uses a format version this implementation
	 *         does not support
	 */
	public SQLTable getLiveTable(AString name) {
		SQLTable table = getTable(name);
		if (table == null || !table.isLive()) return null;
		// Never read or write a table of an unknown format version as if it were another
		checkVersion(name, table.getVersion());
		return table;
	}

	static void checkVersion(AString name, long version) {
		if (!SQLTable.isSupportedVersion(version)) {
			throw new IllegalStateException("Table '" + name + "' uses format version " + version
				+ ", which this version of Convex DB cannot read or write");
		}
	}

	/** Convenience overload. */
	public SQLTable getLiveTable(String name) {
		return getLiveTable(Strings.create(name));
	}

	/**
	 * Converts an ACell to ABlob for use as primary key.
	 * Supports: ABlob (direct), an integer in the 64-bit range (8-byte encoding of its
	 * value, whatever its representation), AString (UTF-8 bytes).
	 *
	 * @param key The key to convert
	 * @return ABlob representation, or null if the value has no key encoding
	 */
	static ABlob toKey(ACell key) {
		if (key instanceof ABlob blob) return blob;
		if (key instanceof AInteger n && n.isLong()) {
			// Encode as 8-byte big-endian
			long v = n.longValue();
			byte[] bytes = new byte[8];
			for (int i = 7; i >= 0; i--) {
				bytes[i] = (byte) (v & 0xFF);
				v >>= 8;
			}
			return Blob.wrap(bytes);
		}
		if (key instanceof AString s) {
			return Blob.wrap(s.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
		}
		return null;
	}

	/**
	 * Converts a primary key value for writing a row.
	 *
	 * @throws IllegalArgumentException if the value has no key encoding
	 */
	private static ABlob toWriteKey(AVector<ACell> row) {
		if (row == null || row.isEmpty()) throw new InvalidRowException("Missing primary key column");
		ACell key = row.get(0);
		ABlob blob = toKey(key);
		if (blob == null) {
			String type = (key == null) ? "null" : (key instanceof AInteger) ? "integer beyond 64 bits" : key.getClass().getSimpleName();
			throw new InvalidRowException("Unsupported primary key type: " + type, key instanceof AInteger);
		}
		return blob;
	}

	// ========== Table Operations ==========

	/**
	 * Creates a new table with the given column names.
	 * All columns use ANY type (dynamic typing).
	 */
	public boolean createTable(String name, String[] columns) {
		return createTable(Strings.create(name), columns);
	}

	/** Creates a new table with explicitly typed columns (no precision/scale). */
	public boolean createTable(String name, String[] columns, ConvexType[] types) {
		return createTable(Strings.create(name), columns, types);
	}

	/** Creates a new table with fully typed columns (including precision/scale). */
	public boolean createTable(String name, String[] columns, ConvexColumnType[] types) {
		return createTable(Strings.create(name), columns, types);
	}

	public boolean createTable(AString name, String[] columns) {
		ConvexColumnType[] types = new ConvexColumnType[columns.length];
		for (int i = 0; i < types.length; i++) {
			types[i] = ConvexColumnType.of(ConvexType.ANY);
		}
		return createTable(name, columns, types);
	}

	public boolean createTable(AString name, String[] columns, ConvexType[] types) {
		ConvexColumnType[] columnTypes = new ConvexColumnType[types.length];
		for (int i = 0; i < types.length; i++) {
			columnTypes[i] = ConvexColumnType.of(types[i]);
		}
		return createTable(name, columns, columnTypes);
	}

	/** Atomically creates an absent or dropped table. Returns false if a live table won the name. */
	public boolean createTable(AString name, String[] columns, ConvexColumnType[] types) {
		if (columns.length != types.length) {
			throw new IllegalArgumentException("Columns and types must have same length");
		}

		// Build schema: [[name, typeName, precision, scale], ...]
		AVector<AVector<ACell>> schema = Vectors.empty();
		for (int i = 0; i < columns.length; i++) {
			ConvexColumnType ct = types[i];
			AString typeName = ct.getBaseType().storedName();
			CVMLong precision = ct.hasPrecision() ? CVMLong.create(ct.getPrecision()) : null;
			CVMLong scale = ct.hasScale() ? CVMLong.create(ct.getScale()) : null;
			schema = schema.append(Vectors.of(Strings.create(columns[i]), typeName, precision, scale));
		}

		// Validate the requested storage types even for CREATE OR REPLACE.
		var target = entry(name);
		if (isLive(name, target.getOrDefault(null))) return false;
		var fresh = SQLTable.createState(schema, clock.get());
		// Recheck on every cursor retry. A concurrent creator may already have inserted rows.
		var previous = target.getAndUpdate(current -> isLive(name, current) ? current : fresh);
		return !SQLTable.isLiveState(previous);
	}

	private static boolean isLive(AString name, AVector<ACell> state) {
		if (!SQLTable.isLiveState(state)) return false;
		checkVersion(name, SQLTable.getVersion(state));
		return true;
	}

	/** Drops a table by creating a tombstone. */
	public boolean dropTable(String name) {
		return dropTable(Strings.create(name));
	}

	public boolean dropTable(AString name) {
		if (getLiveTable(name) == null) return false;
		entry(name).set(SQLTable.createTombstoneState(clock.get()));
		return true;
	}

	/** Checks if a table exists and is live. */
	public boolean tableExists(String name) {
		return tableExists(Strings.create(name));
	}

	public boolean tableExists(AString name) {
		return getLiveTable(name) != null;
	}

	/** Gets the schema (column definitions) for a table. */
	public AVector<AVector<ACell>> getSchema(String name) {
		return getSchema(Strings.create(name));
	}

	public AVector<AVector<ACell>> getSchema(AString name) {
		SQLTable table = getLiveTable(name);
		if (table == null) return null;
		return table.getSchema();
	}

	/** Gets the column names for a table. */
	public String[] getColumnNames(String name) {
		return getColumnNames(Strings.create(name));
	}

	public String[] getColumnNames(AString name) {
		SQLTable.Binding binding = getBinding(name);
		return (binding == null) ? null : binding.columnNames();
	}

	/** Gets the column types for a table (with precision/scale). */
	public ConvexColumnType[] getColumnTypes(String name) {
		return getColumnTypes(Strings.create(name));
	}

	public ConvexColumnType[] getColumnTypes(AString name) {
		SQLTable.Binding binding = getBinding(name);
		return (binding == null) ? null : ConvexColumnType.forBinding(binding);
	}

	/** Gets the binding (schema and format version) of a live table, or null if it is absent or dropped. */
	public SQLTable.Binding getBinding(String name) {
		return getBinding(Strings.create(name));
	}

	public SQLTable.Binding getBinding(AString name) {
		SQLTable table = getLiveTable(name);
		return (table == null) ? null : table.getBinding();
	}

	/** Gets the row count for a table. */
	public long getRowCount(String name) {
		return getRowCount(Strings.create(name));
	}

	public long getRowCount(AString name) {
		SQLTable table = getLiveTable(name);
		if (table == null) return 0;
		return table.getRowCount();
	}

	// ========== Row Operations ==========

	/**
	 * Inserts or replaces a row in a table: an upsert, replacing any row of its key. First
	 * column is used as primary key. {@link #insertNew} inserts only new rows, as SQL's
	 * INSERT does.
	 */
	public boolean insert(String tableName, AVector<ACell> row) {
		return insert(Strings.create(tableName), row);
	}

	public boolean insert(AString tableName, AVector<ACell> row) {
		SQLTable table = getLiveTable(tableName);
		if (table == null) return false;
		ABlob pk = toWriteKey(row);
		return table.insertRow(pk, row);
	}

	/**
	 * Inserts or replaces rows in a table in one atomic write, as {@link SQLTable#insertRows}:
	 * an upsert. The first column of each row is its primary key. Every key is encoded before
	 * anything is written, so a row whose key cannot be one leaves the table unchanged.
	 *
	 * @param tableName Table name
	 * @param rows The rows
	 * @return The number of rows written, 0 if the table is not live
	 */
	public long insertAll(String tableName, Iterable<AVector<ACell>> rows) {
		return insertAll(Strings.create(tableName), rows);
	}

	public long insertAll(AString tableName, Iterable<AVector<ACell>> rows) {
		SQLTable table = getLiveTable(tableName);
		if (table == null) return 0;
		return table.insertRows(keyed(rows));
	}

	/**
	 * Inserts only new rows into a table, in one atomic write, as SQL's INSERT and
	 * {@link SQLTable#insertNewRows}: no row may have a key the table holds or another row has.
	 *
	 * @param tableName Table name
	 * @param rows The rows, each with its primary key first
	 * @return The number of rows written, 0 if the table is not live
	 * @throws DuplicateKeyException if a key is taken, with nothing written
	 */
	public long insertNew(AString tableName, Iterable<AVector<ACell>> rows) {
		SQLTable table = getLiveTable(tableName);
		if (table == null) return 0;
		return table.insertNewRows(keyed(rows));
	}

	/** Rows with their primary keys encoded. */
	private static java.util.List<SQLTable.Row> keyed(Iterable<AVector<ACell>> rows) {
		java.util.List<SQLTable.Row> keyed = new java.util.ArrayList<>();
		for (AVector<ACell> row : rows) keyed.add(new SQLTable.Row(toWriteKey(row), row));
		return keyed;
	}

	/** Inserts a row with auto-conversion from Java types. First value is primary key. */
	public boolean insert(String tableName, Object... values) {
		return insert(Strings.create(tableName), Vectors.of(values));
	}

	/** Selects a row by primary key. */
	public AVector<ACell> selectByKey(String tableName, ACell primaryKey) {
		return selectByKey(Strings.create(tableName), primaryKey);
	}

	/** Selects a row by primary key. A value with no key encoding selects no row, since no row can have it as its key. */
	public AVector<ACell> selectByKey(AString tableName, ACell primaryKey) {
		SQLTable table = getLiveTable(tableName);
		if (table == null) return null;

		var values = lookup(table.getRows(), primaryKey);
		return values != null && primaryKey.equals(values.get(0)) ? values : null;
	}

	/** Whether the encoded slot is occupied, including by a different logical key. */
	public boolean isKeyOccupied(AString tableName, ACell primaryKey) {
		SQLTable table = getLiveTable(tableName);
		return table != null && lookup(table.getRows(), primaryKey) != null;
	}

	/** A candidate only. Different logical keys can have the same CAD039 byte encoding. */
	static AVector<ACell> lookup(Index<ABlob, AVector<ACell>> rows, ACell primaryKey) {
		if (rows == null) return null;
		ABlob key = toKey(primaryKey);
		if (key == null) return null;
		AVector<ACell> row = rows.get(key);
		if (row == null || !SQLRow.isLive(row)) return null;
		return SQLRow.getValues(row);
	}

	/** Deletes a row by primary key. */
	public boolean deleteByKey(String tableName, ACell primaryKey) {
		return deleteByKey(Strings.create(tableName), primaryKey);
	}

	public boolean deleteByKey(AString tableName, ACell primaryKey) {
		SQLTable table = getLiveTable(tableName);
		if (table == null) return false;
		ABlob key = toKey(primaryKey);
		if (key == null) return false;
		return table.deleteByKey(key, primaryKey);
	}

	/** Returns all live rows in a table. */
	public Index<ABlob, AVector<ACell>> selectAll(String tableName) {
		return selectAll(Strings.create(tableName));
	}

	@SuppressWarnings("unchecked")
	public Index<ABlob, AVector<ACell>> selectAll(AString tableName) {
		SQLTable table = getLiveTable(tableName);
		if (table == null) return Index.none();

		Index<ABlob, AVector<ACell>> rows = table.getRows();
		if (rows == null) return Index.none();

		// Single-pass tree traversal: filter tombstones, unwrap values
		Index<ABlob, AVector<ACell>>[] result = new Index[] { Index.none() };
		rows.forEach((k, v) -> {
			if (SQLRow.isLive(v)) {
				result[0] = result[0].assoc(k, SQLRow.getValues(v));
			}
		});
		return result[0];
	}

	/**
	 * Returns all table names.
	 *
	 * @return Array of table names
	 */
	@Override
	public String[] getTableNames() {
		Index<AString, AVector<ACell>> store = cursor().getOrDefault(null);
		if (store == null) return new String[0];

		java.util.List<String> names = new java.util.ArrayList<>();
		for (var entry : store.entrySet()) {
			// Tables of an unsupported format version are left out, so listings and
			// catalog queries keep working; accessing one by name is an error
			AVector<ACell> state = entry.getValue();
			if (SQLTable.isLiveState(state) && SQLTable.isSupportedVersion(SQLTable.getVersion(state))) {
				names.add(entry.getKey().toString());
			}
		}
		return names.toArray(new String[0]);
	}

	/** Gets the column count for a table. */
	public int getColumnCount(String name) {
		return getColumnCount(Strings.create(name));
	}

	public int getColumnCount(AString name) {
		SQLTable table = getLiveTable(name);
		if (table == null) return 0;
		return (int) table.getColumnCount();
	}
}
