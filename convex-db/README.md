# Convex DB

SQL database layer for Convex lattice data, with JDBC and PostgreSQL wire protocol support.

## Overview

Convex DB provides SQL query capabilities over lattice data structures, built on Apache Calcite. It enables standard SQL access to Convex databases through:

- **JDBC Driver** - Standard Java database connectivity
- **PostgreSQL Protocol** - Connect with psql, DBeaver, DataGrip, Metabase, and other PostgreSQL clients
- **Lattice Tables API** - Direct programmatic access with conflict-free replication

## Quick Start

```java
// 1. Create a ConvexDB, choosing how its databases merge
ConvexDB cdb = ConvexDB.create(RowLWW::merge);

// 2. Connect via JDBC to a named database within it
Connection conn = cdb.getConnection("mydb");

// 3. Use standard SQL
Statement stmt = conn.createStatement();
stmt.execute("CREATE TABLE users (id, name, email)");
stmt.execute("INSERT INTO users VALUES (1, 'Alice', 'alice@example.com')");
ResultSet rs = stmt.executeQuery("SELECT * FROM users WHERE id = 1");
```

## JDBC Usage

Embedders can use `cdb.getReadOnlyConnection("mydb")` for a live connection whose
read-only restriction cannot be removed, or bind directly with
`ConvexDriver.connect(database.readOnly())`. SQL writes are refused before
execution. See [read-only access](docs/JDBC.md#read-only-access) for transaction
semantics and the PostgreSQL server's `.readOnly(true)` option.

For a durable local installation, open a host over an Etch store. Networking is
optional and does not control saving:

```java
try (var store = EtchStore.create(file);
     var host = LatticeHost.open(ConvexDB.EMPTY, store)) {
    ConvexDB cdb = host.addApplication(new ConvexDB(host.cursor(), RowLWW::merge));
    SQLDatabase db = cdb.database("mydb");
    // Perform database operations through this live view.
    host.checkpoint();
}
```

`checkpoint()` retains the current host snapshot and completes the store's
durability barrier. Closing the host does so once more, then the store closes.
For batched saving, scope `host.autoSync(interval)` and `host.autoFlush(interval)`
around the service lifetime; closing the host stops both and saves. With a `NodeServer`, stop request handling and checkpoint, then close the
server, which sends that checkpoint to peers, then the host. Closing a `NodeServer`
saves nothing itself. See the
executable local and JDBC reopen scenarios in
[`ConvexDBPersistenceTest`](src/test/java/convex/db/ConvexDBPersistenceTest.java).

Convex DB provides a standard JDBC driver for SQL access.

### Connection URL

```
jdbc:convex:<name>              — named in-memory database (also jdbc:convex:mem:<name>)
jdbc:convex:file:<path>         — persistent, Etch-backed database
jdbc:convex:database=<name>     — a ConvexDB registered with register(<name>)
```

[docs/JDBC.md](docs/JDBC.md) describes the URL parameters and when file-backed
databases are saved.

The `jdbc:convex:` driver is local and in-process: there is no network protocol
between the JDBC client and the database, so the URL takes no host or port. To
reach a database in another process, run the
[PostgreSQL Protocol Server](#postgresql-protocol-server) there and connect with
a PostgreSQL client or driver.

### Basic Usage

```java
import java.sql.*;

// Driver auto-registers via ServiceLoader
Connection conn = DriverManager.getConnection("jdbc:convex:mydb");

// DDL
Statement stmt = conn.createStatement();
stmt.execute("CREATE TABLE products (id, name, price)");
stmt.execute("DROP TABLE old_table");

// DML
stmt.execute("INSERT INTO products VALUES (1, 'Widget', 9.99)");
stmt.execute("UPDATE products SET price = 12.99 WHERE id = 1");
stmt.execute("DELETE FROM products WHERE id = 1");

// Queries
ResultSet rs = stmt.executeQuery("SELECT * FROM products WHERE price > 10");
while (rs.next()) {
    System.out.println(rs.getLong("id") + ": " + rs.getString("name"));
}

// Prepared statements
PreparedStatement pstmt = conn.prepareStatement(
    "INSERT INTO products VALUES (?, ?, ?)");
pstmt.setLong(1, 2);
pstmt.setString(2, "Gadget");
pstmt.setDouble(3, 19.99);
pstmt.executeUpdate();
```

For an application-owned database with a shared snapshot across tables,
see [Pluggable table catalogue](docs/LATTICE-DB-ARCHITECTURE.md#pluggable-table-catalogue).
It provides a B-tree default with composite primary keys, accepts additional
table formats and supports [JDBC catalogue transactions](docs/JDBC.md#table-ddl-and-catalogue-transactions).
Use [`MultiSchemaDatabase`](docs/JDBC.md#multiple-schemas) for several named
schemas sharing a snapshot, transaction and persistent root.

Use `ConvexDriver.connectSnapshot("SHOP", db)` for a read-only connection
that sees the same catalogue across queries. Pass a retained `db.snapshot()`
to query an earlier revision. SQL-defined B-tree indexes can also answer
[counts, extrema, existence checks and deep pages](docs/LATTICE-DB-ARCHITECTURE.md#exact-index-ranges)
directly from the snapshot.

### Supported SQL

Convex DB supports standard SQL via Apache Calcite:

- **DDL**: `CREATE TABLE`, `DROP TABLE` on standard tables and custom schemas with
  a table DDL grant. Custom schemas can grant
  [`CREATE [UNIQUE] INDEX` and `DROP INDEX`](docs/JDBC.md#index-ddl-on-custom-schemas) independently of row writes.
  A multi-schema database also supports `CREATE SCHEMA` and `DROP SCHEMA`.
- [Catalogue discovery](docs/JDBC.md#catalogue-discovery) includes SQL
  `INFORMATION_SCHEMA` views, JDBC primary keys and index columns.
  [Schema search paths](docs/JDBC.md#schema-search-paths) support ordered
  lookup across schemas, including PostgreSQL `SET search_path`.
- **DML**: `INSERT`, `UPDATE`, `DELETE`
- **Queries**: `SELECT`, `WHERE`, `ORDER BY`, `LIMIT`, `OFFSET`
- **Joins**: `INNER JOIN`, `LEFT JOIN`, `RIGHT JOIN`, `FULL OUTER JOIN`, `CROSS JOIN`
- **Set operations and subqueries**: `UNION [ALL]`, `INTERSECT`, `EXCEPT`, `IN` and `EXISTS` subqueries
- **Aggregations**: `GROUP BY`, `HAVING`, `COUNT`, `SUM`, `AVG`, `MIN`, `MAX`
- **Expressions**: Arithmetic, string functions, `CASE`, `COALESCE`, `CAST`

### Identifier Case

SQL names resolve as the SQL standard says by default: unquoted names fold to upper
case, quoted names keep their case, and names compare exactly. `CREATE TABLE users`
creates `USERS`, which `SELECT * FROM users` finds. A table created through the
lattice API keeps the name it was given, so a table created as `users` is
`"users"` in SQL.

Each database chooses its policy in its `:identifiers` setting, and every JDBC and
PostgreSQL wire connection opened from then on applies it:

| Setting | Unquoted names | Comparison |
|---------|----------------|------------|
| `:upper` (default) | fold to upper case | exact |
| `:lower` | fold to lower case, as in PostgreSQL | exact |
| `:insensitive` | fold to upper case | any case |

```java
IdentifierPolicy.LOWER.applyTo(db);   // SELECT * FROM users now finds "users"
```

A database holding a policy this implementation does not know cannot be opened for
SQL (`0A000`). Changing the policy of a database that already has tables changes
which names its existing SQL resolves to.

### Transactions

JDBC transaction support uses Convex's lattice component fork/sync model:

```java
conn.setAutoCommit(false);

stmt.execute("INSERT INTO users VALUES (2, 'Bob', 'bob@example.com')");
// Changes isolated to this connection until commit

conn.commit();   // Syncs fork back to parent — now visible to other connections
// conn.rollback() would discard the fork instead
```

At the lattice level, `SQLDatabase.fork()` creates an isolated copy. `sync()` merges changes back; discarding the fork is a rollback.

## PostgreSQL Protocol Server

Connect to Convex DB using any PostgreSQL client.

### Starting the Server

```java
// Create and register database
ConvexDB cdb = ConvexDB.create(RowLWW::merge);
cdb.database("mydb");
cdb.register("mydb");

// Start PostgreSQL server (binds to 127.0.0.1 by default)
PgServer server = PgServer.builder()
    .port(5432)
    .database("mydb")
    .username("alice")   // Optional; omit to accept any username
    .password("secret")  // Optional on loopback; required on non-loopback addresses
    .build();
server.start();
```

By default, the server binds to loopback (`127.0.0.1`), where trust authentication is allowed without a password so local development and tests work out of the box. To listen on another interface, set `.bindAddress(...)` together with `.password(...)` (and add TLS on untrusted networks). Non-loopback bindings refuse trust authentication unless `.allowTrustAuth(true)` is set explicitly.

### TLS

Give the server an `SSLContext` holding its certificate and private key, and clients that request TLS are upgraded before they send their startup message or password:

```java
KeyStore identity = PFXTools.loadStore(new File("server.p12"), "storepass".toCharArray());
PgServer server = PgServer.builder()
    .port(5432)
    .database("mydb")
    .password("secret")
    .sslContext(TLS.serverContext(identity, "keypass".toCharArray()))
    .build();
```

Once TLS is offered, a client that does not request it is refused with SQLSTATE `28000`, as PostgreSQL's `hostssl` does. Set `.allowPlaintext(true)` to admit such clients as well. Clients connect as they would to PostgreSQL, from `sslmode=require` up to `sslmode=verify-full` when the certificate names the server's host. [CAD055](https://docs.convex.world/docs/cad/transport_security) specifies the behaviour.

### Running Queries

Queries run on a fixed number of threads, one at a time for each connection. Three builder settings control the load:

| Setting | Default | Effect |
|---------|---------|--------|
| `queryThreads(n)` | Number of processors | The most queries that run at once. Others wait their turn. A query whose client is slow to read gives up its thread until the client catches up |
| `maxConnections(n)` | 1000 | Further clients are refused with SQLSTATE `53300` |
| `statementTimeout(duration)` | No limit | A statement that takes longer, counting any wait for a thread, fails with SQLSTATE `57014` |

A client can set its own limit with `SET statement_timeout = '30s'`, or with `statement_timeout` in its startup parameters. A plain number is in milliseconds, and `0` means no limit. `SET LOCAL`, `RESET` and `SHOW` work too.

A cancel request, such as Ctrl-C in `psql`, also stops a statement with SQLSTATE `57014`. The connection stays usable, although in a transaction block the client must roll back first. A stopped write changes nothing. A client that disconnects stops its statement as well.

Statements stop while they are planned and as they read or compare rows. DDL, commits and the final step that applies a write run to completion. If a custom `connectionSupplier` returns something other than a Convex connection, its statements stop only between rows of a result.

### Command Line

```bash
java -cp convex-db.jar convex.db.psql.PgServer -p 5432 -d mydb
```

Options: `-b/--bind` (default `127.0.0.1`), `-p/--port` (default `5432`), `-d/--database` (default `convex`), `-u/--user`, `--password`, `--allow-trust-auth`, `--query-threads`, `--max-connections` and `--statement-timeout` (in milliseconds). The command-line server has no TLS option and serves a new in-memory database whose data is lost when the server stops.

### Connecting with Clients

**psql:**
```bash
psql -h localhost -p 5432 -d mydb
```

**JDBC (PostgreSQL driver):**
```java
Connection conn = DriverManager.getConnection(
    "jdbc:postgresql://localhost:5432/mydb", "user", "password");
```

**Python (psycopg2):**
```python
import psycopg2
conn = psycopg2.connect(host="localhost", port=5432, dbname="mydb")
```

Results go to each client in the format it asks for: text, or binary for the types it
decodes itself, as pgjdbc requests for numbers, timestamps and byte strings once a
statement is prepared server-side.

A client can limit the rows it receives, or fetch a large result in batches within a
transaction (`setMaxRows` and `setFetchSize` in pgjdbc). A portal expires when its
transaction ends, including at `Sync` outside an explicit transaction. A named
prepared statement survives and can be bound again. Its result description stays
fixed even while a portal is suspended. If a new binding would change that
description, the server returns SQLSTATE `0A000`.

### Client discovery

The server installs [PostgreSQL catalogue views](docs/JDBC.md#postgresql-catalogue-compatibility)
by default. The pgJDBC integration tests exercise discovery of schemas, tables,
columns, primary keys and indexes, including composite keys and sort direction.
Tools that issue their own PostgreSQL queries may need additional functions or
catalogue fields. Use `PgServer.builder().pgCatalog(false)` to omit these views.
Embedded JDBC connections can [mount their own catalogue](docs/JDBC.md#custom-catalogue-views).

### Limitations

Some PostgreSQL-specific features are not yet supported:

- General PostgreSQL regular expressions
- Full system catalogue coverage, including `pg_proc`, privileges and statistics
- PostgreSQL functions beyond the supported discovery and session functions
- Serialisable transactions: a transaction reads a snapshot taken when it begins, and
  merges with concurrent changes at commit by the database's policy. `BEGIN`, `COMMIT`
  and `ROLLBACK` (and their `START TRANSACTION`, `END` and `ABORT` forms) run such a
  transaction; `ISOLATION LEVEL SERIALIZABLE`, `READ ONLY`, savepoints, chained and
  two-phase transactions are refused with SQLSTATE `0A000`
- Session settings other than `search_path` and `statement_timeout`: `SET` accepts them and does
  nothing

## Lattice Tables API

For direct programmatic access without SQL overhead.

### Creating Tables

```java
SQLDatabase db = SQLDatabase.create("mydb", keyPair, RowLWW::merge);
SQLSchema schema = db.tables();

// Create table with column names
schema.createTable("users", new String[]{"id", "name", "email"});

// Check existence
boolean exists = schema.tableExists("users");

// List tables
String[] names = schema.getTableNames();

// Drop table
schema.dropTable("users");
```

### Row Operations

```java
// Insert - the first column is the primary key (CVMLong, AString, or ABlob)
AVector<ACell> values = Vectors.of(
    CVMLong.create(1),
    Strings.create("Alice"),
    Strings.create("alice@example.com")
);
schema.insert("users", values);

// Insert with auto-conversion from Java values (first value is the primary key)
schema.insert("users", 2, "Bob", "bob@example.com");

// insert and insertAll are upserts: a row replaces any row of its key
// Insert several rows in one atomic write
schema.insertAll("users", List.of(row1, row2, row3));

// Insert only new rows, as SQL's INSERT does: a taken key throws DuplicateKeyException
schema.insertNew(Strings.create("users"), List.of(row4));

// Select by key
AVector<ACell> row = schema.selectByKey("users", CVMLong.create(1));

// Select all rows
Index<ABlob, AVector<ACell>> allRows = schema.selectAll("users");

// Delete by key
schema.deleteByKey("users", CVMLong.create(1));
```

### Schema Information

```java
// Get column names
String[] columns = schema.getColumnNames("users");

// Get column count
int count = schema.getColumnCount("users");
```

## Filesystem views

### Read a database through Java NIO

`SQLSchema.asDrive()` exposes live tables as directories and live rows as
UTF-8 files containing a printed CVX vector in column order. The view is
read-only. It leaves the [CAD039](https://docs.convex.world/docs/cad/convex_sql)
table format and transaction policy unchanged.

```java
var schema = SQLSchema.create();
schema.createTable("users", new String[]{"id", "name"});
schema.insert("users", 1, "Ada");
try (var drive = schema.asDrive()) {
    var path = drive.fileSystem().getPath("/users/1.cvx");
    System.out.println(Files.readString(path)); // [1 "Ada"]
}
```

Integer keys use decimal filenames. Other keys use `0x` followed by the hex
bytes of the index key and the `.cvx` suffix. A key too long for that format
uses `~<key hash>.cvx`. Table names that start with `~` or cannot form one
DLFS path segment use `~<name hash>`. Resolving a hashed name can require a
scan. Listing names does not render row contents. A new lookup sees changes
to the schema while an open file retains its original contents.

### Query a directory through JDBC

Register `convex.db.calcite.DirectoryTable` on a connection to query the
direct children of a [native or virtual drive](../convex-dlfs/docs/DLFS_DESIGN.md#read-only-filesystem-views).
The example assumes an existing `drive` and a `ConvexDB` named `db`.

```java
try (var c = db.getConnection("test"); var stmt = c.createStatement()) {
    var root = c.unwrap(org.apache.calcite.jdbc.CalciteConnection.class).getRootSchema();
    root.add("FILES", new DirectoryTable(drive::entry));
    try (var rows = stmt.executeQuery("SELECT NAME, SIZE_BYTES FROM FILES WHERE NOT IS_DIRECTORY")) {
        while (rows.next()) System.out.println(rows.getString(1) + " " + rows.getLong(2));
    }
}
```

Each scan captures one directory independently of the SQL transaction.
The read-only columns are `NAME`, `IS_DIRECTORY`, `MODIFIED_MS` (zero if
unknown), `SIZE_BYTES` and `CONTENT` (binary). The last two are null for
directories. Selecting only names skips file reads. A generated file can
answer size queries without rendering bytes by overriding `isDirectory()`
and `size()`. Selecting content loads the full file into memory.

## Replication

Databases replicate by lattice merge. How two copies of a database merge is a policy
the application supplies when it creates a `ConvexDB` or `SQLDatabase`; there is no
default. The policy merges incoming values, deliveries, transactions and replicas
alike; see [Merge Policy](docs/LATTICE-DB-ARCHITECTURE.md#merge-policy).

### Per-row last-write-wins

`RowLWW::merge` is the policy Convex DB provides for tables that several writers
update row by row:

- **Tables**: Last-write-wins (LWW) for schema changes
- **Rows**: LWW with row-level granularity
- **Conflicts**: Latest timestamp wins; equal timestamps favour deletions
- **Re-creation**: Rows written before a table was created belong to an earlier table
  of that name, so rows from before a `DROP TABLE` never return

An application that serialises its updates, schema changes included, supplies its
own policy, or composes one from the `RowLWW` functions.

### Replicating Between Nodes

A table is created once and replicated; if each node created it, the later creation
would be a different table, without the rows written to the earlier one before it.

```java
// Node 1: Create and populate
SQLDatabase db1 = SQLDatabase.create("shared", keyPair1, RowLWW::merge);
db1.tables().createTable("data", new String[]{"id", "value"});
db1.tables().insert("data", 1, "hello");  // first column is the primary key

// Node 2: Receive the table from Node 1, then write
SQLDatabase db2 = SQLDatabase.create("shared", keyPair2, RowLWW::merge);
db2.mergeReplicas(db1.exportReplica());
db2.tables().insert("data", 2, "world");

// Merge Node 2's changes into Node 1
db1.mergeReplicas(db2.exportReplica());
```

### Replica Ownership

`mergeReplicas` accepts a replica when its signer is authorised for the owner it is
published under and its signature verifies ([CAD038](https://docs.convex.world/docs/cad/lattice_auth)).
By default, an owner that is an account key, or a self-certifying `did:key`, must be the
signer, and any other owner, such as an account address or a `did:web`, is refused. To
support other owners, supply an owner verifier. It replaces the default and decides for
every owner, account keys included:

```java
// (owner, signer key) -> whether that key may sign for the owner
BiPredicate<ACell, AccountKey> verifier = (owner, key) -> authority.isAuthorised(owner, key);
SQLDatabase db = SQLDatabase.create("shared", keyPair, Address.create(1337), verifier, RowLWW::merge);
```

The verifier must be thread-safe and use authority data already held locally. The same
rule applies to `exportReplica`, which throws if this node's key is not authorised for
its owner, so a node never publishes a replica that its peers would refuse.

### Selective Replication

To apply another rule, such as trusting only known keys, override `acceptsReplica` in a
subclass of `SQLDatabase`. The override also governs this node's own export, so a set of
trusted keys includes the node's own:

```java
@Override
protected boolean acceptsReplica(ACell owner, SignedData<?> replica) {
    return trustedKeys.contains(replica.getAccountKey()) && super.acceptsReplica(owner, replica);
}
```

## Data Types

Convex DB maps between SQL types and Convex lattice types (see [SQL-TYPES.md](docs/SQL-TYPES.md)):

| SQL Type | Convex Type | Notes |
|----------|-------------|-------|
| BIGINT | AInteger | Any CVM integer; read as `NUMERIC` with scale 0 |
| INTEGER | CVMLong | 64-bit signed integer; read as `BIGINT` |
| DOUBLE | CVMDouble | 64-bit floating point |
| VARCHAR | AString | Unicode string |
| BOOLEAN | CVMBool | true/false |
| VARBINARY | ABlob | Binary data |
| ANY | ACell | Any Convex value |

## Architecture

### Lattice Structure

A database map, held wherever the application roots it:
```
AHashMap<AString, Index>
  db-name → {:tables table-store, :config settings}
```

The `:config` section is optional: a map of setting keywords to values, such as
`{:identifiers :lower}` (see [Identifier Case](#identifier-case)). Absent settings
take their defaults, and settings Convex DB does not use are kept.

Where table-store is:
```
Index<AString, AVector>
  table-name → [schema, rows, ctime, live-count, version]
```

A version 0 entry has no `version` field
([CAD039](https://docs.convex.world/docs/cad/convex_sql)).

A replica exported by `SQLDatabase.exportReplica` is
`owner-key → signed(db-name → database)`.

And rows is:
```
Index<ABlob, AVector>
  primary-key → [values, utime, deleted]
```

### Module Structure

```
convex.db             - ConvexDB root lattice component
convex.db.lattice     - SQLDatabase, SQLSchema, SQLTable, SQLRow, RowLWW
convex.db.calcite     - Apache Calcite integration
convex.db.jdbc        - JDBC driver
convex.db.psql        - PostgreSQL wire protocol server
```

## Dependencies

- `convex-core` - Core data structures and lattice infrastructure
- `convex-peer` - Network replication (optional)
- Apache Calcite - SQL parsing, planning, and execution
- Netty - PostgreSQL server networking

## Building

```bash
./mvnw -B -T1C install -pl convex-db -am
```

## Running Tests

```bash
./mvnw -B -T1C test -pl convex-db -am
```

## Examples

### Concurrent readers and writers

[ConcurrentReadsDemo](src/test/java/convex/db/sql/ConcurrentReadsDemo.java)
shows how to share one B-tree database across JDBC connections.
Each of 16 readers reuses two prepared queries against 50,000 rows. About
80% of reads fetch one record by primary key. The rest fetch ten records
in order using a secondary index. Two writers each target 200 updates per
second, including maintenance of a second index on the changing column.

Run the demo from the repository root. The first command installs the
local snapshots needed by the second. In PowerShell use `.\mvnw.cmd`
in place of `./mvnw`.

```bash
./mvnw -B -pl convex-db -am -DskipTests install
./mvnw -B -pl convex-db test-compile org.codehaus.mojo:exec-maven-plugin:3.6.3:java '-Dexec.classpathScope=test' '-Dexec.mainClass=convex.db.sql.ConcurrentReadsDemo'
```

After warm-up, two read-only periods bracket two mixed periods. Compare
their throughput and latency percentiles in microseconds. Each update
increments two adjacent rows in one statement. Every page checks that the
pairs agree, and the final sum must account for every committed update.
The demo runs manually, outside the normal test suite.

Append options to the second command to change the workload.

| Option | Default | Meaning |
|---|---:|---|
| `-Ddemo.readers` | 16 | Concurrent reader connections |
| `-Ddemo.writers` | 2 | Concurrent writer connections |
| `-Ddemo.readRate` | 0 | Target reads per second per reader, zero for continuous reads |
| `-Ddemo.writeRate` | 200 | Target updates per second per writer |
| `-Ddemo.warmup` | 5 | Warm-up seconds |
| `-Ddemo.seconds` | 5 | Seconds per measured period |
| `-Ddemo.checkpointMillis` | 0 | Milliseconds between Convex Etch checkpoints, zero for in-memory operation |

For a paced workload of 16,000 reads and 400 updates per second, append
`'-Ddemo.readRate=1000'`. Latency includes JDBC execution and consuming
the result, excluding the wait for the next request.

For a disk-backed run, append `'-Ddemo.checkpointMillis=1000'` to checkpoint
the database once a second. With Maven's `exec:java`, also append
`'-Dexec.cleanupDaemonThreads=false'` so Maven does not wait for the idle
Etch worker at JVM exit. The demo saves the initial data before measurement.
One background thread checkpoints the host and flushes Etch while readers
and writers continue. JDBC commits become visible immediately. A crash can
lose changes since the last completed checkpoint.

The demo reports the time for checkpoints that changed the root and the
growth of the Etch data during the run. It then checkpoints once more,
closes and reopens the temporary file, and verifies the root hash, the sum
of all amounts and both secondary indexes against every row. The JVM
schedules the file for deletion on exit. On Windows, mapped files can
remain in the temporary directory after exit.

To compare with PostgreSQL, leave checkpoints off and set
`CONVEX_DEMO_PG_URL` to the JDBC URL of a scratch database,
supply `PGUSER` and `PGPASSWORD` if needed, and append
`'-Ddemo.postgres=true'`. The demo creates a uniquely named table and
drops it on exit. The default PostgreSQL table is unlogged and loses its
contents on crash recovery. The PostgreSQL timings include the client
round trip. Convex runs in process.

For a logged table, also append `'-Ddemo.pgLogged=true'`. The demo prints
the effective PostgreSQL settings and leaves them unchanged. To approximate
the one-second Etch durability window, run a dedicated scratch server with
`fsync=on`, `synchronous_commit=off` and `wal_writer_delay=333ms`.
PostgreSQL can flush the write-ahead log sooner. Its documented
[asynchronous commit](https://www.postgresql.org/docs/17/wal-async-commit.html)
loss window is up to three times the writer delay. Etch persists a snapshot
at each interval and writes since the last completed checkpoint are at risk.

### Other examples

- `SQLDatabaseTest` - Database and replication
- `ConvexDriverTest` - JDBC usage
- `PgServerTest` - PostgreSQL protocol
