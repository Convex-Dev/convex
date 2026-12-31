# Convex DB: Component and Cursor Architecture

## Cursor Chain

A SQL database is a tree of lattice cursors. Each component makes its children
over entries of its own value, through its own domain operation, and the first
changed write creates the entry.

```
LatticeHost                         ← persistence and publication policy
  │
  └── ConvexDB                      ← registered application: database name → database
        │
        └── database("mydb")        ← SQLDatabase: :tables → table store, optional :config → settings
              │
              └── tables()          ← SQLSchema: table name → table entry
                    │
                    └── getTable("users") ← SQLTable: schema, rows, ctime, live count, version
```

Each child's cursor is a lightweight view that reads and writes through its
parent's. A `set()` or `updateAndGet()` at any level atomically propagates
up the chain to the root `AtomicReference`. No copies, no extra work — just
`assocIn` on the immutable tree and a `compareAndSet` at the root.

`ConvexDB` takes the cursor of a database map and assumes nothing about where that
lies. Where the databases live is the application's choice: it can root the map at
the host root, under a region of its own or inside another application, and it
registers the `ConvexDB` with its host to receive incoming values. By convention,
an application's own databases live under `:app`; `:sql` is intended for publicly
shared data such as reference tables. The main class keeps the `ConvexDB` it
registers, as the [API summary](#api-summary) shows.

## Component ↔ Cursor Mapping

Each component wraps one cursor in the chain. `ConvexDB`, `SQLDatabase` and
`SQLSchema` hold maps, so they extend `AMapComponent`; `SQLTable` extends
`ALatticeComponent`:

```
LatticeHost   cursor: AHashMap<AString, Index>    hosted root
  └── ConvexDB  cursor: AHashMap<AString, Index>    database map (here the same cursor)
        └── SQLDatabase cursor: Index<Keyword, ACell>   entry for the database name
              └── SQLSchema cursor: Index<AString, AVector> entry for :tables
                    └── SQLTable cursor: AVector<ACell>      entry for the table name
```

`database()`, `tables()` and `table()` each construct the child component over
the parent's own entry view, one level down, passing on the merge policy and
clock. The entry views stay inside their components: an application reaches a
database or a table only through these operations.

Components hold no link to their parent. Constructing one reads and writes nothing:
connecting to a database that does not exist, or reading it, creates no state. The
first changed write creates the database, and the table store within it, through
the parents' entry views.

## Reading a database component

`DatabaseView` and `TableView` in `convex.db.lattice` are the read interfaces
shared by direct clients and Calcite. The standard `SQLSchema` implements
`DatabaseView`. An application can implement it on another lattice component,
or adapt a component it already owns. The component retains its own cursor,
state format, merge policy and transaction scope.

* `getTableNames()` lists visible tables. `getTableView(name)` opens a live
  table by its stored name, returning null for absence. Each returned view
  presents the definition and rows from one consistent state.
* `TableView.Binding` describes the columns in row order using
  `TableView.ColumnType` and optionally declares the primary key by column ordinal.
  A column supplies a logical type name and optional precision and scale.
  The Calcite adapter maps these to `ConvexColumnType`. Providers already
  returning `ConvexColumnType[]` can keep that return type when recompiled.
  Its equality determines when a prepared plan can be reused. Include every
  change that affects how a plan interprets rows. The standard binding uses
  schema and format version as specified by [CAD 039](https://docs.convex.world/docs/cad/convex_sql).
* `forEachRow` visits visible rows as vectors of cells. A table can omit
  the row estimate and point lookup. Implement `TableView.Keyed` to offer direct
  lookup by logical key. The direct single-column optimization handles
  position zero. A B-tree also exposes `TableView.Indexed` for keys in
  arbitrary column order, including equality prefixes and bounded scans.
* `getRowCount()` supplies a planning estimate. A plain `SELECT COUNT(*)`
  calls `countRows()` on the execution snapshot for an exact answer. Its
  default counts visible rows through `forEachRow` without collecting them.
  A provider can override it when the snapshot already holds an exact count
  with the same visibility and validation rules. The B-tree table uses the
  primary tree's count, so it can answer without visiting the rows.
* `TableView.Indexed` can supply candidates for equality conditions on
  any columns, including `IS NULL`. Calcite tests the full predicate against
  each candidate. Return false without visiting any rows to request a scan.

Calcite resolves the table again on execution and checks the binding before
reading it. Keep caller visibility and transaction state out of the plan.
Scans, lookups and counts must agree for the same view. For a standard database
Calcite uses `SQLDatabase.snapshot()` to capture the mounted database once per
query execution. This shares the immutable database value without copying rows
or taking a writer claim. The snapshot is read-only and holds no signing key.
Custom mounts can override `DatabaseView.forQuery()` to capture a shared
snapshot on first access. The default returns the mount itself. A
`BTreeDatabaseView` pins each table on first access within the query.
Independent table roots have no common snapshot instant.
See [custom JDBC views](JDBC.md#custom-database-views) for mounting examples.

The standard database implements `TransactionalComponent`. Both transaction
forms read an absent database as empty and create it only on a changed commit.
`db.transact(action)` can repeat the entire decision once if the database changed
under a write. Keep external effects out of that callback. The exclusive form
(`db.exclusive().transact(action)` or `db.transactExclusively(action)`)
runs a callback once on a private draft. Use that draft for every read and
write in the decision. An exception discards the draft. An operation on a
database fork publishes only to that fork. The local claim covers writes
through the same boundary. A conflicting edit through a parent or reentrant
writer can still cause `SQLDatabase.Conflict` at publication.

## Planning indexed reads

For a filter over a table scan, Calcite can compare the scan with a
`ConvexIndexScan` for each alternative offered by the table.
Implement `TableView.Indexed.accessPaths(literals, parameters)` to participate.
Both inputs use zero-based column ordinals. A literal null means `IS NULL`.
The parameter set identifies columns with equality constraints whose values
are unknown at planning time. Return one `TableView.AccessPath` per alternative
with a provider-local name, estimated candidate count and total work measured
in rows scanned. Include the work to fetch the matching rows. The default
returns no estimates and keeps the existing execution-time lookup.

For a simple equality filter and column projection, a single inexpensive
path with at most one estimated candidate can run directly after Calcite
validation. The provider must still return all candidates and support a
scan if that path disappears. An estimate never limits the result.

```sql
EXPLAIN PLAN FOR SELECT id FROM items WHERE label = 'Red' AND price = 7
```

Look for `ConvexIndexScan` with `access`, `candidates` and `cost`. The name is
a hint to `tryCandidates(name, equalities, action)` on the executing snapshot.
Recheck availability and the bound values before visiting. Return false to
request a scan when the hint no longer applies. The default delegates to
the existing unnamed method. A regular filter over a scan can still use
an index added after preparation. Neither result ordering nor uniqueness
is inferred from an estimate, so dropping an index cannot invalidate a
sort or change the meaning of a prepared query.

### Ranges and ordered pages

Implement `TableView.Scannable` to offer bounded or ordered paths to Calcite.
`accessPaths(Scan)` receives column equalities, parameterised columns, lower
and upper bounds with inclusivity, and the requested SQL order including
null placement. A null bound denotes an unknown parameter during planning.
All column numbers refer to the original table, even under a projection.

```sql
CREATE INDEX by_label_price ON items (label, price DESC);
EXPLAIN PLAN FOR
SELECT price, id FROM items
WHERE label = 'red' AND price >= 40 AND price < 47 AND id <> 45
ORDER BY price DESC LIMIT 3 OFFSET 1;
```

When Calcite selects `ConvexRangeScan` with this order and page, it can omit
the sort. The B-tree provider seeks both ends of the interval after the
equality prefix. It can traverse the index forwards or backwards when all
remaining sort columns agree on direction relative to the index and on null
placement. Only SQL-defined orders qualify. An application-defined comparator
can still serve equality probes.

At execution `tryScan` must visit every qualifying row once in the requested
order, and may include extra candidates. The visitor rechecks the complete
predicate, skips the offset and returns false once the page is full.
`requestedRows` includes the offset. Estimate the number of keys visited to
find that many matches, accounting for conditions outside the seek bounds.
Stopping at that many candidates could leave the page short when the filter
rejects some. If the path or order is unavailable
on the execution snapshot, return false before the first visit.

### Indexed joins

For a small set of orders and a large product catalogue, Calcite can
choose one lookup per order. Check the plan for `ConvexIndexJoin`, the
table it probes and the chosen `access` path.

```sql
EXPLAIN PLAN FOR
SELECT o.id, p.label
FROM orders o LEFT JOIN products p ON o.product_id = p.id
WHERE o.id = 42;
```

`TableView.Indexed` providers receive join key ordinals as unknown
parameters in `accessPaths`. The cost represents a single probe. At
execution, `tryCandidates` receives actual values from the driving row.
The join rechecks all conditions, so prefix matches and coarser index
comparators are safe. A `TableView.Keyed` provider can also participate
when equalities supply the complete declared primary key.

Either side of an inner join may provide the index. A left or right outer
join probes the side that can be missing. Semi and anti joins can probe
the right side. Full outer joins and broad scans retain the existing
alternatives. A prepared query can replan or scan the same snapshot if
the provider can no longer supply its index.

### Hash and ordered merge joins

When a query joins much of both tables, use `EXPLAIN PLAN FOR` to see
which alternative Calcite chooses. The hash and merge operators support
inner, outer, semi and anti joins with one or more equality keys. They
check the full SQL condition, including additional predicates and the
difference between `=` and `IS NOT DISTINCT FROM` for nulls.

* `ConvexHashJoin` compares the cost of building on each input. The
  selected side must fit in memory. The temporary Java hash table keeps
  duplicate rows and belongs to one execution. It has no disk spill or
  persistent state.
* `ConvexOrderedMergeJoin` reads two compatible scans in key order. It
  buffers the current group of equal keys on the right. A simple `LIMIT`
  can stop the traversal early. Other operators and the JDBC result
  boundary can still materialise rows.
* `ConvexMergeJoin` can sort inputs when a compatible order is unavailable.

An ordered provider can implement `TableView.Scannable.orderedRows` to
return the cost and a repeatable iterable over the execution snapshot.
Planning inspects the cost without opening an iterator. An empty order
allows any traversal, including streaming a hash join input. Otherwise
the provider must meet the entire order, including null placement, or
return null. The B-tree provider can reverse a matching index and can
supply a projection from a secondary key and its primary key suffix.
No index or iterator is pinned by a prepared statement.

### Exact index ranges

An ordered provider can optionally implement `Scannable.exactRange`.
Return a `TableView.Range` only when the bound conditions, row visibility
and requested order are guaranteed on this snapshot. Return null to decline.
The range reports an exact count and visits projected rows from a match
offset. Its count includes all matches regardless of the requested page size.
When `nonNullColumn` is non-negative, exclude nulls in that column as well.

For example, with the index on `(label, price DESC)` above and an `id`
primary key, these queries can use the tree's cumulative counts and keys.

```sql
SELECT COUNT(*), MIN(price), MAX(price) FROM items
WHERE label = 'red' AND price >= 40;

SELECT EXISTS (SELECT 1 FROM items WHERE label = 'red' AND price < 50);

SELECT id, price FROM items WHERE label = 'red'
ORDER BY price DESC LIMIT 20 OFFSET 10000;
```

The B-tree derives counts from the two ends of a matching interval.
`MIN` and `MAX` read the non-null endpoints. A page starts at its rank
in either direction. When the requested columns are in the secondary key
or the primary key suffix, the provider can return them without fetching
the primary rows. A residual filter such as `id <> 45` requires checking
candidates before counting or skipping matches.

Standalone `EXISTS` and `NOT EXISTS` on a single table with simple comparisons
test exact range emptiness when available. Otherwise they use the same equality
probes as a filter, including composite keys on `TableView.Indexed`. Each
candidate is checked against the full predicate until a match is found.
The provider can still deliver more candidates through its consumer. An
unavailable or declined probe falls back to `TableView.anyRow`. Calcite
handles correlated subqueries and joins.

## Schema catalogue

[`MultiSchemaDatabase`](../src/main/java/convex/db/lattice/MultiSchemaDatabase.java)
is a lattice component over a persistent hash map from schema names to
`DatabaseComponent` values. Its root is a standard CAD3 value. Bind it to an
application cursor with `new MultiSchemaDatabase(cursor, providers)`. The
constructor leaves storage untouched. The standalone `create(providers)`
factory supplies an initial `PUBLIC` schema. Reopen the root with the same
table providers. The application controls retention and durability.

`db.createSchema(name)` returns false for an existing name. `db.dropSchema(name)`
returns false for a missing name and refuses to drop a non-empty schema.
`db.schema(name)` returns a live component or null. Within `db.execute(draft -> ...)`,
use `draft.schema(name)` for every schema involved in the decision. A fork
publishes to its immediate parent only. An application can also pass a fork
to [JDBC](JDBC.md#multiple-schemas) and decide when to sync it.

An alternative database can implement
[`SchemaCatalog`](../src/main/java/convex/db/lattice/SchemaCatalog.java).
Its snapshot must capture the namespace and every mounted view together.
Each mount supplies a `DatabaseView` and independent optional grants for
row writes, index DDL and table DDL. A writable implementation supplies
fork and sync, performs statement writes on a private draft, and authorises
changes against that draft. Each DDL provider must update its catalogue
atomically. The default interface grants reads only. Applications already
coordinating their own transaction can continue to mount a single view.

## Pluggable table catalogue

`DatabaseComponent` in `convex.db.lattice` is an experimental database
for self-contained tables that share one commit boundary. It can stand
alone or bind to a cursor inside an application's state. The application
controls persistence and publication. The existing signed
[CAD 039 database](https://docs.convex.world/docs/cad/convex_sql) has a
separate storage format and merge policy.

```java
var db = DatabaseComponent.create();
var columns = new String[] {"ID", "LABEL"};
var types = new StandardType[] {StandardType.INTEGER, StandardType.VARCHAR};
db.execute(draft -> {
    draft.createTable("ITEMS", columns, types);
    draft.createTable("ORDERS", columns, types);
    draft.edit("ITEMS", BTreeTableProvider.INSTANCE,
        table -> table.insert(Vectors.of(1, "red")));
});
var sql = new SqlDatabaseAdapter(db);
try (var c = ConvexDriver.connectView("SHOP", sql, sql, sql);
     var s = c.createStatement()) {
    s.execute("CREATE INDEX by_label ON items (label)");
    s.executeUpdate("INSERT INTO orders SELECT * FROM items");
}
```

The example grants reads, statement writes and index DDL. Use
`connectView("SHOP", db)` for reads alone or `ConvexDriver.connect("SHOP", db)`
to include [SQL table DDL](JDBC.md#table-ddl-and-catalogue-transactions).
New B-tree tables default to a non-null first-column key. Supply zero-based
ordinals in key order with `db.createTable(name, columns, types, List.of(2, 1))`
or declare a SQL primary key. The `btree-v2` definition records this order.
Existing `btree-v1` tables retain their first-column key and remain writable.

A SELECT pins the entire catalogue once. Each SQL statement that edits
rows evaluates its input on a snapshot of its own database draft.
For several statements, use JDBC manual mode or mount a `db.fork()` and
call `sync()` on success or discard the fork on failure. A JDBC commit
inside an application fork updates only that fork.
Concurrent changes on both sides cause a conflict. Retry the whole decision
on a fresh fork. Persist the enclosing value after publication.

### Read-only snapshot queries

To keep a consistent view across several independent statements, pin a
catalogue when opening a read-only connection. Prepared statements and
joins on that connection keep the same table definitions, indexes and rows
while the live database changes.

```java
var saved = db.snapshot();
// The application can keep writing to db.
try (var history = ConvexDriver.connectSnapshot("SHOP", saved);
     var query = history.createStatement();
     var rows = query.executeQuery("SELECT COUNT(*) FROM items")) {
    rows.next();
    long previousCount = rows.getLong(1);
}
```

Pass `db` directly to pin the current revision at connection creation.
The application retains any historical roots it needs and keeps their
backing store open for the duration of the reads. For a standard CAD 039
database use `ConvexDriver.connect(database.snapshot())`.

To add a storage format, implement `TableProvider<S,T>` where `S` is the state
cell and `T` is the native table handle. Pass the provider to
`DatabaseComponent.create(provider)` or to the cursor constructor, then call
`db.createTable(name, provider, definition)`. Supply the same versioned
format identifiers when reopening a trusted catalogue. Each name maps to
`[type, definition, state]`. Unknown types fail on opening that table.
Providers receive cursors for both definition and state. They expose a
`TableView` and choose their own key shape. Use `db.tableProvider(name)`
to identify the provider and `db.indexOwner(name)` to find an index's table.
Index names must be discoverable from stored table data
so the database can enforce schema-wide names after reopening.
For optional SQL writes, supply a separate [SQL adapter](JDBC.md#table-ddl-and-catalogue-transactions).
See [DatabaseComponentTest](../src/test/java/convex/db/lattice/DatabaseComponentTest.java)
for a second format with a composite key.

If one logical table spans multiple owners or a transaction includes
other schemas, an independent [database view](JDBC.md#custom-database-views)
can expose the application's own snapshot and authority checks directly.

### Checking a provider

Run [TableViewChecks](../src/main/java/convex/test/db/TableViewChecks.java)
against small fixtures in the provider's own tests. It needs no JDBC connection
or test framework. Each check returns null on success or the first violation.
Provider exceptions propagate.

```java
assertNull(TableViewChecks.checkDatabase(db));
var view = db.forQuery().getTableView("ITEMS");
assertNull(TableViewChecks.check(view, List.of(Vectors.of(1, "red")), List.of(CVMLong.TWO)));
```

The first call checks each table in one query scope. The second also checks an
independent list of visible rows and keys that must be absent. Include hidden
or deleted keys here. A full scan alone cannot detect a row hidden consistently
from every path. Use fixtures with nulls, tied sort keys and composite keys.
Checks compare counts, lookups, candidate coverage, ordered join inputs, ranges,
projections and early stops with the full scan. They allow residual candidates
and clean fallback to a scan. Range probes use known built-in orders. The checks
can perform many scans and are intended for small samples.

### Comparing snapshots

`DatabaseView.Differentiable<D>` is an optional capability implemented by
`DatabaseComponent` and the standard `SQLSchema`. Compare two states of the
same provider family. A [TableChange](../src/main/java/convex/db/lattice/TableChange.java)
holds the table name and its fixed before and after views. A missing view
denotes creation or removal. The caller chooses which tables to inspect.

```java
var before = db.snapshot();
db.edit("ITEMS", BTreeTableProvider.INSTANCE, t -> t.put(Vectors.of(1, "blue")));
before.visitDifferences(db, change -> {
    if ("ITEMS".equals(change.name())) {
        change.visitRows((oldRow, newRow) -> System.out.println(oldRow + " -> " + newRow));
    }
});
```

A changed table record can reflect an index edit or timestamp with no
visible row changes. For compatible bindings with a primary key, row visits
pair the old and new rows by exact logical key. A null row means absence.
An unkeyed table or a changed binding produces `REPLACE`, with all removals
followed by all additions. This preserves duplicate rows. Visits carry no
merge policy. Order is unspecified and a callback exception stops traversal.

Providers can implement `TableView.tryVisitDifferences` for structural traversal.
B-tree tables compare their primary roots. Standard SQL tables compare their
stored indexes and filter tombstones. The default fallback scans both views
and holds the earlier rows in a hash map. A provider can also construct a
`TableChange` directly for two snapshots. For a multi-schema root use
`before.visitDifferences(after, (name, change) -> change.visitTables(visitor))`.
The outer visitor sees changed schemas even when empty.

### Embedding the database

A parent map component can expose a database at a lazy entry without
creating storage when a reader opens it. Bind the child directly to the
parent's working location, including on each transaction draft.

```java
DatabaseComponent database() {
    return new DatabaseComponent(entry(Strings.create("db")));
}
```

Use `edit` for native table operations or `transactTable` when the caller
needs a result, such as the previous row returned by `BTreeTable.put`.
For decisions spanning tables, use `db.transact` and read and edit only
through the supplied draft. The callback may run again after a conflict.
`db.exclusive().transact` runs at most once. A watch registered through
`db.getWatcher().watch(...)` receives fixed before and after database
snapshots with the same providers.

Under [CAD 035](https://docs.convex.world/docs/cad/cursors) and
[CAD 045](https://docs.convex.world/docs/cad/lattice_apps), a database
fork publishes only to its immediate destination. A database on a parent
entry leaves publication of the parent to its owner. For signed drafts,
pass `DatabaseComponent::new` as the child factory to a `SignedWrapper`.
The wrapper owns signing and publication. The database refuses incoming
`merge` and `mergeAt` deliveries. Applications accepting remote values
must supply their own admission and reconciliation policies.
`db.persist(host::persist)` stores the working cells independently of
publication. Checkpoint the enclosing host to retain its published root.

## Local indexes on replicated tables

An application can give a [CAD 039](https://docs.convex.world/docs/cad/convex_sql)
`SQLDatabase` its own secondary indexes. Each replica chooses its own definitions.
The database value, signature and merge policy stay unchanged.

For a live database `db` with a typed table `ITEMS(ID, LABEL, PRICE)`, the
following builds an index on label ascending and price descending. Ordinals
start at zero. Use the stored spelling of the table name.

```java
var local = new LocalIndexes(new Root<>());
var replica = db.readOnly().withLocalIndexes(local);
local.createIndex(replica.tables(), "ITEMS", "BY_LABEL_PRICE",
        List.of(new BTreeTable.Order(1, false), new BTreeTable.Order(2, true)));
try (var connection = ConvexDriver.connect(replica)) {
    // SELECT queries can use the index. SQL writes and DDL remain disabled.
}
local.dropIndex("ITEMS", "BY_LABEL_PRICE");
```

Attach the cache to a live binding before taking snapshots or forks. Native
readers use `replica.tables().getTableView("ITEMS")` through `TableView.Indexed`
and `TableView.Scannable`. The first secondary lookup after a change refreshes
the table's indexes together. Primary lookups and plain scans need no refresh.
An application can also create a local index on column zero for SQL ordering
of signed keys. All local indexes allow duplicates, since independent writes
can introduce equal values during a merge.

Give each database its own writable cursor outside the replicated tree. The
application can persist this local value separately and reopen it with
`new LocalIndexes(cursor)`. Only reuse trusted state. It retains the last
indexed rows, including values subsequently deleted. Drop the last index to
release that table's reference or discard the entire cache and recreate the
definitions. Names are scoped to a table. A definition follows the table
name and compatible binding across recreation. An incompatible binding
ignores old definitions until the application drops or replaces them.

## Experimental B-tree table

### Native batches

[BulkTable](../src/main/java/convex/db/lattice/BulkTable.java) is an optional
capability on the native table handle. A batch consumes its input once and
updates the primary and secondary roots together. For several batches or
tables, use a database draft and publish it once.

```java
var draft = db.fork();
draft.edit("ITEMS", BTreeTableProvider.INSTANCE, table -> {
    table.insertAll(List.of(Vectors.of(2, "green"), Vectors.of(3, "red")));
    table.putAll(List.of(Vectors.of(1, "blue"), Vectors.of(3, "yellow")));
    table.deleteAll(List.of(CVMLong.TWO));
});
draft.sync();
```

`insertAll` rejects repeated or occupied primary keys. `putAll` uses the last
row for a repeated logical key and returns the number of distinct keys supplied.
`deleteAll` counts each removed row once and ignores misses. Supply composite
keys as vectors in primary-key order. Secondary uniqueness applies to the final
rows, so two rows can exchange values. A failed batch leaves earlier draft
edits intact. The B-tree SQL adapter also uses these operations for multi-row
statements and checks primary-key moves against the original snapshot.

The B-tree implementation sorts each batch in memory and packs dense key
ranges, including appended runs. Sparse writes retain unrelated branches.
Preparing or rebuilding a secondary index sorts its composite keys in
memory. Allow space for those keys when sizing a load. For a large import
you can load rows in chunks and build secondary indexes afterwards.

### Streaming inserts

Pass a one-shot iterator of rows in any order to `insertStream`. The database
accepts any provider whose handle implements `BulkTable`. A standalone
`BTreeTable` also supports `table.insertStream(rows, batchSize)`.

```java
// rows is an Iterator<AVector<ACell>>. The caller owns the input resource.
long inserted = db.insertStream("ITEMS", BTreeTableProvider.INSTANCE, rows, 4096);
```

The loader takes up to `batchSize` rows, calls `insertAll` on a private fork,
then pulls the next batch. The size must be positive. This bounds the input
buffer. The growing table and its indexes still require storage. An empty
iterator returns zero without publication.

The live database remains available while the iterator runs. After the last
batch, a single sync publishes the import into the receiver. Calling this
on an application fork leaves its parent untouched. A source error, duplicate
key or sync conflict aborts the import without publishing any batch. The
iterator may already be exhausted. The loader never rewinds or retries it.
Keep one-shot sources outside optimistic transaction callbacks that can run
again. Close the underlying source in the caller.

### Preparing a secondary index

Use `table.createIndex(name, unique, columns)` to build immediately, for
example after loading rows on a private draft. Subsequent writes maintain
all installed indexes. To keep a longer build outside the writer, capture
a view, prepare the root and install it on a later draft.

```java
var view = (BTreeTable.View) db.getTableView("ITEMS");
var prepared = view.prepareIndex("BY_LABEL", false, List.of(new BTreeTable.Order(1, false)));
// Optional refresh if many writes have landed since the build started.
var refreshed = prepared.catchUp((BTreeTable.View) db.getTableView("ITEMS"));
boolean installed = db.transactTable("ITEMS", BTreeTableProvider.INSTANCE,
    table -> table.installIndex(refreshed));
```

Preparation and refresh are pure snapshot operations. The immutable build
retains the source primary root and exposes its secondary keys via `tree()`.
Release it when finished. Installation checks the binding and primary order,
catches up any remaining row changes, and installs the root and descriptor
together. A custom primary comparator must be the same instance. The table
returns false for an occupied name. A uniqueness conflict or a name reserved
by another table aborts the edit. A build on a fork stays local until sync.
Scheduling, retries and persistence belong to the application.

### Application-defined orders

`BTreeTable` is a custom lattice component for applications that supply their
own immutable `TableView.Binding`. It supports a single or composite primary key
and any number of named secondary indexes, each with one or more columns.
Its CAD3 vector holds the primary root, a map from names to secondary
roots and an optional catalogue of SQL-defined indexes. Reopen trusted
values with the same binding, Java index definitions and stable comparators.
SQL-defined indexes reopen from the catalogue. To change the Java definitions,
populate a fresh table from the old snapshot. The standard
[CAD 039](https://docs.convex.world/docs/cad/convex_sql)
table format is unchanged.

For example, given a binding for `(ID INTEGER, LABEL VARCHAR, PRICE INTEGER)`
with primary key `List.of(0)`, index prices and also enforce uniqueness of
the label and price together.

```java
Comparator<ACell> ids = (a, b) -> ((AInteger) a).compareTo((AInteger) b);
Comparator<AString> labels = Comparator.nullsLast(
    Comparator.comparing(AString::toString, String.CASE_INSENSITIVE_ORDER));
var label = new BTreeTable.Column(1, labels);
var price = new BTreeTable.Column(2, Comparator.nullsLast(ids));
var table = new BTreeTable(new Root<>(), binding, ids,
    new BTreeTable.Index("by_price", price),
    new BTreeTable.Index("by_label_price", true, List.of(label, price)));
table.execute(draft -> {
    draft.insert(Vectors.of(1, "Red", 4));
    draft.insert(Vectors.of(2, "RED", 7));
});
var view = table.view();
view.forEachMatch("by_label_price", Vectors.of("red"), System.out::println); // both rows
var scan = view.primary().listIterator(view.primary().seek(CVMLong.TWO));

var database = new BTreeDatabaseView(Map.of("ITEMS", table));
try (var connection = ConvexDriver.connectView("APP", database, database);
     var statement = connection.createStatement()) {
    statement.executeUpdate("UPDATE items SET price = 8 WHERE label = 'RED' AND price = 7");
}
```

Supply cells of the declared types. The table checks row width and requires
non-null values in all primary columns. A single-column key is a scalar.
For a composite key, use a vector in declared order, e.g. `Vectors.of(nodeid, itemid)`.
The Java comparator receives the complete key. Use `BTreeTable.forSql(cursor, binding)`
to derive the column orders and enable prefix and ordered range scans on the
primary tree. For example, equality on `nodeid` and a range on `itemid` can
use the primary tree directly without a secondary index.

`insert` rejects occupied keys. `put` replaces a row
only for the same logical primary key. `deleteByKey` removes it. Each write
updates the affected indexes atomically with the row. Unique indexes reject
comparator-equivalent keys unless a component is null. Use null-aware orders
for nullable columns. SQL-equal values must compare equal. Batch
edits with `execute` and persist the enclosing value after commit. Concurrent
fork edits conflict by default. The enclosing database owns merge policy and
must keep all indexes consistent.

`view()` captures a single snapshot. Each secondary tree stores
`[indexed-values..., primary-key] → nil`. A prefix visit finds the matching keys,
then `forEachMatch` looks up each row in the primary tree. For a key-only
query, use `OrderedTrees.forEachPrefix(view.secondary(name), prefix, visitor)`.

`BTreeDatabaseView` in `convex.db.calcite` supports reads and atomic
`INSERT`, `UPDATE` and `DELETE` statements on a fixed set of tables. Omit
the writer argument for read-only access. Grant
[index DDL](JDBC.md#index-ddl-on-custom-schemas) explicitly to add or drop
SQL indexes. Share one mount across connections that can concurrently edit
the same schema catalogue. Java-defined indexes stay under application control.
The B-tree provider supports SQL index orders for integer, timestamp, date,
character, boolean and binary columns. Ascending keys sort nulls last and
descending keys sort them first. A failed unique build leaves every root
unchanged. For a known secondary prefix the table estimates candidate count
by subtracting two tree positions. A complete non-null unique key costs
one probe and at most one primary lookup. Unbound equalities use a heuristic
until execution. A large run can be cheaper to scan in primary order than
to fetch one row at a time. Without a hint the table prefers primary equality
and then the longest usable secondary prefix. SQL rechecks the full predicate,
so the example updates only the uppercase label.

## Clock

Writes are stamped with a clock the application supplies, a `Supplier<CVMLong>`
given to `ConvexDB` (or to a standalone `SQLDatabase` or `SQLSchema`), defaulting to
the runtime clock. The factories pass it down to every database and table, and forks
and transactions keep it. Each write reads it once: creating or dropping a table
stamps the table entry with its `ctime`, and inserting or deleting a row stamps the
row. Merges never read it, and incoming values keep their timestamps.

The clock is how a writer orders its writes, so it is the application's policy, and
the merge policy takes the stamps as written. A single writer that needs every later
write to win supplies strictly increasing stamps; otherwise two writes in the same
millisecond tie, and a tie keeps the value already held. Under `RowLWW`, a row
stamped before its table's `ctime` belongs to an earlier table and is dropped on
merge, so a clock that reads behind a table's creation loses the rows it stamps.

For a single writer, `ConvexDB.create(RowLWW::merge, RowLWW.increasingClock(0))`
orders writes even within one millisecond. Share the supplier across all of
that writer's bindings. It can advance ahead of wall time. On restart, seed
it with the highest stamp previously issued. The application is responsible
for retaining that bound across restarts. Independent writers can still tie.

## Cursor Descent

Each child component retains its descended cursor rather than repeatedly reading
and associating through raw parent values. Its `updateAndGet` operation delegates
the immutable update back through the cursor chain atomically. This encapsulates
navigation without adding another copy of the application state.

## Transaction Forks

`ConvexDB.database()` returns a live view beneath the hosted database map. A
transaction forks that `SQLDatabase`; this gives atomic commit and cheap rollback:

```
ConvexDB                           ← hosted database map
  │
  └── SQLDatabase cursor           ← live database path
        │
        └── Transaction cursor     ← forked from SQLDatabase
        sync() = atomic merge into DB cursor
        (discard = rollback, DB unchanged)
```

Each transaction forks from the database cursor. Within a transaction, all
reads see the snapshot at fork time, and all writes accumulate locally.

- **Commit**: `tx.sync()` merges the transaction fork back into the DB cursor
  with the database's merge policy. This is atomic and in-memory — just a
  `compareAndSet` on the DB cursor's `AtomicReference`.
- **Rollback**: discard the transaction cursor. The DB cursor is untouched.
- **Conflict resolution**: the policy reconciles concurrent transactions, and is
  consulted only when both have changed the database. Under `RowLWW`, two
  transactions inserting different rows merge cleanly, and two updating the same
  row resolve by the later timestamp.

### Why this works

The transaction is a component fork: a `SQLDatabase` with its own working state,
snapshotting the database value at fork time, whose destination is the live cursor.
`sync()` merges the working value into the destination with the database's policy
and publishes the tables; the destination's other sections stay as they are.

```java
SQLDatabase db = cdb.database("mydb");   // cdb: the ConvexDB registered with the host

// Transaction 1
SQLDatabase tx1 = db.fork();
tx1.tables().insert("users", row1);
tx1.sync();  // merge into db cursor

// Transaction 2
SQLDatabase tx2 = db.fork();
tx2.tables().insert("users", row2);
tx2.sync();  // merge into db cursor (both rows now visible)

// Retain the host's current snapshot and make it durable
server.getHost().checkpoint();
```

## Read-only bindings

`SQLDatabase.readOnly()` binds the database to a live read-only cursor and removes
its signing key. The restriction belongs to this binding, not the stored schema:
writers using other bindings and incoming replication can continue updating the
database. Child table views share the restriction, and `fork()` returns a
read-only snapshot. `rebind()` preserves it on replacement storage.

JDBC binds directly to that component through `ConvexDriver.connect(database)`.
SQL checks refuse writes before execution; the cursor supplies the underlying
write boundary. Read-only JDBC transactions finish without publishing their
snapshot. The connection contracts and examples are in
[read-only access](JDBC.md#read-only-access).

## Merge Policy

How a database merges is not built into Convex DB: whatever constructs a database
supplies its merge policy, a pure function of the own and incoming database states
(`BinaryOperator<Index<Keyword, ACell>>`), and there is no default. An application
whose tables several writers update row by row can use the per-row last-write-wins
policy Convex DB provides, `RowLWW::merge`; one that serialises its updates, schema
changes included, supplies a policy that follows its own ordering.

The database is the unit of merging, as it is of transactions. `ConvexDB` passes its
policy to each database through `database(name)`, and merges the database map by name,
each database with that policy: nothing spans databases. The table store and tables
are live views for table operations, with no merge of their own, so they are not
forked separately: a transaction forks the database.

Every route by which state arrives reaches the policy:

- **Incoming values**: the host delivers them to its registered `ConvexDB`, which
  merges each database with its policy.
- **Path delivery**: a delivery below a database is lifted to a database state holding
  only what was delivered, then merged with the policy, so a delivery and a
  whole-value merge agree. The table store (`[database, :tables]`), a table entry
  (`[database, :tables, table]`), its rows (`[database, :tables, table, 1]`) or one row
  (`[database, :tables, table, 1, key]`) can be delivered; rows are lifted into a table
  entry without a `ctime`. Deliveries to other sections are ignored, and other paths
  are refused.
- **Fork publication**: `sync()` reconciles a fork with its destination through the
  policy. `SQLDatabase` publishes only its tables: the destination's other sections
  stay as they are. `ConvexDB` has a single writer and cannot reconcile changes on both sides: a fork of
  it publishes only if the destination is unchanged since the fork's last sync, and
  otherwise its sync fails.
- **Replicas**: `SQLDatabase.mergeReplicas` verifies each signed replica with
  `acceptsReplica`, then merges its state with the policy.

### Per-row last-write-wins

`RowLWW` is a set of pure functions, one for each level:

| Level | Function | Rule |
|-------|----------|------|
| database | `merge` | `:tables` by `mergeTables`; other sections, `:config` included, are ignored on receipt and kept where held |
| table store | `mergeTables` | union of table names; each entry by `mergeTable` |
| table entry | `mergeTable` | LWW schema on `ctime`, own on a tie; a dropped table's tombstone wins in the same way; rows by `mergeRows`, whichever schema wins |
| rows | `mergeRows` | by key; a row held on one side only survives if written at or after the other side's `ctime` |
| row entry | `mergeRow` | LWW by timestamp; equal timestamps favour deletion, otherwise own |

An entry's `ctime` is the time the table was created, or dropped for a tombstone: row
writes leave it unchanged. A row written before a table was created belongs to an
earlier table of that name, so when one side holds a row the other lacks, the row
survives only if it was written at or after the other side's `ctime`. Rows written
before a `DROP TABLE` therefore never return when the writer supplies strictly
increasing stamps, even if a copy missed the drop and the table was created again. `DROP TABLE`
writes only the tombstone: a dropped table holds just the rows written after it was
dropped, which no reader sees.

When two whole tables merge, `RowLWW` adjusts each stored live count for rows
that became live or stopped being live relative to that table. If the results
disagree or either count is missing, it recounts the merged rows, excluding
tombstones. This repairs a single stale count while skipping shared branches
when counts agree. Two counts with the same error can still agree. A delivery
of individual rows adjusts only the held count. Readers count live rows when
the count is absent, as required by [CAD039](https://docs.convex.world/docs/cad/convex_sql).

A table entry without a `ctime` carries only rows, from a delivery below the entry: its
rows merge into a table that exists, live or dropped, as those of a whole entry would,
and an absent table takes nothing. Merges that accept nothing create nothing: a
database or table store that is absent stays absent. Equal timestamps keep the
established value, as described in the
[lattice application design](../../convex-core/docs/LATTICE_APPLICATIONS.md).

Who may change a table's schema, drop it or create it again, and how those changes
are ordered between writers, is application policy. Under `RowLWW`, two creations of a
table by different writers are different tables: rows written to the earlier one
before the later creation are dropped, while rows written after it still merge. A
table is therefore created once and replicated. An application with several writers
changing schemas sequences those changes itself, or supplies another policy.

### Composing a policy

The `RowLWW` functions are public, so an application can compose a variant from them.
For example, a policy that keeps the entry it holds for a reference table, so that no
merge changes it, and merges the other tables row by row:

```java
static Index<Keyword, ACell> keepReference(Index<Keyword, ACell> own, Index<Keyword, ACell> other) {
    Index<Keyword, ACell> merged = RowLWW.merge(own, other);
    AVector<ACell> held = reference(own);   // the "reference" entry of own's :tables, or null
    if (held == null || held.equals(reference(merged))) return merged;
    Index<AString, AVector<ACell>> tables = (Index<AString, AVector<ACell>>) merged.get(ConvexDB.KEY_TABLES);
    return merged.assoc(ConvexDB.KEY_TABLES, tables.assoc(REFERENCE, held));
}

ConvexDB cdb = ConvexDB.create(MyApp::keepReference);
```

`ConvexDBMergeTest` exercises such a policy across every route.

## API Summary

```java
// Setup — the host's registered ConvexDB merges incoming values
var host = LatticeHost.open(ConvexDB.EMPTY, store);
ConvexDB cdb = host.addApplication(new ConvexDB(host.cursor(), RowLWW::merge));
var server = new NodeServer<>(host);
server.launch();
SQLDatabase db = cdb.database("mydb");

// DDL (directly on db, outside transaction)
db.tables().createTable("users", columns, types);

// Transaction — fork from db
SQLDatabase tx = db.fork();
tx.tables().insert("users", row1);
tx.tables().insert("users", row2);
tx.tables().deleteByKey("users", oldPk);
tx.sync();    // commit: atomic merge into db cursor

// Save durably through the host
server.getHost().checkpoint();
```

Each component owns its cursor, and each database merges with the policy its wrapper
supplies. The transaction fork gives atomic commit, free rollback and concurrent
merges by that policy without confusing persistence with cursor sync.
