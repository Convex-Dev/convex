package convex.db.lattice;

import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.function.Supplier;

import convex.core.crypto.AKeyPair;
import convex.core.data.ABlob;
import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.db.ConvexDB;
import convex.lattice.AMapComponent;
import convex.lattice.LatticeContext;
import convex.lattice.MergeConflictException;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.DefaultCursor;
import convex.lattice.cursor.ThreeWayMerge;
import convex.lattice.cursor.Transactions;

/**
 * A named SQL database within the lattice, with per-owner signed replicas.
 *
 * <p>Represents a single database within a {@link ConvexDB} instance.
 * Each database contains a set of tables accessible via {@link #tables()}.
 *
 * <p>Two usage modes:
 * <ul>
 *   <li><b>Standalone</b> ({@link #create}): owns its own cursor, manual export/merge</li>
 *   <li><b>Connected</b> ({@link ConvexDB#database}): bound within a parent cursor chain,
 *       signing and replication handled by the chain</li>
 * </ul>
 *
 * <p>The database is the unit of merging. Whatever constructs it supplies its merge
 * policy, a pure function of two database states, and there is no default: a
 * {@link ConvexDB} passes its own policy to each of its databases, and a standalone
 * database takes one at creation. The policy merges incoming values, deliveries below
 * the database, the publication of forks (and so JDBC transactions) and replicas.
 * {@link RowLWW#merge} is the per-row last-write-wins policy that Convex DB provides.
 *
 * <p>Deliveries below the database are lifted to a database state holding only what
 * was delivered, then merged with the policy, so that a delivery and a whole-value
 * merge agree. The table store ({@code [:tables]}), a table entry
 * ({@code [:tables, name]}), a table's rows ({@code [:tables, name, 1]}) and one row
 * ({@code [:tables, name, 1, key]}) can be delivered; rows are lifted into a table
 * entry without a ctime. Deliveries to other sections are ignored, and other paths
 * refused.
 *
 * <p>The optional {@code :config} section holds the database's settings, a map from
 * keywords to values, read with {@link #getSetting} and written with
 * {@link #configure}; absent settings take their defaults. Convex DB reads
 * {@code :identifiers} (see {@link convex.db.jdbc.IdentifierPolicy}) and keeps any
 * other setting as it is.
 *
 * <p>The table store and tables ({@link #tables()}) are live views for table
 * operations, with no merge of their own. Connecting to a database and reading it
 * create nothing; the first changed write creates it. Writes are stamped with the
 * clock this database passes to its tables.
 *
 * <p>Usage:
 * <pre>
 * // Via ConvexDB (preferred)
 * ConvexDB cdb = ConvexDB.create(RowLWW::merge);
 * SQLDatabase db = cdb.database("mydb");
 * db.tables().createTable("users", new String[]{"id", "name", "email"});
 *
 * // Standalone (for replication)
 * SQLDatabase db = SQLDatabase.create("mydb", keyPair, RowLWW::merge);
 * db.tables().insert("users", 1, "Alice", "alice@example.com");
 * db.mergeReplicas(remoteOwnerMap);
 * </pre>
 */
