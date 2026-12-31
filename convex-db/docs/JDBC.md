# Convex DB JDBC Driver Design

## Overview

The Convex DB JDBC driver provides standard SQL access to lattice-backed tables
within a single JVM. It is a **local, in-process driver** — there is no network
protocol between the JDBC client and the database. All data access goes through
the lattice cursor chain in shared memory.

For remote SQL access, use the PostgreSQL wire protocol server (`PgServer`).

## Architecture

```
Application Code
    │
    ├── Lattice API (direct)     ── ConvexDB → SQLDatabase → SQLSchema → SQLTable
    │                                   │
    ├── JDBC (local, in-process) ── ConvexDriver → Calcite → ConvexSchema ──┘
    │                                                                   (same cursor)
    └── PostgreSQL wire protocol ── PgServer → Calcite → ConvexSchema ──┘
                (remote)
```

All three access methods share the same underlying cursor chain. Writes via JDBC
are immediately visible to the lattice API and vice versa.

## Custom database views

Use [DatabaseView](LATTICE-DB-ARCHITECTURE.md#reading-a-database-component)
to query a component directly, without registering it or creating a standard
database. For example, given a `DatabaseView labels` exposing a table named
`LABELS` with columns `ID` and `LABEL`, the following opens a read-only connection.

```java
try (var c = ConvexDriver.connectView("CUSTOM", labels);
     var s = c.createStatement();
     var rows = s.executeQuery("SELECT label FROM labels WHERE id = 2")) {
    while (rows.next()) System.out.println(rows.getString(1));
}
```

Unquoted identifiers fold to upper case on this connection. SQL writes are
refused with SQLSTATE `25006`. A `DatabaseView.Forkable` can supply a fixed
snapshot for a manual JDBC transaction. Other views leave the transaction
scope to the application and reject manual mode with `0A000`.

For a join, mount the same view on an existing Convex JDBC connection.
Here `main` is a standard `SQLDatabase` containing an `ORDERS` table.

```java
try (var c = ConvexDriver.connect(main); var s = c.createStatement()) {
    var root = c.unwrap(org.apache.calcite.jdbc.CalciteConnection.class).getRootSchema();
    root.add("CUSTOM", new ConvexSchema(labels, "CUSTOM"));
    try (var rows = s.executeQuery(
            "SELECT l.label, o.amount FROM orders o JOIN custom.labels l ON o.id = l.id")) {
        while (rows.next()) System.out.println(rows.getString(1));
    }
}
```

Use the same name for the mount and its `ConvexSchema`. A view mounted this
way stays read-only on a writable connection. A transaction on the standard database
forks only that database. Joining independent components gives no guarantee
of an atomic snapshot across them.

### Querying Convex KV

`convex.db.lattice.KVDatabaseView` exposes a `LatticeKV` (including
`KVDatabase.kv()`) as a read-only `ENTRIES` table. Use it on its own or mount
it with `new ConvexSchema(view, "KV")` as above to join with standard tables.

```java
var view = new KVDatabaseView(kv);
try (var c = ConvexDriver.connectView("KV", view);
     var p = c.prepareStatement(
         "SELECT entry_type, item_value FROM entries WHERE key_name = ?")) {
    p.setString(1, "visits");
    try (var r = p.executeQuery()) {
        if (r.next()) System.out.println(r.getObject("ITEM_VALUE"));
    }
}
```

Each table opening takes a snapshot of the store and its expiry clock. Prepared
queries see fresh state on execution. Pass `kv.snapshot()` to the constructor
to hold the same state and time across multiple reads. Expired and deleted keys
are absent. A live nil value has a row with a SQL null.

| Column | Meaning |
| --- | --- |
| `KEY_NAME` | String primary key, with point lookup |
| `ENTRY_TYPE` | `value`, `counter`, `hash`, `set`, `zset` or `list` |
| `ITEM_VALUE` | Dynamic (`ANY`). Use JDBC `getObject`. Counters expose their total, hashes their live fields, sets their live members, sorted sets their members in score order and lists their ordered contents. |
| `UPDATED_AT` | Entry update timestamp in milliseconds |
| `EXPIRES_AT` | Expiry timestamp in milliseconds, null for no expiry |

Use native KV operations for writes and for details such as sorted-set scores.
The view leaves [KV replication and merge rules](https://docs.convex.world/docs/cad/kv_database) unchanged.

### Application-owned writes

To grant `INSERT`, `UPDATE` and `DELETE`, pass a
[`DatabaseWriter`](../src/main/java/convex/db/calcite/DatabaseWriter.java)
alongside the view. Both must refer to the same working state.

```java
try (var c = ConvexDriver.connectView("APP", view, writer);
     var s = c.createStatement()) {
    int moved = s.executeUpdate("UPDATE items SET item = 3 WHERE owner = 1 AND item = 2");
}
```

For an additional schema use `new ConvexSchema(view, writer, "APP")`.
Custom mounts can override `ConvexSchema.getConvexTable(name)` to supply a
table adapter for both planning and execution. For example, a table can expose
Calcite's `InitializerExpressionFactory` through `unwrap` to define a stored
generated column. Include any change to those rules in the binding identity.

The writer grants no DDL privileges. The application owns its transaction
unless the mount opts into [JDBC transactions](#table-ddl-and-catalogue-transactions).
Closing the connection never publishes an application's enclosing fork.

When the same object supplies the view and a `DatabaseWriter.Transactional`
grant, Calcite calls `executeStatement` so the writer can evaluate the SQL
input once on its own draft. The [pluggable catalogue](LATTICE-DB-ARCHITECTURE.md#pluggable-table-catalogue)
uses this contract.

For other writers Calcite calls `writer.apply(table, binding, changes)` once per statement,
including when no rows matched. The immutable list holds complete typed CVM
rows before and after each change. INSERT omits the before row and DELETE
omits the after row. UPDATE includes every assigned column's zero-based
ordinal, even for `SET item = item`. In this example the writer can use both
`owner` and `item` to locate the original row and check the new key.

The writer must validate the binding, authority and constraints in its own
atomic operation. Apply the whole list or leave the working state unchanged.
The memory cost is proportional to the statement's affected rows. A JDBC
batch of separate statements still has separate calls.

#### Retrying an application transaction

Keep the view and writer on the same private draft from the first read through
the last write. Include every table the decision depends on in the snapshot.
Finish consuming results before switching drafts. Only the application can
decide whether to publish the draft.

For example, an application might count an owner's items and label them
according to that count. If another writer adds an item, applying the old
list of row changes misses the new item and uses the wrong label. The list
contains the effects of one execution. It cannot repeat the count or evaluate
the predicate again.

If the writer signals a serialization failure with SQLSTATE `40001`, JDBC
passes it back without retrying. If the application refuses publication after
SQL succeeds, it handles that conflict itself. In either case, discard the
failed draft. To retry, start with a fresh snapshot and repeat the reads,
decision and writes. Prepared statements can be reused across attempts with
equal table bindings. Between attempts, replace the mount with a
`ConvexSchema` over the new view and writer, or have both resolve the same
current draft.

[DatabaseWriterTest](../src/test/java/convex/db/calcite/DatabaseWriterTest.java)
demonstrates both failures and an explicit retry with a composite-key table.

### Multiple schemas

`MultiSchemaDatabase.create()` starts with an empty `PUBLIC` schema. Each
schema is a [table catalogue](LATTICE-DB-ARCHITECTURE.md#pluggable-table-catalogue)
with its own table and index names. For example, these two tables and their
rows commit together.

```java
var db = MultiSchemaDatabase.create();
try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
    c.setAutoCommit(false);
    s.execute("CREATE SCHEMA audit");
    s.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, label VARCHAR(32))");
    s.execute("CREATE TABLE audit.items (id INTEGER PRIMARY KEY, label VARCHAR(32))");
    s.executeUpdate("INSERT INTO items VALUES (1, 'red')");
    s.executeUpdate("INSERT INTO audit.items SELECT * FROM public.items");
    c.commit();
}
```

Use `ConvexDriver.connect("AUDIT", db)` or `c.setSchema("AUDIT")` to choose
the default schema. Unquoted SQL names fold to upper case. Pass the stored
spelling to JDBC. `SELECT CURRENT_SCHEMA` reads the session setting on
execution. Qualify a table with its schema to use another namespace.
`CREATE SCHEMA [IF NOT EXISTS]` creates an empty schema. `DROP SCHEMA [IF EXISTS]`
requires an empty schema and reports `2BP01` if it contains tables.

Every SELECT captures one root for all schemas. A write such as
`INSERT INTO audit.items SELECT * FROM public.items` reads from the same
draft that receives its changes. In manual mode, switching schemas leaves
the transaction in place. A competing commit to the root can cause
`40001` even if it touched a different schema. Roll back and repeat the
whole decision. For a fixed read-only connection, pass `db.snapshot()`.

This is an opt-in embedded JDBC API. Existing JDBC URLs and single-schema
connections keep their storage formats. Independently mounted views outside
the catalogue have separate read scopes and cannot receive writes in its
manual transaction.

### Catalogue discovery

Use JDBC `DatabaseMetaData.getPrimaryKeys` and `getIndexInfo` with the stored
schema and table names. Pass a null schema to include all visible schemas.
Read `KEY_SEQ` for primary-key order because JDBC returns those rows by
column name. The index metadata uses one-based `ORDINAL_POSITION` and
reports directions as `A`, `D` or null for an unspecified order.

The read-only `INFORMATION_SCHEMA` describes application objects visible
to the executing statement, including changes in its own transaction.
JDBC classifies these views as system tables. The supported views are
`SCHEMATA`, `TABLES`, `COLUMNS`, `TABLE_CONSTRAINTS`, `KEY_COLUMN_USAGE`
and a Convex extension, `INDEXES`. Constraint views cover primary keys.
Each unnamed primary key has the display name `<table>_pkey`. Unique
secondary indexes appear in `INDEXES`.

```sql
SELECT index_name, is_unique, column_name, ordinal_position, sort_order
FROM information_schema.indexes
WHERE table_schema = 'AUDIT' AND table_name = 'ITEMS'
ORDER BY index_name, ordinal_position
```

A custom `TableView` inherits primary-key metadata from its binding.
Override `indexes()` to report all visible indexes, including the primary
key. Use zero-based column ordinals in declared key order. Leave out any
extra columns used internally to distinguish rows. This metadata can
change independently of the logical binding and of the access paths
available to the current query.

### Custom catalogue views

Extend `convex.db.calcite.CatalogSchema` to provide a read-only view of
the application's own metadata. Mount it once per connection before
preparing client SQL. This example uses an upper-case connection.

```java
class Inventory extends CatalogSchema {
    Inventory() {
        super(false);
        add("stock", "location item column_count:INTEGER", (metadata, rows) -> {
            for (var table : metadata.relations(null, null)) {
                rows.add(new Object[]{table.schema(), table.name(),
                    table.table().getBinding().columnNames().length});
            }
        });
    }
}
new Inventory().mount(connection, "inventory");
```

Query `SELECT * FROM inventory.stock`. The constructor flag selects
lower-case identifiers when true. Fields default to `VARCHAR`. The
overload taking a Calcite `ScannableTable` adapts an existing view.
Override `implicit()` to include the catalogue in unqualified lookup.
Mounting over an existing schema fails with SQLSTATE `42P06`.

`CatalogMetadata` follows the executing statement's read scope, including
the current transaction and each provider's `forQuery()` contract.
Use `projection(MyDescription.class, MyDescription::new)` to share an
immutable derived description across views in one SELECT. A scalar
function registered with `function(...)` receives the current Calcite
`DataContext` as its first Java argument. Calcite evaluates these functions
at execution time, even with no SQL arguments or only constant arguments.
Reusing a prepared statement can therefore return a different value on
each execution. A function may run more than once per statement. Use
`CatalogMetadata.of(context)` to access that same description. No catalogue
entries are persisted.

For custom application tables, the optional fifth argument of
`SchemaCatalog.Mount` is a `TableFactory`. Construct the `ConvexTable`
against the supplied schema and stored table name. This allows a provider
to expose Calcite metadata such as an `InitializerExpressionFactory` for
generated columns. Return the factory on snapshot and fork mounts too.
Include changes to generated-column semantics in the logical binding.
For `INSERT INTO t VALUES (?, ...)` without a column list, JDBC parameters
follow the insertable columns in table order. Omit generated columns from
each row. Calcite uses the factory's column strategies to infer parameter
types and rejects attempts to supply generated values directly.
The factory grants no additional writes or DDL.

### Schema search paths

For ordered lookup across schemas on a JDBC connection, use
`c.unwrap(ConvexConnection.class).setSearchPath(List.of("AUDIT", "PUBLIC"))`.
Pass stored names. The path applies to newly prepared SQL. JDBC
`getSchema()` still reports the single default. Calling `setSchema` clears
the path. A prepared JDBC statement keeps its resolved table names.

Each unqualified table resolves independently in path order. Missing schemas
are skipped. `CURRENT_SCHEMA` and `CREATE TABLE` use the first existing
schema. An empty path requires qualified application table names and
`CURRENT_SCHEMA` returns null. Specify the schema for `DROP INDEX` if a
custom provider does not expose its secondary indexes for discovery.

### Table DDL and catalogue transactions

When connections share a standard `SQLDatabase`, concurrent `CREATE TABLE`
statements for the same name have one winner. Other creators receive a
duplicate table error or, with `IF NOT EXISTS`, succeed without changing
the existing definition or rows.

Use `ConvexDriver.connect(name, db)` for full access to a writable
[`DatabaseComponent`](LATTICE-DB-ARCHITECTURE.md#pluggable-table-catalogue).
This example publishes the table, index and first row together.

```java
var db = DatabaseComponent.create();
try (var c = ConvexDriver.connect("SHOP", db); var s = c.createStatement()) {
    c.setAutoCommit(false);
    s.execute("CREATE TABLE items (label VARCHAR(32), itemid INTEGER, nodeid INTEGER, "
            + "PRIMARY KEY (nodeid, itemid))");
    s.execute("CREATE INDEX by_label ON items (label)");
    s.executeUpdate("INSERT INTO items VALUES ('red', 1, 42)");
    c.commit();
}
```

The default B-tree provider supports `CREATE TABLE [IF NOT EXISTS]` and
`DROP TABLE [IF EXISTS]`. Declare a key on a column (`id INTEGER PRIMARY KEY`)
or list columns in key order as above. Omitting it selects the first column.
Key columns must be non-null and have an SQL order supported by the provider
(integer, character, boolean, binary, date or timestamp). The provider
rejects non-key `NOT NULL`, column expressions and other table constraints
with `0A000`. Use `CREATE UNIQUE INDEX` for additional uniqueness constraints.
Standard CAD 039 tables retain their first-column key. They reject unsupported
constraints and column expressions with `0A000`, including a non-key
`NOT NULL` or a table-level `UNIQUE` constraint.

For narrower access, use `connectView(name, view, writer, indexes, tables)`
or `new ConvexSchema(view, writer, indexes, tables, name)`. A null argument
withholds that grant. [TableDdl](../src/main/java/convex/db/calcite/TableDdl.java)
receives resolved names, typed columns, key ordinals and existence flags.
The provider owns authorization and atomic catalogue changes.

The native `DatabaseComponent` and `MultiSchemaDatabase` work directly with
`ConvexDriver.connect`. For explicit grants, use one `SqlDatabaseAdapter`
in the view and each granted position, for example
`var sql = new SqlDatabaseAdapter(db)` followed by
`ConvexDriver.connectView("SHOP", sql, sql, null, null)` for reads and row
writes. This replaces passing the native component as a writer or DDL grant.
Use `new SqlSchemaCatalog(multi)` where an explicit `SchemaCatalog` is needed.

Custom native table providers supply reads without SQL hooks. Move any
`apply`, `createIndex` and `dropIndex` hooks to a
[SqlTableAdapter](../src/main/java/convex/db/calcite/SqlTableAdapter.java)
whose `provider()` returns the registered provider instance. Supply it to
`new SqlDatabaseAdapter(db, adapter)` or `new SqlSchemaCatalog(multi, adapter)`.
Adapters receive native handles on private drafts. Registration follows SQL
forks and stays local to the mount. Missing row or index operations report
`0A000`. SQL table creation defaults to B-trees.

Manual mode requires a `DatabaseView.Forkable` that also supplies every
granted write capability on the same object. The fork retains those grants.
Commit publishes only into its immediate parent. If the parent is an
application draft, the application still controls publication and persistence.
Rollback and close discard pending changes. If both the catalogue draft
and its parent changed, commit can fail with `40001`. Roll back and retry
the whole decision against the fresh snapshot.

### Local indexes on standard tables

Use [LocalIndexes](LATTICE-DB-ARCHITECTURE.md#local-indexes-on-replicated-tables)
to configure secondary indexes in the application, then pass the resulting
`SQLDatabase` binding to `ConvexDriver.connect`. Calcite can use them for
equality, range and ordered queries, including on a read-only replica.
Administration stays with the application. Standard tables do not grant SQL
`CREATE INDEX` or `DROP INDEX` through this API.

### Index DDL on custom schemas

Grant [IndexDdl](../src/main/java/convex/db/calcite/IndexDdl.java) separately
from row writes. For example, given a [BTreeTable](LATTICE-DB-ARCHITECTURE.md#experimental-b-tree-table)
called `table` with columns `RA` and `REGNO`, this connection can change
indexes and query rows. The null writer withholds `INSERT`, `UPDATE` and `DELETE`.

```java
var schema = new BTreeDatabaseView(Map.of("LE", table));
try (var connection = ConvexDriver.connectView("APP", schema, null, schema);
     var statement = connection.createStatement()) {
    statement.execute("CREATE INDEX IF NOT EXISTS le_ra_regno ON app.le (ra, regno)");
    statement.execute("DROP INDEX IF EXISTS app.le_ra_regno");
}
```

For both grants, pass `schema` in place of the null writer. To mount another
schema on an existing connection use `new ConvexSchema(view, writer, indexes, name)`.
Each grant is optional. Passing a writer alone gives no index privileges,
even when the same Java object implements both interfaces.

```sql
CREATE [UNIQUE] INDEX [IF NOT EXISTS] name ON [schema.]table
    (column [ASC | DESC], ...)
DROP INDEX [IF EXISTS] [schema.]name
```

Names follow the connection's identifier policy. Calcite passes resolved
table and column names, the expected logical binding, key order, uniqueness
and existence flags to the schema provider. Index names belong to the
schema. The provider checks authority and binding against its current draft,
backfills existing rows, and commits the catalogue and index together.
It can reject an unsupported specification with SQLSTATE `0A000`. Its
`SQLException` SQLSTATE reaches JDBC. The application controls publication.
Calcite can execute DDL at prepare time.

Index availability can change while a prepared query is reused. Keep it
out of the logical binding and choose access paths on the execution snapshot.
An implementation of `TableView.Indexed` may decline a lookup, for example
when an index covers only some of the visible owners. Return false before
visiting any rows and Calcite will scan. A composite primary key is fine.
See [IndexDdlTest](../src/test/java/convex/db/calcite/IndexDdlTest.java)
for an independent provider.

For [ranges and ordered pages](LATTICE-DB-ARCHITECTURE.md#ranges-and-ordered-pages),
implement `TableView.Scannable`. A prepared SELECT first tries its cached plan.
If a provider declines a planned range or order before the result opens, the
adapter lets Calcite replan once with the same parameters and read scope,
then caches the replacement. A second refusal, a refusal during lazy fetching
or a changed default schema uses a local scan with the required filter, sort
and page. Writes, binding errors and other execution errors are never retried
by this mechanism.

### Simple key lookups

Calcite validates SQL, resolves names and derives result types. For a simple
equality lookup with one selective index path, Convex can construct the
executable probe directly. More complex queries and competing alternatives
go through Calcite's cost-based planner.

For repeated ad hoc queries such as `SELECT label FROM items WHERE id = 42`,
the connection can reuse a parameterised plan when only the integer primary
key literal changes. Each execution reads the current transaction and checks
the table binding. A binding failure before the result opens discards the
cached plan and retries the original SQL once. This retry applies only to
ad hoc reads. Explicit JDBC prepared statements keep their original result
metadata and report binding changes to the caller.

For hot queries, use a `PreparedStatement` and bind the key explicitly.
This also avoids parsing SQL on each call.

## URL Format

Follows standard JDBC conventions (H2, Derby, HSQLDB style):

```
jdbc:convex:mem:<dbName>                   — named in-memory database
jdbc:convex:file:<path>                    — persistent (Etch-backed)
jdbc:convex:<dbName>                       — shorthand for mem:<dbName>
jdbc:convex:database=<dbName>              — registered database
```

Parameters are appended with semicolons:

```
jdbc:convex:file:/data/store.etch;database=market
```

| Mode | URL | Description |
|------|-----|-------------|
| In-memory (named) | `jdbc:convex:mem:market` | Named in-memory database, shared across connections with the same name |
| In-memory (shorthand) | `jdbc:convex:market` | Same as `mem:market` |
| Persistent (file) | `jdbc:convex:file:/data/market.etch` | Etch-backed, survives JVM restart |
| Persistent (relative) | `jdbc:convex:file:data/market.etch` | Relative to working directory |
| Registered | `jdbc:convex:database=market` | The `ConvexDB` registered as `market` (see [Registered Databases](#registered-databases)), otherwise as `mem:market` |

| Parameter | Default | Description |
|-----------|---------|-------------|
| `database` | file stem or instance name | Database within the instance (see [One ConvexDB, Many Databases](#one-convexdb-many-databases)) |

This is the only parameter: a URL with any other is refused, and other connection
properties are ignored. Calcite's own connection properties are set by the driver
alone. How SQL names resolve is the database's own setting, not the connection's:
the driver applies the database's identifier policy when a connection opens (see
[Identifier Case](../README.md#identifier-case)).

### Database Identification

The URL uniquely identifies the database — no separate registration step needed.

- **`mem:` databases** are identified by name. Two connections to `jdbc:convex:mem:market`
  share the same cursor chain and see each other's writes immediately.
- **`file:` databases** are identified by canonical file path. Two connections to the
  same Etch file share the same cursor chain.

This follows the same conventions as H2 (`jdbc:h2:mem:test`, `jdbc:h2:~/test`)
and HSQLDB (`jdbc:hsqldb:mem:test`, `jdbc:hsqldb:file:~/test`).

## Connection Model

### How It Works

The driver maintains an internal map of open database instances, keyed by
canonical identifier (name for `mem:`, absolute file path for `file:`).

```
DriverManager.getConnection("jdbc:convex:mem:market")
    │
    ├── Driver parses URL → mode=mem, name="market"
    ├── Looks up "mem:market" in open instances map
    │     ├── Found → return new Connection on existing cursor chain
    │     └── Not found → create ConvexDB + cursor, store in map, return Connection
    │
    └── Connection wraps Calcite + ConvexSchema backed by the cursor chain
```

For `file:` mode, the driver also manages the `EtchStore` and `NodeServer`
lifecycle:

```
DriverManager.getConnection("jdbc:convex:file:/data/market.etch")
    │
    ├── Driver parses URL → mode=file, path="/data/market.etch"
    ├── Canonicalises path → absolute path as key
    ├── Looks up in open instances map
    │     ├── Found → return new Connection on existing cursor/store
    │     └── Not found:
    │           ├── EtchStore.create(file)          — opens or creates Etch file
    │           ├── LatticeHost.open(ConvexDB.EMPTY, store)
    │           │                                   — restores the retained root
    │           ├── host.addApplication(new ConvexDB(host.cursor(), RowLWW::merge))
    │           │                                   — the ConvexDB the driver keeps
    │           ├── new NodeServer<>(host), server.launch()
    │           └── Store in map, add a shutdown hook to save, return Connection
    │
    └── Connection wraps Calcite + ConvexSchema backed by the cursor chain
```

### One ConvexDB, Many Databases

A `ConvexDB` instance wraps a single lattice cursor at the database-map level.
It can host multiple named databases within that cursor:

```java
ConvexDB cdb = ConvexDB.create(RowLWW::merge);
SQLDatabase db1 = cdb.database("market");    // cursor path: /market/:tables/...
SQLDatabase db2 = cdb.database("analytics"); // cursor path: /analytics/:tables/...
```

Each `database()` call navigates the cursor tree — it does not create a copy, and
creates no state until the first write. Every database merges with the policy the
`ConvexDB` was given; the driver's `mem:` and `file:` instances use the per-row
last-write-wins policy, `RowLWW::merge`, which also reconciles concurrent
transactions.

In the URL, a `ConvexDB` maps to the store/instance, and the database name
selects which path within the cursor tree:

```
jdbc:convex:file:/data/store.etch;database=market
```

If no `database` parameter is given, the driver uses a default database name
(the filename stem for `file:` mode, or the instance name for `mem:` mode).

### Direct API (No DriverManager)

Code that already holds a `ConvexDB` instance can get a Connection directly,
without a URL or registration:

```java
Connection conn = cdb.getConnection("market");
```

This is the preferred API when you manage the `NodeServer` lifecycle yourself.
The connection is bound to that database alone: no URL reaches it, the driver's
instances are untouched, and the name may be any string.

### Registered Databases

`cdb.register("mydb")` makes a `ConvexDB` reachable by name, at
`jdbc:convex:database=mydb`, until `cdb.unregister("mydb")`. A name that is not
registered connects to the in-memory instance of that name instead.

```java
cdb.register("mydb");
Connection conn = DriverManager.getConnection("jdbc:convex:database=mydb");
```

`PgServer` connects this way unless it is given a connection supplier.

## Read-only access

An embedder can hand out a live connection with a permanent read-only restriction:

```java
try (Connection reader = cdb.getReadOnlyConnection("market")) {
    // Queries see the current database; this connection cannot write it.
}
```

For code holding one `SQLDatabase`, the equivalent is
`ConvexDriver.connect(database.readOnly())`. The read-only component has no signing
key, and its tables and cursors refuse writes. Its forks are read-only snapshots;
rebinding keeps the restriction. Other bindings to the same database may still write.

Outside an explicit transaction, queries use the live database. With
`setAutoCommit(false)`, queries use a snapshot until commit or rollback. Finishing
a read-only transaction discards that snapshot; it does not merge or checkpoint.
If manual-commit mode remains enabled, a fresh snapshot starts immediately.
Closing a read-only connection does not request a checkpoint either.
Switching a previously writable file connection to read-only does not cancel its
existing save obligation: earlier write attempts still cause commit or close to
checkpoint. This includes partially failed writes.

An ordinary writable connection can temporarily call `setReadOnly(true)` and
later `setReadOnly(false)`. Changes of mode during an explicit transaction are
refused with `25001`. A permanently restricted connection refuses
`setReadOnly(false)` with `25006`; the JDBC setting cannot increase its authority.

The SQL layer rejects DML and DDL with `25006` before evaluation or mutation,
including writes that would affect no rows. Prepared writes are checked again
when executed, and queued batches cannot bypass a later mode change. DDL is also
checked before preparation, since Calcite can execute it there. Independently of
read-only mode, `executeQuery` refuses non-query statements with `07000` before
execution. `unwrap` exposes supported JDBC interfaces through the same boundary,
not the underlying implementation objects.

For a PostgreSQL server, add `.readOnly(true)` to its builder. This applies to all
connections that server creates, including those from a custom supplier. Such a
supplier must return fresh connections that enforce JDBC read-only mode. An
embedder can instead supply connections from `getReadOnlyConnection` to keep the
restriction permanent even for the Java recipient. This is a local access policy;
it does not change replication or other connections' permissions.

## Usage Examples

### Quick Start (In-Memory)

```java
// Just connect — database is created automatically
Connection conn = DriverManager.getConnection("jdbc:convex:mydb");
Statement stmt = conn.createStatement();
stmt.executeUpdate("CREATE TABLE users (id INTEGER, name VARCHAR)");
stmt.executeUpdate("INSERT INTO users VALUES (1, 'Alice')");
ResultSet rs = stmt.executeQuery("SELECT * FROM users");
```

### Persistent Database

```java
// First run — creates Etch file and database
Connection conn = DriverManager.getConnection("jdbc:convex:file:/data/market.etch");
// ... create tables, insert data ...
conn.close();

// Later — reopens existing data
Connection conn2 = DriverManager.getConnection("jdbc:convex:file:/data/market.etch");
// All previous data is available
```

### Programmatic Setup (Full Control)

For advanced use cases (replication, custom NodeServer config):

```java
EtchStore store = EtchStore.create(new File("/data/market.etch"));
var host = LatticeHost.open(ConvexDB.EMPTY, store);
ConvexDB cdb = host.addApplication(new ConvexDB(host.cursor(), RowLWW::merge));
var server = new NodeServer<>(host, config);
server.launch();

Connection conn = cdb.getConnection("market");
// ... use conn ...

// Shutdown (see convex-peer/docs/SHUTDOWN.md): saves, then closes the server, the host, the store
try (store; host; server) {
    conn.close();
    host.checkpoint();
}
```

### Multiple Databases in One Store

```java
Connection conn = DriverManager.getConnection(
    "jdbc:convex:file:/data/store.etch;database=market");
Connection conn2 = DriverManager.getConnection(
    "jdbc:convex:file:/data/store.etch;database=analytics");
// Both share the same Etch file, different cursor paths
```

## Transaction Support

For a single writer with multiple readers, keep one writer connection and
give each reader its own [read-only connection](#read-only-access). Use a
manual transaction on a reader when several queries must see the same snapshot.

Connections start in auto-commit mode. The standard database and the
[forkable catalogue](#table-ddl-and-catalogue-transactions) report
`Connection.TRANSACTION_REPEATABLE_READ` as its fixed JDBC isolation level.
Each query execution takes one snapshot of each standard database mount
on first access. Table scans, primary key lookups and virtual catalogue
reads within that mount see the same version, even if a writer commits
between scans. Reusing a prepared query takes a fresh snapshot on each
execution. Aliases of the same custom `DatabaseView` object share the result
of `forQuery()`. Separate views have independent snapshots unless the
application binds them to a common snapshot or draft, as in a
[multi-schema database](#multiple-schemas).

Within a manual transaction, reads of that database see its starting snapshot
plus the transaction's own edits, including DDL. On the standard database, concurrent writers can make
decisions from the same snapshot and merge their changes at commit. This can
produce write skew. Requests for any other JDBC level, including
`TRANSACTION_SERIALIZABLE`, fail with SQLSTATE `0A000`.

Mounts without JDBC transaction support report `TRANSACTION_NONE`.
Select a standard database or a forkable mount before entering manual
mode. Switching the default schema changes name resolution, but commit and
rollback renew the transaction on the original database until auto-commit
is restored. Reads from other mounts are independent. Writes outside the
transaction's database fail with `25000`.

Each standard `INSERT`, `UPDATE` and `DELETE` runs once in an exclusive local
transaction on the target database. This includes evaluating the input, such
as the source query of an `INSERT … SELECT`. Readers can continue to use the
published state. Other writers sharing the claim wait. In manual mode the
statement updates only the connection's private draft.

An `UPDATE` preserves dynamic CVM values, including when moving a row.
A new key must be free at the start of the statement, even if another row
would vacate it during the same update. Moving two rows to the same key
also fails. Either violation leaves all rows unchanged and reports `23000`.

A change that bypasses the local claim can still invalidate a statement.
On `40001`, restart the decision on a fresh snapshot. The database's merge
policy still governs outer transaction commits and replica reconciliation.

JDBC transactions use the lattice fork/sync model:

- `setAutoCommit(false)` → opens a private fork or a read-only snapshot
- `commit()` → syncs the fork back, merging with the database's rule
- `rollback()` → discards the fork

Implementation: `ConvexMeta` (in `org.apache.calcite.jdbc` package).

Prepared statements can be reused across transaction boundaries. Each execution
reads and writes the connection's current transaction, including its own writes;
committing or rolling back does not require preparing the statement again. A
changed table schema or format version still invalidates its plan, as specified
by [CAD039](https://docs.convex.world/docs/cad/convex_sql).

## Query Errors

Query failures are reported as `SQLException`, including failures while preparing
a statement or fetching rows with `ResultSet.next()`. The PostgreSQL server
preserves these SQLSTATE codes:

| Condition | SQLSTATE |
|-----------|---------|
| SQL syntax error | `42601` |
| Unknown table or relation | `42P01` |
| Unknown column | `42703` |
| Other validation error | `42000` |
| Division by zero | `22012` |
| Invalid text in a numeric cast | `22P02` |
| Numeric value out of range | `22003` |
| Statement cancelled or out of time | `57014` |

Existing specific codes, such as constraint violations, are preserved. Batch
errors retain their update counts. See [SQL column types](SQL-TYPES.md#errors)
for column conversion and constraint errors.

### Stopping a statement

`Statement.cancel()` stops a statement that another thread is running.
`setQueryTimeout(seconds)` limits how long one can take. It is off by default, and counts from
the start of execution until the last row is fetched. The statement and its connection stay
usable, and a stopped write changes nothing. Cancelling an idle statement does not affect its
next execution.

A statement notices that it should stop as it reads or compares rows. Planning, DDL and the
final step that applies a write run to completion. A query timeout does not stop a recursive
query that reads no table, but `cancel()` does.

A server that runs statements for others can share one flag with the whole connection through
`ConvexConnection.setCancelFlag`. It also stops planning. `PgServer` uses this for
[cancel requests and timeouts](../README.md#running-queries).

[Custom database views](#custom-database-views) are stopped by an exception from the visitor
they pass rows to, so they must let it through.

## Query Pipeline

See [CALCITE.md](CALCITE.md) for the full Calcite adapter architecture.

```
SQL → Calcite Parser → Logical Plan → ConvexConvention operators → ConvexResultConverter → ResultSet
```

Key optimisations:
- **PK filter pushdown**: `WHERE id = ?` → O(log n) Index lookup via `selectByKey()`
- **Plan caching**: PreparedStatements reuse compiled plans across executions, while their tables keep the schema they were planned for. Once a table is dropped or its columns change, executing the statement fails, with a `StalePlanException` as the cause of the `SQLException`: prepare it again
- **No materialisation**: full scans use `forEach` for single-pass O(n) traversal

## Persistence

For `file:` mode databases, the driver saves durably:

- **On connect**: opens (or creates) the Etch file, restoring the retained state
- **On commit**: after each commit, and when auto-commit is switched back on
- **On connection close**: everything committed so far, auto-committed statements
  included; an open transaction is discarded
- **On shutdown**: `ConvexDriver.closeAll()` and a JVM shutdown hook save and close
  every instance

For `mem:` mode, data lives only in the JVM heap. The instance stays in the
driver's map, so later connections to the same name see it, until
`ConvexDriver.closeAll()` or the JVM exits.

## Relationship to PgServer

The PostgreSQL wire protocol server (`PgServer`) provides **remote** SQL access
over TCP using the PostgreSQL client protocol. It reuses the same `ConvexSchema`
and Calcite pipeline as the JDBC driver, but adds:

- Network transport (Netty)
- PG message framing (Parse/Bind/Execute/Describe); Describe answers from the prepared statement's metadata without executing it
- Prepared statements kept for each connection. One whose table changed is prepared again, or, if its rows would now be described differently, fails with SQLSTATE `0A000` until the client prepares it again, as in PostgreSQL
- `pg_catalog` virtual schema for client tool compatibility
- Optional password authentication

Each client connection opens a JDBC connection, by default to
`jdbc:convex:database=<name>` for the server's database, so it shares the cursor
chain of the `ConvexDB` registered under that name.
`PgServer.builder().connectionSupplier(...)` supplies connections another way.

On Convex connections the PostgreSQL server accepts the startup
`search_path` parameter (pgJDBC `currentSchema`), `SHOW search_path`,
`SET [SESSION | LOCAL] search_path TO ...` and `RESET search_path`.
The initial path defaults to the JDBC schema. A session setting survives
commit and rolls back with the transaction. A local setting expires when
the transaction ends. Changing the path causes retained statements to
resolve again on next use, with the same result-type check as a table change.

```sql
SET search_path TO audit, public
```

### PostgreSQL catalogue compatibility

`PgServer` installs `pg_catalog` on Convex connections by default and
searches it first unless the path lists it explicitly. Set
`PgServer.builder().pgCatalog(false)` to disable both the views and their
wire SQL translations. This also leaves the name free for an application
schema. Embedded JDBC uses `INFORMATION_SCHEMA` by default. Code that used
the former nested `"pg_catalog"` can opt in to the connection-wide views
with `PgCatalogSchema.install(connection, "shop")` from
`convex.db.calcite.pgcatalog`. The second argument is the database name
reported by `pg_database`. Use the connection's usual identifier policy.

The PostgreSQL views include `pg_database`, `pg_namespace`, `pg_class`,
`pg_attribute`, `pg_type`, `pg_tables`, `pg_constraint`, `pg_index`,
`pg_indexes` and `pg_am`. The following query lists indexes across schemas.

```sql
SELECT schemaname, tablename, indexname, indexdef
FROM pg_catalog.pg_indexes
ORDER BY schemaname, tablename, indexname
```

The pgJDBC tests cover `getSchemas`, `getTables`, `getColumns`,
`getPrimaryKeys` and `getIndexInfo` through the wire server. The server
translates a subset of PostgreSQL catalogue expressions into Calcite SQL,
including the array expansion used by the driver to recover key positions.
Unsupported queries can return SQL errors. Embedded JDBC uses Calcite syntax.

The views describe Convex objects. Primary keys appear as constraints,
and unique secondary indexes appear as indexes. Virtual OIDs are suitable
for joins within a snapshot and may change after DDL. Owner names and
access methods are display metadata. The application controls access.
`pg_description` and `pg_attrdef` are empty because the shared binding
does not expose comments or default expressions. PostgreSQL roles,
planner statistics and general PostgreSQL dialect support are outside
this discovery interface.
