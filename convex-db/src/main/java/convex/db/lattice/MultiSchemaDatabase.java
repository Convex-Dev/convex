package convex.db.lattice;

import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.lattice.AMapComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.Watcher;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.DefaultCursor;
import convex.lattice.cursor.Transactions;

/**
 * One persistent map from schema names to DatabaseComponent catalogues.
 * A transaction reconciles the whole root, conservatively rejecting competing
 * changes. The parent application still controls persistence and publication.
 */
public final class MultiSchemaDatabase extends AMapComponent<AString, AHashMap<AString, AVector<ACell>>,
		AHashMap<AString, AHashMap<AString, AVector<ACell>>>>
		implements TransactionalComponent<AHashMap<AString, AHashMap<AString, AVector<ACell>>>, MultiSchemaDatabase> {

	private final DatabaseComponent prototype;

	/** A new database with an empty PUBLIC schema. */
	public static MultiSchemaDatabase create(TableProvider<?, ?>... providers) {
		return new MultiSchemaDatabase(Cursors.root(Maps.of("PUBLIC", Maps.empty())), providers);
	}

	/** Bind an existing root without changing it. Reopen with the original table providers. */
	public MultiSchemaDatabase(AForkableCursor<AHashMap<AString, AHashMap<AString, AVector<ACell>>>> cursor,
			TableProvider<?, ?>... providers) {
		this(cursor, DatabaseComponent.create(providers));
	}

	private MultiSchemaDatabase(AForkableCursor<AHashMap<AString, AHashMap<AString, AVector<ACell>>>> cursor,
			DatabaseComponent prototype) {
		super(cursor);
		this.prototype = prototype;
	}

	@Override public MultiSchemaDatabase rebind(AForkableCursor<AHashMap<AString, AHashMap<AString, AVector<ACell>>>> cursor) {
		return new MultiSchemaDatabase(cursor, prototype);
	}

	@Override protected AHashMap<AString, AHashMap<AString, AVector<ACell>>> createContainer() { return Maps.empty(); }
	@Override protected AHashMap<AString, AHashMap<AString, AVector<ACell>>> requireMap(ACell value) {
		if (value == null) return null;
		AHashMap<AString, AHashMap<AString, AVector<ACell>>> map = RT.ensureHashMap(value);
		if (map == null) throw new IllegalStateException("Expected a schema catalogue");
		return map;
	}

	@Override public MultiSchemaDatabase snapshot() { return rebind(storage.snapshot()); }
	@Override public MultiSchemaDatabase fork() { return rebind(storage.fork()); }
	public boolean isReadOnly() { return storage.isReadOnly(); }
	@Override public Watcher<MultiSchemaDatabase> getWatcher() { return Watcher.create(storage, this::rebind); }

	/** Let a lazy parent remain absent until the first effective edit. */
	@Override public <R> R runTransaction(boolean exclusive, Function<? super MultiSchemaDatabase, ? extends R> action) {
		var target = DefaultCursor.create(storage, createContainer());
		Function<AForkableCursor<AHashMap<AString, AHashMap<AString, AVector<ACell>>>>, R> attempt = cursor -> {
			var draft = rebind(cursor);
			R result = action.apply(draft);
			draft.syncChildren();
			return result;
		};
		return exclusive ? Transactions.transactExclusively(target, attempt, reconciler())
				: Transactions.transact(target, attempt, reconciler());
	}

	public Set<String> schemaNames() {
		var root = get();
		return root == null ? Set.of() : root.keySet().stream().map(Object::toString).collect(Collectors.toUnmodifiableSet());
	}

	/** A live binding to an existing schema, or null. A dropped path cannot recreate itself. */
	public DatabaseComponent schema(String name) {
		var key = Strings.create(name);
		return containsKey(key) ? prototype.rebind(storage.path(key)) : null;
	}

	/** Visit changed schemas, including creation or removal of an empty schema. */
	public void visitDifferences(MultiSchemaDatabase after, BiConsumer<String, SchemaChange> visitor) {
		var left = get();
		var right = after.get();
		if (left == null) left = Maps.empty();
		if (right == null) right = Maps.empty();
		left.visitDifferences(right, (a, b) -> visitor.accept((a == null ? b : a).getKey().toString(),
				new SchemaChange(a == null ? null : prototype.rebind(Cursors.immutable(a.getValue())),
						b == null ? null : after.prototype.rebind(Cursors.immutable(b.getValue())))));
	}

	/** Fixed catalogue snapshots. A missing side denotes an absent schema. */
	public record SchemaChange(DatabaseComponent before, DatabaseComponent after) {
		public SchemaChange {
			if (before == null && after == null) throw new IllegalArgumentException("Missing both schemas");
		}

		public void visitTables(Consumer<TableChange> visitor) {
			var left = before == null ? after.rebind(Cursors.immutable(Maps.empty())) : before;
			var right = after == null ? before.rebind(Cursors.immutable(Maps.empty())) : after;
			left.visitDifferences(right, visitor);
		}
	}

	/** Add an empty schema, returning false if already present. */
	public boolean createSchema(String name) {
		if (name.isEmpty()) throw new IllegalArgumentException("Empty schema name");
		var key = Strings.create(name);
		return exclusive().transact(db -> {
			if (db.containsKey(key)) return false;
			db.put(key, Maps.empty());
			return true;
		});
	}

	/** Remove an empty schema, returning false if absent. */
	public boolean dropSchema(String name) {
		var key = Strings.create(name);
		return exclusive().transact(db -> {
			var tables = db.get(key);
			if (tables == null) return false;
			if (!tables.isEmpty()) throw new IllegalStateException("Schema is not empty: " + name);
			db.remove(key);
			return true;
		});
	}
}
