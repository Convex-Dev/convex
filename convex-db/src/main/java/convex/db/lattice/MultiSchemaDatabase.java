package convex.db.lattice;

import java.sql.SQLException;
import java.sql.SQLTransactionRollbackException;
import java.util.Set;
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
import convex.lattice.MergeConflictException;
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
		implements SchemaCatalog, TransactionalComponent<AHashMap<AString, AHashMap<AString, AVector<ACell>>>, MultiSchemaDatabase> {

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
	@Override public boolean isReadOnly() { return storage.isReadOnly(); }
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

	@Override public Set<String> schemaNames() {
		var root = get();
		return root == null ? Set.of() : root.keySet().stream().map(Object::toString).collect(Collectors.toUnmodifiableSet());
	}

	/** A live binding to an existing schema, or null. A dropped path cannot recreate itself. */
	public DatabaseComponent schema(String name) {
		var key = Strings.create(name);
		return containsKey(key) ? prototype.rebind(storage.path(key)) : null;
	}

	@Override public Mount mount(String name) {
		var db = schema(name);
		if (db == null) return null;
		return isReadOnly() ? new Mount(db, null, null, null) : new Mount(db, db, db, db);
	}

	@Override public void createSchema(String name, boolean ifNotExists) throws SQLException {
		if (name.isEmpty()) throw new SQLException("Empty schema name", "42602");
		edit(db -> {
			var key = Strings.create(name);
			if (!db.containsKey(key)) db.put(key, Maps.empty());
			else if (!ifNotExists) throw new SQLException("Schema already exists: " + name, "42P06");
			return 0;
		});
	}

	@Override public void dropSchema(String name, boolean ifExists) throws SQLException {
		edit(db -> {
			var key = Strings.create(name);
			var tables = db.get(key);
			if (tables == null) {
				if (!ifExists) throw new SQLException("Unknown schema: " + name, "3F000");
			} else {
				if (!tables.isEmpty()) throw new SQLException("Schema is not empty: " + name, "2BP01");
				db.remove(key);
			}
			return 0;
		});
	}

	private static final class Failure extends RuntimeException {
		private static final long serialVersionUID = 1L;
		Failure(SQLException cause) { super(cause); }
	}

	@Override public long statement(Statement action) throws SQLException { return edit(action::apply); }

	@FunctionalInterface
	private interface Edit { long apply(MultiSchemaDatabase draft) throws SQLException; }

	private long edit(Edit action) throws SQLException {
		if (isReadOnly()) throw new SQLException("Database is read-only", "25006");
		try {
			return exclusive().transact(db -> {
				try { return action.apply(db); }
				catch (SQLException e) { throw new Failure(e); }
			});
		} catch (Failure failure) {
			throw (SQLException) failure.getCause();
		} catch (MergeConflictException conflict) {
			throw new SQLTransactionRollbackException("Concurrent database edit", "40001", conflict);
		}
	}
}