public class SQLDatabase extends AMapComponent<Keyword, ACell, Index<Keyword, ACell>>
		implements TransactionalComponent<Index<Keyword, ACell>, SQLDatabase> {

	private final AString dbName;
	private final AKeyPair keyPair;
	private final ACell ownerKey;
	private final BiPredicate<ACell, AccountKey> ownerVerifier;
	private final BinaryOperator<Index<Keyword, ACell>> policy;
	private final Supplier<CVMLong> clock;
	private final boolean readOnly;
	private final LocalIndexes local;

	/**
	 * Binds a database to its cursor. Construction reads and writes nothing.
	 *
	 * @param cursor Cursor of the database's state, which may be absent
	 * @param dbName Database name
	 * @param keyPair Key pair for signing this node's replica, or null when connected
	 * @param ownerKey Owner identity of this node's replica, or null when connected
	 * @param ownerVerifier Rule authorising signers for owners, or null for the default rule
	 * @param policy Merge policy: a pure function of the own and incoming database states
	 * @param clock Clock that stamps writes to this database's tables
	 */
	protected SQLDatabase(AForkableCursor<Index<Keyword, ACell>> cursor, AString dbName, AKeyPair keyPair,
			ACell ownerKey, BiPredicate<ACell, AccountKey> ownerVerifier,
			BinaryOperator<Index<Keyword, ACell>> policy, Supplier<CVMLong> clock) {
		this(cursor,dbName,keyPair,ownerKey,ownerVerifier,policy,clock,false,null);
	}

	private SQLDatabase(AForkableCursor<Index<Keyword, ACell>> cursor, AString dbName, AKeyPair keyPair,
			ACell ownerKey, BiPredicate<ACell, AccountKey> ownerVerifier,
			BinaryOperator<Index<Keyword, ACell>> policy, Supplier<CVMLong> clock, boolean readOnly, LocalIndexes local) {
		super(readOnly ? cursor.readOnly() : cursor);
		this.readOnly = readOnly;
		this.local = local;
		this.dbName = dbName;
		this.keyPair = readOnly ? null : keyPair;
		this.ownerKey = ownerKey;
		this.ownerVerifier = ownerVerifier;
		this.policy = Objects.requireNonNull(policy, "Merge policy must not be null");
		this.clock = Objects.requireNonNull(clock, "Clock must not be null");
	}

	/**
	 * Creates a new empty standalone SQL database with the given name and signing key pair.
	 * The owner key defaults to the key pair's AccountKey, and writes are stamped with
	 * the runtime clock.
	 *
	 * @param name Database name
	 * @param keyPair Key pair for signing this node's replica
	 * @param policy Merge policy, for example {@code RowLWW::merge}
	 * @return New SQLDatabase instance
	 */
	public static SQLDatabase create(String name, AKeyPair keyPair, BinaryOperator<Index<Keyword, ACell>> policy) {
		return create(name, keyPair, keyPair.getAccountKey(), policy);
	}

	/**
	 * Creates a new empty standalone SQL database with the given name,
	 * signing key pair, and owner key, stamping writes with the runtime clock. With no
	 * owner verifier, an owner must denote an account key directly (an AccountKey or
	 * self-certifying {@code did:key}); use the verifier overload for an Address or
	 * another DID method.
	 *
	 * @param name Database name
	 * @param keyPair Key pair for signing this node's replica
	 * @param ownerKey Owner identity (AccountKey or {@code did:key})
	 * @param policy Merge policy, for example {@code RowLWW::merge}
	 * @return New SQLDatabase instance
	 */
	public static SQLDatabase create(String name, AKeyPair keyPair, ACell ownerKey,
			BinaryOperator<Index<Keyword, ACell>> policy) {
		return create(name, keyPair, ownerKey, policy, Utils::getCurrentTimestampCell);
	}

	/**
	 * Creates a new empty standalone SQL database with the given name, signing key
	 * pair, owner key, merge policy and clock, and no owner verifier.
	 *
	 * @param name Database name
	 * @param keyPair Key pair for signing this node's replica
	 * @param ownerKey Owner identity (AccountKey or {@code did:key})
	 * @param policy Merge policy, for example {@code RowLWW::merge}
	 * @param clock Clock that stamps writes to this database's tables
	 * @return New SQLDatabase instance
	 */
	public static SQLDatabase create(String name, AKeyPair keyPair, ACell ownerKey,
			BinaryOperator<Index<Keyword, ACell>> policy, Supplier<CVMLong> clock) {
		AForkableCursor<Index<Keyword, ACell>> cursor = Cursors.root(Index.none());
		return new SQLDatabase(cursor, Strings.create(name), keyPair, ownerKey, null, policy, clock);
	}

	/**
	 * Creates a new empty standalone SQL database whose owners are authorised by the
	 * given rule, stamping writes with the runtime clock. The rule replaces the default
	 * and decides for every owner, including account keys, so it supports Address and
	 * DID owners, multi-key owners and key rotation through an updatable authority view.
	 * It governs both incoming replicas and this node's own export, and must be
	 * thread-safe and use locally available authority data.
	 *
	 * @param name Database name
	 * @param keyPair Key pair for signing this node's replica
	 * @param ownerKey Owner identity (AccountKey, Address, or AString DID)
	 * @param ownerVerifier Rule taking (owner, signer key), true if that key may sign for the owner
	 * @param policy Merge policy, for example {@code RowLWW::merge}
	 * @return New SQLDatabase instance
	 */
	public static SQLDatabase create(String name, AKeyPair keyPair, ACell ownerKey,
			BiPredicate<ACell, AccountKey> ownerVerifier, BinaryOperator<Index<Keyword, ACell>> policy) {
		return create(name, keyPair, ownerKey, ownerVerifier, policy, Utils::getCurrentTimestampCell);
	}

	/**
	 * Creates a new empty standalone SQL database with an owner verifier and a clock,
	 * as {@link #create(String, AKeyPair, ACell, BiPredicate, BinaryOperator)}.
	 *
	 * @param name Database name
	 * @param keyPair Key pair for signing this node's replica
	 * @param ownerKey Owner identity (AccountKey, Address, or AString DID)
	 * @param ownerVerifier Rule taking (owner, signer key), true if that key may sign for the owner
	 * @param policy Merge policy, for example {@code RowLWW::merge}
	 * @param clock Clock that stamps writes to this database's tables
	 * @return New SQLDatabase instance
	 */
	public static SQLDatabase create(String name, AKeyPair keyPair, ACell ownerKey,
			BiPredicate<ACell, AccountKey> ownerVerifier, BinaryOperator<Index<Keyword, ACell>> policy,
			Supplier<CVMLong> clock) {
		AForkableCursor<Index<Keyword, ACell>> cursor = Cursors.root(Index.none());
		return new SQLDatabase(cursor, Strings.create(name), keyPair, ownerKey,
			Objects.requireNonNull(ownerVerifier), policy, clock);
	}

	/**
	 * Binds a database to its place in a cursor chain, which handles signing and
	 * replication. Connecting creates nothing.
	 *
	 * @param cursor Cursor of the database's state, which may be absent
	 * @param name Database name
	 * @param policy Merge policy, for example {@code RowLWW::merge}
	 * @param clock Clock that stamps writes to this database's tables
	 * @return New SQLDatabase bound to the cursor
	 */
	public static SQLDatabase connect(AForkableCursor<Index<Keyword, ACell>> cursor, AString name,
			BinaryOperator<Index<Keyword, ACell>> policy, Supplier<CVMLong> clock) {
		return new SQLDatabase(cursor, name, null, null, null, policy, clock);
	}

	/**
	 * Attach a node-local index cache to this live binding. Snapshots and forks
	 * inherit its access paths. Only current, committed rows can refresh the cache.
	 * This grants no SQL DDL rights and leaves the database value unchanged.
	 */
	public SQLDatabase withLocalIndexes(LocalIndexes indexes) {
		AForkableCursor<Index<AString, AVector<ACell>>> tables = entry(ConvexDB.KEY_TABLES);
		var live = new SQLSchema(tables.readOnly(), clock);
		return new SQLDatabase(storage, dbName, keyPair, ownerKey, ownerVerifier, policy, clock, readOnly, indexes.bind(live));
	}

	/** Capture the current database value in one read, without signing or publication authority. */
	@Override
	public SQLDatabase snapshot() {
		return rebind(storage.snapshot()).readOnly();
	}

	/**
	 * Creates a forked copy of this database for transaction isolation.
	 * The fork reads from a snapshot at fork time; writes accumulate locally.
	 * Call {@link #sync()} on the fork to merge changes back into the parent.
	 * Discard the fork (don't sync) for rollback.
	 * A read-only binding instead returns a read-only snapshot; its writes and sync
	 * are refused. Discard it to finish the read-only transaction.
	 *
	 * @return Forked SQLDatabase instance
	 */
	public SQLDatabase fork() {
		return rebind(storage.fork());
	}

	/**
	 * Runs once under the local claim on this database. All reads and edits
	 * must use the supplied draft. On a fork, only its working state changes.
	 * @throws Conflict if a write bypassed the claim and invalidated the draft
	 */
	public <R> R transactExclusively(Function<SQLDatabase, R> action) {
		return runTransaction(true, action);
	}

	/** A changed draft depends on the whole database it read. Only optimistic callbacks may retry. */
	@Override
	public <R> R runTransaction(boolean exclusive, Function<? super SQLDatabase, ? extends R> action) {
		Objects.requireNonNull(action);
		// An absent database reads as empty for the attempt. Only a changed commit creates it.
		var target = DefaultCursor.create(storage, Index.none());
		Function<AForkableCursor<Index<Keyword, ACell>>, R> attempt = cursor -> {
			var draft = rebind(cursor);
			R result = action.apply(draft);
			draft.syncChildren();
			return result;
		};
		ThreeWayMerge<Index<Keyword, ACell>> commit = (base, own, other) -> {
			// A reentrant write or a write above the claim can still change the destination.
			if (!Utils.equals(base, other) && !Utils.equals(base, own)) {
				throw new Conflict(rebind(Cursors.root(other).readOnly()).tables());
			}
			return reconciler().merge(base, own, other);
		};
		return exclusive ? Transactions.transactExclusively(target, attempt, commit)
				: Transactions.transact(target, attempt, commit);
	}

	/** The destination as observed by the failed atomic publication, for conflict reporting. */
	public static final class Conflict extends MergeConflictException {
		private static final long serialVersionUID = 1L;
		private final transient DatabaseView destination;

		private Conflict(DatabaseView destination) {
			this.destination = destination;
		}

		public DatabaseView destination() { return destination; }
	}

	/**
	 * Subclasses override this to return their own type, so forks keep their policy
	 * and clock. Read-only bindings remain read-only on replacement storage.
	 */
	@Override
	public SQLDatabase rebind(AForkableCursor<Index<Keyword, ACell>> cursor) {
		return new SQLDatabase(cursor,dbName,keyPair,ownerKey,ownerVerifier,policy,clock,readOnly,local);
	}

	/**
	 * Returns a live read-only binding to this database, without signing authority.
	 * Tables and cursors derived from it cannot write. Forks are read-only snapshots;
	 * rebinding retains the restriction. This does not change other bindings.
	 *
	 * @return Read-only database, or this binding if already read-only
	 */
	public SQLDatabase readOnly() {
		return readOnly ? this : new SQLDatabase(storage,dbName,null,ownerKey,ownerVerifier,policy,clock,true,local);
	}

	/** Returns whether this binding permanently refuses writes. */
	public final boolean isReadOnly() { return readOnly; }

	/** Returns this database's merge policy. */
	public BinaryOperator<Index<Keyword, ACell>> getPolicy() {
		return policy;
	}

	/** Returns the clock that stamps writes to this database's tables. */
	public Supplier<CVMLong> getClock() {
		return clock;
	}

	@Override
	protected Index<Keyword, ACell> requireMap(ACell value) {
		if (value == null) return null;
		Index<Keyword, ACell> state = RT.ensureIndex(value);
		if (state == null) throw new IllegalStateException("Database state must be an index");
		return state;
	}

	@Override
	protected Index<Keyword, ACell> createContainer() {
		return Index.none();
	}

	/**
	 * Returns the table store, a live view for table operations. Construction reads and
	 * writes nothing; a missing database is created only by a changed write.
	 *
	 * @return SQLSchema instance for this database's {@code :tables} section, with its clock
	 */
	public SQLSchema tables() {
		return new SQLSchema(entry(ConvexDB.KEY_TABLES), clock, local);
	}

	/**
	 * Returns a setting from this database's {@code :config} section.
	 *
	 * @param key Setting key
	 * @return Setting value, or null if the setting or the section is absent
	 */
	public ACell getSetting(Keyword key) {
		Index<Keyword, ACell> state = cursor().getOrDefault(null);
		if (state == null || !(state.get(ConvexDB.KEY_CONFIG) instanceof AMap<?, ?> config)) return null;
		return config.get(key);
	}

	/**
	 * Sets or removes a setting in this database's {@code :config} section, keeping the
	 * other settings, and creates the section if absent. The section is written
	 * directly to this database: it is not a table operation, so a fork does not
	 * publish it. How the section merges between replicas is the merge policy's.
	 *
	 * @param key Setting key
	 * @param value Setting value, or null to remove the setting
	 */
	@SuppressWarnings("unchecked")
	public void configure(Keyword key, ACell value) {
		Objects.requireNonNull(key, "Setting key must not be null");
		cursor().updateAndGet(state -> {
			Index<Keyword, ACell> db = (state == null) ? Index.none() : state;
			ACell section = db.get(ConvexDB.KEY_CONFIG);
			AMap<ACell, ACell> config = (AMap<ACell, ACell>) ((section instanceof AMap) ? section : Index.none());
			config = (value == null) ? config.dissoc(key) : config.assoc(key, value);
			return db.assoc(ConvexDB.KEY_CONFIG, config);
		});
	}

	/**
	 * Returns the database name.
	 *
	 * @return Database name
	 */
	public AString getName() {
		return dbName;
	}

	/**
	 * Returns this node's owner key in the OwnerLattice.
	 *
	 * @return Owner key (AccountKey, Address, or AString DID), or null if connected
	 */
	public ACell getOwnerKey() {
		return ownerKey;
	}

	/**
	 * Returns this node's key pair used for signing.
	 *
	 * @return Signing key pair, or null if connected
	 */
	public AKeyPair getKeyPair() {
		return keyPair;
	}

	/**
	 * Returns the rule authorising signers for owners.
	 *
	 * @return Owner verifier, or null for the default rule (account key owners only)
	 */
	public BiPredicate<ACell, AccountKey> getOwnerVerifier() {
		return ownerVerifier;
	}

	/**
	 * Returns this owner's signed database map containing this database.
	 * The signed value is a map of database names to database state. It must pass
	 * {@link #acceptsReplica}, so this node never exports a replica that it would
	 * refuse from a peer.
	 *
	 * <p>Only available in standalone mode (created via {@link #create}).
	 *
	 * @return SignedData wrapping a map of {dbName → database state}
	 * @throws IllegalStateException if no signing key is available (connected mode),
	 *         or the key is not authorised for this node's owner
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	public SignedData<AHashMap<AString, Index<Keyword, ACell>>> getSignedState() {
		if (keyPair == null) throw new IllegalStateException("No signing key (connected mode)");
		AHashMap<AString, Index<Keyword, ACell>> dbMap =
			(AHashMap) Maps.of(dbName, cursor().get());
		SignedData<AHashMap<AString, Index<Keyword, ACell>>> signed = keyPair.signData(dbMap);
		if (!acceptsReplica(ownerKey, signed)) throw new IllegalStateException("Signing key is not authorised for database owner");
		return signed;
	}

	/**
	 * Exports this node's replica as an owner map entry suitable for lattice merge
	 * at the :sql level. Returns a map with a single entry:
	 * this node's owner key → signed({dbName → database state}).
	 *
	 * <p>Only available in standalone mode (created via {@link #create}).
	 *
	 * @return Owner map with this node's signed contribution
	 * @throws IllegalStateException if no signing key is available (connected mode),
	 *         or the key is not authorised for this node's owner
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	public AHashMap<ACell, SignedData<AHashMap<AString, Index<Keyword, ACell>>>> exportReplica() {
		return (AHashMap) Maps.of(ownerKey, getSignedState());
	}

	/**
	 * Merges replicas from a remote owner map into this node's local store.
	 * Each replica must pass {@link #acceptsReplica}; its state for this database
	 * is then merged with this database's policy.
	 *
	 * <p>Only available in standalone mode (created via {@link #create}).
	 *
	 * @param remoteOwnerMap Map of owner-key → signed({dbName → database state}) from remote nodes
	 * @return Number of replicas successfully merged
	 * @throws IllegalStateException if no signing key is available (connected mode)
	 */
	@SuppressWarnings("unchecked")
	public long mergeReplicas(AHashMap<ACell, SignedData<AHashMap<AString, Index<Keyword, ACell>>>> remoteOwnerMap) {
		if (remoteOwnerMap == null || remoteOwnerMap.isEmpty()) return 0;
		if (keyPair == null) throw new IllegalStateException("No signing key (connected mode)");

		long merged = 0;
		for (var entry : remoteOwnerMap.entrySet()) {
			ACell owner = entry.getKey();
			if (ownerKey.equals(owner)) continue; // skip self
			// Foreign entries stay untyped until the replica is accepted
			ACell replica = entry.getValue();
			if (!(replica instanceof SignedData<?> signed) || !acceptsReplica(owner, signed)) continue;
			if (!(signed.getValue() instanceof AHashMap<?, ?> dbMap)) continue;
			if (!(dbMap.get(dbName) instanceof Index<?, ?> remoteState)) continue;
			cursor().updateAndGet(own -> mergeValues(own, (Index<Keyword, ACell>) remoteState));
			merged++;
		}
		return merged;
	}

	/**
	 * Whether a replica is accepted from an owner, applied to incoming replicas and to
	 * this node's own export. Its signer must be authorised for the owner and its
	 * signature must verify. The owner verifier, if supplied, decides who is authorised.
	 * Otherwise an owner that denotes an account key directly (AccountKey,
	 * {@code did:key}) must be that signer, and any other owner is refused (see
	 * {@link LatticeContext#verifyOwner(ACell, AccountKey, BiPredicate)}). Override to
	 * apply another ownership rule or to replicate selectively.
	 *
	 * @param owner Owner identity the replica was published under
	 * @param replica Signed replica
	 * @return true if the replica may be merged
	 */
	protected boolean acceptsReplica(ACell owner, SignedData<?> replica) {
		return owner != null && LatticeContext.verifyOwner(owner, replica.getAccountKey(), ownerVerifier)
			&& replica.checkSignature();
	}

	/**
	 * Merges two states of this database with its policy, a pure function that reads
	 * and writes no state.
	 *
	 * @param own Established database state; null if absent
	 * @param other Database state to merge in, of any type; null if absent. A value that
	 *        is not an index is not merged.
	 * @return Merged database state
	 */
	@SuppressWarnings("unchecked")
	public Index<Keyword, ACell> mergeValues(Index<Keyword, ACell> own, ACell other) {
		if (other != null && !(other instanceof Index)) return own;
		return policy.apply(own, (Index<Keyword, ACell>) other);
	}

	@Override
	public Index<Keyword, ACell> merge(ACell incoming) {
		return cursor().updateAndGet(own -> mergeValues(own, incoming));
	}

	/**
	 * Reconciles this database's draft with the destination using its policy, and
	 * publishes the tables. Table operations change only the tables, so the
	 * destination's other sections are kept as they are, including the removal of one
	 * still present in the draft's stale snapshot.
	 */
	@Override
	protected Index<Keyword, ACell> reconcile(Index<Keyword, ACell> own, Index<Keyword, ACell> other) {
		var merged = mergeValues(own, other);
		if (other == null) return merged;
		ACell tables = (merged == null) ? null : merged.get(ConvexDB.KEY_TABLES);
		return (tables == null) ? other : other.assoc(ConvexDB.KEY_TABLES, tables);
	}

	/**
	 * Lifts a delivery below this database to a database state holding only what was
	 * delivered, and merges it with the policy. The {@code :tables} key is matched as
	 * the index matches keys.
	 */
	@Override
	protected Index<Keyword, ACell> mergeAtPath(ACell value, ACell... path) {
		if (!(path[0] instanceof ABlobLike<?> key) || !ConvexDB.KEY_TABLES.toBlob().equals(key.toBlob())) {
			return cursor().getOrDefault(null); // other sections are not delivered
		}
		ACell tables = value;
		if (path.length > 1) {
			// A path naming nothing in a table store carries nothing to merge
			if (!(path[1] instanceof AString name) || !isEntryPath(path)) return cursor().getOrDefault(null);
			ACell entry = (path.length == 2) ? value : rowsEntry(value, path);
			if (entry == null) return cursor().getOrDefault(null);
			tables = Index.of(name, entry);
		}
		Index<Keyword, ACell> incoming = Index.of(ConvexDB.KEY_TABLES, tables);
		return cursor().updateAndGet(own -> mergeValues(own, incoming));
	}

	/** Whether a path below {@code :tables} names an entry, its rows ({@code 1}) or one row. */
	private static boolean isEntryPath(ACell[] path) {
		if (path.length == 2) return true;
		if (path.length > 4 || !(path[2] instanceof CVMLong pos) || pos.longValue() != SQLTable.POS_ROWS) return false;
		return path.length == 3 || path[3] instanceof ABlobLike;
	}

	/** Delivered rows as an entry without a ctime, or null when the value is not rows. */
	@SuppressWarnings("unchecked")
	private static AVector<ACell> rowsEntry(ACell value, ACell[] path) {
		Index<ABlob, AVector<ACell>> rows;
		if (path.length == 3) {
			if (!(value instanceof Index)) return null;
			rows = (Index<ABlob, AVector<ACell>>) value;
		} else {
			if (!(value instanceof AVector)) return null;
			rows = Index.of(((ABlobLike<?>) path[3]).toBlob(), (AVector<ACell>) value);
		}
		return Vectors.of(null, rows, null, CVMLong.create(SQLTable.computeLiveCount(rows)));
	}
}
