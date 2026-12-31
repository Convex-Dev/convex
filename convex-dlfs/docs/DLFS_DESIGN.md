# DLFS Design

Decentralised Lattice File System — a content-addressed, CRDT-mergeable filesystem
built on Convex immutable data structures with Java NIO compatibility.

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│           WebDAV / HTTP Clients (curl, OS file manager)      │
└──────────────────────┬───────────────────────────────────────┘
                       │  HTTP (GET, PUT, DELETE, MKCOL, PROPFIND, MOVE, COPY)
                       │
┌──────────────────────▼───────────────────────────────────────┐
│              DLFSServer / DLFSWebDAV                         │
│          (Javalin HTTP + WebDAV protocol)                    │
│  - URL routing: /dlfs/{drive}/{path}                         │
│  - JWT authentication (Ed25519 bearer tokens)                │
│  - DLFSDriveManager: local identity-to-component routing     │
│  - PropfindResponse: RFC 4918 XML responses                  │
└──────────────────────┬───────────────────────────────────────┘
                       │ java.nio.file         Application code
                       │                             │
┌──────────────────────▼────────┐    ┌───────────────▼─────────┐
│ DLFileSystem / DLFSLocal      │    │ DLFSDrive / DLFSEntry   │
│ Optional Java NIO adapter     │    │ Direct component calls  │
└──────────────────────┬────────┘    └───────────────┬─────────┘
                       ├─────────────────────────────┘
┌──────────────────────▼───────────────────────────────────────┐
│                  DLFSDirectory                               │
│      Atomic edits, timestamps and blob persistence           │
└──────────────────────┬───────────────────────────────────────┘
                       │ cursor.updateAndGet()
                       │
┌──────────────────────▼───────────────────────────────────────┐
│       AForkableCursor<AVector<ACell>> Cursor                   │
│      (Atomic mutable reference; no lattice knowledge)         │
│  - Root: standalone drive                                     │
│  - PathCursor: child of a drives map, shaped by DLFSLattice   │
│  - DLFSLocal.merge(other): lattice merge via DLFSLattice      │
│  - fork(): component working state reconciled on sync()       │
└──────────────────────┬───────────────────────────────────────┘
                       │
                       │ Pure functions on AVector<ACell>
                       │
         ┌─────────────┴─────────────┐
         │                           │
┌────────▼──────────┐      ┌─────────▼────────────┐
│    DLFSNode       │      │   DLFSLattice        │
│  (Pure functions) │      │ (Lattice semantics)  │
│                   │      │                      │
│ - merge(a, b)     │◄─────┤ - merge()            │
│ - navigate()      │      │ - zero()             │
│ - updateNode()    │      │ - checkForeign()     │
│ - createFile()    │      │ - path()             │
│ - getUTime()      │      │                      │
└───────────────────┘      └──────────────────────┘
```

### Layer Responsibilities

**DLFSNode** — Pure utility functions for DLFS data structures. No mutable state,
no lattice awareness. `merge(a, b)` is deterministic: uses max of node timestamps
for conflict resolution. `navigate(root, path)` traverses the filesystem tree.

**DLFSLattice** — Lattice abstraction (`ALattice<AVector<ACell>>`). Delegates to
`DLFSNode.merge()` for the actual merge logic. Provides `zero()`, `checkForeign()`,
and `path()` for the lattice cursor hierarchy.

**DLFSDirectory** binds a native directory to a lattice cursor. Drive entries and
the optional **DLFSLocal** NIO adapter share its file and directory edits, clock
and content persister. The cursor can address a standalone root, a slot in a
drives map or a transaction draft. NIO keeps specialised paths for channels,
directory streams and transfers between filesystems.

### Key Files

| File | Location | Purpose |
|------|----------|---------|
| `DLFSNode` | `convex-core/.../lattice/fs/DLFSNode.java` | Pure merge/navigate/update functions |
| `DLFSLattice` | `convex-core/.../lattice/fs/DLFSLattice.java` | ALattice implementation |
| `DLFSLocal` | `convex-core/.../lattice/fs/impl/DLFSLocal.java` | Mutable filesystem (Java NIO) |
| `DLFSDirectory` | `convex-core/.../lattice/fs/impl/DLFSDirectory.java` | Native directory component over a CAD028 root |
| `DLFileSystem` | `convex-core/.../lattice/fs/DLFileSystem.java` | Shared NIO adapter and entry lookup |
| `DLFSEntry` | `convex-core/.../lattice/fs/DLFSEntry.java` | Common operations for live and captured files and directories |
| `DLFSSnapshot` | `convex-core/.../lattice/fs/DLFSSnapshot.java` | Immutable entry with optional bulk path lookup |
| `DLFS` | `convex-core/.../lattice/fs/DLFS.java` | Factory methods |
| `LatticeHost` | `convex-core/.../lattice/LatticeHost.java` | Generic store-backed application root and persistence policy |
| `Regions` | `convex-core/.../lattice/Regions.java` | Component composing children at named region keys |
| `DLFSApplication` | `convex-dlfs/.../dlfs/DLFSApplication.java` | `Regions` component composing DLFS at a configured path, registered with the host |
| `DLFSRegion` | `convex-dlfs/.../dlfs/DLFSRegion.java` | Physical multi-owner DLFS region at an arbitrary lattice path |
| `DLFSDrives` | `convex-dlfs/.../dlfs/DLFSDrives.java` | One owner's map of named drives |
| `DLFSDrive` | `convex-dlfs/.../dlfs/DLFSDrive.java` | Per-drive component and hosted NIO adapter |
| `DLFSServer` | `convex-dlfs/.../dlfs/DLFSServer.java` | Javalin HTTP server lifecycle |
| `DLFSWebDAV` | `convex-dlfs/.../dlfs/DLFSWebDAV.java` | WebDAV route handlers |
| `DLFSDriveManager` | `convex-dlfs/.../dlfs/DLFSDriveManager.java` | Local drive routing, mapping and service adapter |
| `PropfindResponse` | `convex-dlfs/.../dlfs/PropfindResponse.java` | RFC 4918 XML response builder |

## WebDAV Layer

The `convex-dlfs` module provides a WebDAV-compatible HTTP server that exposes DLFS
drives to standard clients — OS file managers, `curl`, WebDAV libraries (Sardine),
and any HTTP client.

### Server Stack

```
DLFSServer (transport lifecycle only)
  ├── Javalin (HTTP framework, virtual threads via Jetty)
  ├── AuthMiddleware (optional Ed25519 JWT bearer tokens)
  ├── DLFSWebDAV (route handlers)
  └── DlfsMcpTools
        └── DLFSDriveManager (local routing policy)
              ├── identity → DLFSDrives component → DLFSDrive NIO view
              └── explicit ephemeral fallback for tests/demos only
```

`DLFSServer` owns the Javalin lifecycle. It binds to loopback by default, applies a
bounded request size, wires authentication middleware (optional), registers WebDAV
routes, and configures Jetty with minimal platform threads (1 acceptor + 1 selector)
since request handling uses virtual threads. Cross-origin access is not enabled by
default.

### Application Component Stack

The developer-facing lattice application stack is independent of HTTP and of the
particular host implementation:

```
LatticeHost<V>                  store persistence, root publication, flush
└── DLFSApplication             Regions component registered with the host
    └── DLFSRegion              physical multi-owner lattice region
        └── DLFSDrives          long-lived component for one owner
            └── DLFSDrive       named drive plus local NIO view
```

A local bootstrap explicitly obtains the root with `LatticeHost.open(...)`.
A networked bootstrap obtains the same root abstraction
from `NodeServer.getHost()`. No application branch depends on `NodeServer`.
`root.sync()` publishes through host policy; component sync stops at its destination.
`flush()` is the separate
store durability barrier. `DLFSDriveManager` is outside this ownership tree because
it is service routing policy and may map identities across several regions or roots.

### URL Structure

```
/dlfs/                              → drive listing
/dlfs/{drive}/                      → drive root directory
/dlfs/{drive}/path/to/file.txt      → file within drive
```

The first path component after `/dlfs/` is always the drive name. Everything after
is the file path within that drive's filesystem. Drive names are per-identity — two
authenticated users can each have a drive called "home" without conflict.

### WebDAV Methods

| Method | Drive-level | File-level |
|--------|-------------|------------|
| `GET` | List drive names | Read file content or one byte range (206) / directory listing |
| `PUT` | Rejected (403) | Write file atomically (201 Created / 204 No Content) |
| `DELETE` | Delete drive | Delete file (tombstone) |
| `MKCOL` | Create drive | Create directory |
| `PROPFIND` | Drive list (207 Multi-Status) | File/directory properties (207) |
| `MOVE` | Rename drive | Move file (read + write + delete) |
| `COPY` | — | Copy file |
| `HEAD` | Exists check | File metadata (Content-Type, Content-Length, ETag) |
| `OPTIONS` | DAV capability discovery | DAV capability discovery |
| `LOCK`/`UNLOCK` | 501 Not Implemented | 501 Not Implemented |
| `PROPPATCH` | 501 Not Implemented | 501 Not Implemented |

Only DAV class 1 is advertised. LOCK, UNLOCK and PROPPATCH fail explicitly: returning
success without enforcing locks or storing properties would give clients a false
correctness guarantee. File MOVE/COPY is supported within one drive; directory
MOVE/COPY currently returns 501 rather than performing a partial operation.

### Authentication

Authentication is optional and controlled by the `PeerAuth` passed to
`DLFSServer.createAuthenticated()`. `createWithAudience()` derives the standard
did:key audience policy from an `AKeyPair`. When authentication is configured:

1. `AuthMiddleware` extracts Ed25519 JWT bearer tokens from the `Authorization` header
2. The token's `sub` claim provides the user identity as a DID string (`did:key:...`)
3. `DLFSWebDAV.getIdentity()` reads this from the request context
4. `DLFSDriveManager` uses the identity to route to that user's drives

When authentication is configured, `requireAuthForWrites` is enabled by default. Mutating operations (PUT,
DELETE, MKCOL, MOVE, COPY) return 401 if no valid token is present. Read operations
(GET, HEAD, PROPFIND) are always allowed.

### Drive Management

`DLFSDriveManager` is the local routing and service layer. `createRouter()` fails
closed for unmounted identities. `mount(identity, drives)` and
`mountAnonymous(drives)` route requests to an owner's `DLFSDrives` component,
whose lattice map is authoritative and whose cached `DLFSDrive` objects are local
views only. `remount(identity, drives)` replaces an identity's component while the
server runs. One manager may therefore span owners, physical regions and hosted
roots without changing the physical `DLFSRegion` model. `createEphemeral()` is the
explicit test/demo mode; it maintains a process-local
`ConcurrentHashMap<String, FileSystem>` keyed by `"{identity}:{driveName}"`.

| Operation | Method | Semantics |
|-----------|--------|-----------|
| Create | `createDrive(identity, name)` | `putIfAbsent` — fails if exists |
| Get | `getDrive(identity, name)` | Returns `FileSystem` or null |
| Delete | `deleteDrive(identity, name)` | `remove` — fails if not exists |
| List | `listDrives(identity)` | Scans keys by identity prefix |
| Rename | `renameDrive(identity, old, new)` | Atomic under the manager lock |
| Seed | `seedDrive(identity, name, fs)` | Unconditional `put` (for testing) |

Use `DLFSDrive.create()` for a standalone component or `DLFS.createLocal()` for
just a local NIO filesystem. The hosted constructor accepts `DLFSDrives` and
opens a view of the registered directory for each drive.

### Request Flow

```
HTTP request
  → Javalin routing
    → AuthMiddleware (extract JWT identity)
      → DLFSWebDAV handler
        → parseDrivePath(ctx): extract drive name + file path from URI
        → getIdentity(ctx): read DID from auth context
        → resolveFilePath(ctx, dp): look up drive, resolve path
        → Standard java.nio.file operations (Files.read, Files.write, etc.)
          → DLFSLocal → DLFSDirectory for native entry edits
```

WebDAV operations go through the NIO filesystem abstraction, apart from whole-file
reads and writes. GET and HEAD read the file entry once and serve its blob through
convex-restapi's `ContentResponse`, so headers and body come from one version of the
file; GET answers a single byte
`Range`, and file responses are not compressed, so lengths and ranges refer to the
stored bytes. PUT streams the body into a `DLFileWriter` and installs it in one
atomic update, checking `If-Match` and `If-None-Match` inside that update, so a body
over the size limit, a failed upload or a failed condition publishes nothing. The MCP
write tool uses `DLFileSystem.writeAllBytes`, also a single install. Each external
transport mutation refreshes the caller-managed timestamp and calls `sync()`. DLFS
itself does not advance that timestamp.

### Publishing Files

`DLFileSystem.install(path, blob, condition)` publishes complete content in one
atomic update of the drive root. Readers see the old file or the new one.
The condition tests the current entry inside that update, at commit for a
streamed write. Use `DLFSCondition.ABSENT` to create a new file,
`REGULAR_FILE` to replace an existing file, or `ABSENT_OR_REGULAR_FILE`
to allow either. All three reject a directory. `ANY` skips the precondition
and reports a directory as a filesystem error. `matching(entryHash)` and
custom predicates also run inside the update.

A failed condition leaves the drive unchanged. Catch `ConditionFailedException`
and use `wasAbsent()` to distinguish a missing entry from a conflicting entry
at the failed check. A fresh lookup could already see another writer's edit.
Install returns the entry it replaced, or null if it created the file. An existing
entry keeps its metadata and unknown trailing fields, as CAD028 requires; the
content is saved to the drive's store before the update, so a retry under contention
redoes only the install.

Installs and channel writes change the drive through a cursor update function, so
the drive around the written file is rebuilt on the cells its cursor holds. A save
of the drive that lands during a write therefore leaves everything but the new
content reclaimable. A channel write prepares its content, and checkpoints it,
outside that update, and installs it only over the file data it was prepared from;
if that data has changed, or the cursor has been switched to its saved cells, the
content is prepared again. A channel write or truncation that leaves a file's
content equal changes nothing, on any kind of cursor; an install always sets the
file's content time.

`newWriter(path, condition)` builds content in bounded memory, saving it to the
drive's store as it arrives, and installs it on an explicit `commit()`. Closing
without commit discards the content, so a source that fails partway publishes
nothing; `write(path, in, condition)` commits only if the stream ends cleanly. Plain
NIO channels keep POSIX behaviour: each write is visible as it lands.

### Content-Type Detection

`DLFSWebDAV.guessContentType()` provides basic MIME type detection for common file
extensions (`.txt`, `.html`, `.json`, `.xml`, `.png`, `.jpg`, `.pdf`, `.css`, `.js`).
Unknown extensions default to `application/octet-stream`.

### PROPFIND Responses

`PropfindResponse` generates RFC 4918-compliant XML using StAX (`XMLStreamWriter`).
Two modes:

- **Drive listing**: Returns a `<multistatus>` with `<collection>` entries for each
  drive name.
- **File/directory**: Returns properties including `<getcontentlength>`,
  `<getlastmodified>`, `<resourcetype>` (with `<collection/>` for directories).

Child entries are included when `Depth: 1` is requested.

## Node Format and NIO Timestamps

The CAD028 node vector is:

```text
[entries data metadata utime tombstones? mtime? ...future-fields]
```

| Slot | Meaning |
|------|---------|
| 0 | Directory `Index<String,Node>`, or nil for a file |
| 1 | File Blob, or nil for a directory |
| 2 | Opaque application metadata |
| 3 | Required Long mutation/merge clock (`utime`) |
| 4 | Optional non-empty directory `Index<String,Long>` of deletion times; nil padding if later fields exist |
| 5 | Optional Long content modification time in epoch milliseconds (`mtime`); absent/nil falls back to `utime` |
| 6+ | Unknown extension fields, accepted and preserved |

Exactly one of entries and data is non-null. Legacy four- and five-field nodes
remain readable without rewriting. Local edits materialise `mtime` when needed;
merge does not synthesise an extension. The upgrade from legacy nodes is one-way
(see [Upgrading Is One-Way](#upgrading-is-one-way)). Empty tombstone indexes remain
invalid; an unused slot is omitted or padded with nil.

When effective `mtime` equals `utime`, writers may store nil in the `mtime` slot
or omit it as an optional size optimisation. Truncation is safe only when no
unknown trailing fields exist: retain five fields if tombstones are present,
otherwise remove the unused tombstone padding too and retain four. These forms
have the same timestamp meaning but different encodings and hashes; this is a
writer choice, not automatic normalisation during reading or merging. Before a
later metadata-only edit advances `utime`, the old effective `mtime` must still
be materialised so it remains unchanged.

Content writes and truncation set both times to the supplied operation time.
Metadata edits and renames preserve `mtime` while updating `utime`. Directory
`mtime` tracks immediate entry creation, removal and replacement, not edits to a
descendant's contents; ancestor `utime` still propagates. Setting NIO modification
time changes `mtime` to the requested value and stamps `utime` with operation time.
Merge ordering uses only `utime`. Directory metadata, `mtime` and future extension
fields come from the node selected by that ordering, with own-value preference on
ties; they are not independently merged.

No access, creation or status-change time is stored. NIO reports access time as
`mtime` and creation time as the epoch. Unsupported time setters cause no writes.
`COPY_ATTRIBUTES` and moves preserve `mtime`; ordinary copies use destination
operation time. Recursive DLFS copies share unchanged descendant nodes, including
their timestamps, and stamp only the new top-level entry.

Same-drive moves perform one atomic cursor update, including when paths come from
different component views of that working drive. Components retain the working
root and region/owner/drive path in `DLFSLocation`; forks have distinct identities.
Opaque cursor projections cannot infer aliases: lower-level adapters must retain
and pass the same logical location when constructing views.

For path comparisons across open handles use `sourceFs.localPath(target)`.
It returns an absolute, normalised `DLPath` on the source handle, or null for
an independent drive. The destination need not exist. Convert both paths to
the same handle before testing equality or containment with `startsWith`.
Keep the permissions and root restrictions of each original endpoint.
Pass the original paths to `Files.move` or `Files.copy` directly.

Moves from a read-only DLFS drive to another DLFS drive fail before creating
or replacing the destination. Use `Files.copy` to recover historical contents.
Moves between native drives publish a snapshot at the destination before
conditionally deleting that same source value. If the source changes meanwhile, both versions
remain and the move reports an error. Such moves cannot honour `ATOMIC_MOVE`.
Different NIO providers use Java's generic copy/move path. Copies of directories
are shallow unless `DLFSOption.RECURSIVE` is supplied between DLFS drives.
A shallow copy from a read-only view into a native drive creates an empty
directory with the source metadata. It never lists the children or generates their contents.
This works even when the view contains cycles. A recursive copy of a cyclic
directory raises `FileSystemLoopException` and leaves the destination unchanged.

### Upgrading Is One-Way

Readers without `mtime` support (convex-core 0.8.17 and earlier) accept only
four- and five-field nodes. A current implementation reads such a drive without
rewriting it, but its first ordinary write extends every node on the written
path, the root included, because ancestors keep their `mtime` while their `utime`
advances. An older reader then rejects the drive at its root. It cannot open the
drive, and as a replica its merge falls back to its own value, so it stops
receiving updates without reporting an error.

Operators should therefore:

- **Back up before upgrading.** Copy the store (for example the closed Etch file)
  before the first start with a current version. The only way back is to restore
  that copy, and writes made after the upgrade are lost unless another replica
  holds them.
- **Upgrade every replica of a drive together.** An upgraded replica merges legacy
  state from an older one; the reverse does not hold.

Readers from this version on accept and preserve unknown trailing fields, so a
later trailing extension does not make drives unreadable to them.
`DLFSCompatibilityTest` reads fixtures written by 0.8.17 and by the current
writer, and checks that a first write extends the path to the root.

## Merge Semantics

### Deterministic Merge

`DLFSNode.merge(a, b)` takes two arguments. The merge timestamp is derived
deterministically as `max(getUTime(a), getUTime(b))` — no external timestamp needed.

- **Files**: Newer timestamp wins. Equal timestamps: `a` preferred.
- **Directories**: Live entries merged recursively via `Index.mergeDifferences()`.
- **Metadata**: Position 2 is an opaque, nullable `ACell`. DLFS does not interpret or
  recursively merge it; metadata follows the containing node's timestamp ordering, with
  `a` preferred on a tie. A metadata-only mutation must therefore update the node timestamp.
- **Tombstones**: A directory node keeps deletions in a separate tombstone index
  (deleted child name → deletion timestamp), held as an optional 5th node element.
  An empty slot is omitted, or null padding before extension fields. Live entries and
  tombstones are merged independently, then reconciled: a tombstone whose timestamp is
  newer than a live child deletes it; a newer creation resurrects the name.
- **Directional ties**: equal-timestamp conflicts prefer `a`, the current local (`own`)
  value. This includes unequal files and live-versus-tombstone conflicts. Merge is
  therefore intentionally not fully commutative; callers must preserve own/foreign
  direction. A local mutation replaces equal-timestamp local state and must remain
  `own` when an older snapshot is merged back.
- **Idempotency**: `merge(a, a) == a`.

### Deleting and reusing a directory name

A deletion competes with the directory entry in its parent. If a newer
directory wins, its whole tree survives, including older files and its own
child tombstones. Moving a directory to a deleted name stamps the moved
directory and leaves a tombstone at the source. The move preserves the
timestamps of its children.

**Known limitation.** Recursive directory merge and whole-directory deletion
can give different results depending on merge order, even with distinct
timestamps. Consider three snapshots of the same parent.

| Snapshot | State at `work` | Update time |
| --- | --- | --- |
| A | Directory containing `old` | 10 |
| B | Tombstone for `work` | 20 |
| C | Directory containing only `new` | 30 |

Merging A with B first removes the old directory. Merging that result with C
leaves only `new`. Merging A with C first combines both files in a directory
stamped 30. That entire directory then wins against B. A file at `work`
in B instead of a tombstone produces the same issue.

This limits the associativity guarantee in [CAD024](https://docs.convex.world/docs/cad/data_lattice)
under the current [CAD028](https://docs.convex.world/docs/cad/dlfs) rules.
If a replacement must exclude every previous child, use a fresh directory
name until all replicas carrying the old version have been accounted for.

### Metadata Contract

Node metadata is deliberately application-defined, while following these interoperability
and safety conventions:

- `nil` means no metadata. Any other value must be an immutable CAD value (`ACell`).
- Extensible structured metadata should use a map with stable, namespace-qualified keys;
  consumers must ignore keys they do not understand.
- Metadata readers must validate their own schema and impose suitable size and depth limits
  before processing values received from another replica.
- Core DLFS operations treat metadata as an opaque leaf and do not traverse it merely to
  merge directory contents.
- `DLFSNode.withMetadata(node, metadata, timestamp)` is the standard immutable update helper;
  the supplied timestamp participates in normal node conflict resolution.

Applications that need field-level or custom metadata convergence should place an explicit
lattice value in the metadata slot and perform that merge at their application boundary;
DLFS itself guarantees only whole-slot last-write-wins behaviour.

### Mutation and Merge Timestamps

| Timestamp | Source | Used For |
|-----------|--------|----------|
| **Mutation timestamp** | Component's `Supplier<CVMLong>` | Creating new files, directories, tombstones |
| **Merge timestamp** | `max(getUTime(a), getUTime(b))` | Conflict resolution during merge |

These are deliberately separate. The application supplies mutation time through a
clock function, shared by drives and their NIO adapters. DLFS consumes that timestamp
exactly and never derives a later mutation time from stored nodes or tombstones.
The default supplier reads wall-clock time; an application can supply its own clock.
Forks and transaction views retain the same supplier.

The merge timestamp is always derived from the data being merged. The region also
binds its clock and allowed future skew to `DLFSLattice.withClock` for admission of
incoming nodes during reconciliation. This does not rewrite incoming timestamps.
The low-level standalone `DLFSLocal` API retains its legacy context-based clock;
component-backed adapters use the explicit supplier instead.

## API

### Unsigned drive records

A drive can start anonymously, acquire a name and owner, and keep its open
files throughout. The immutable snapshot returned by `DLFSDrive.value()` is
an `AHashMap<Keyword,ACell>`. Code that used the previous vector value should
call `drive.root()`. The component's storage, sync result and transaction
drafts now use the complete record.

| Field | Meaning |
|---|---|
| `:root` | Required [CAD028](https://docs.convex.world/docs/cad/dlfs) directory node |
| `:timestamp` | Required 64-bit integer giving the drive version time |
| `:owner` | Optional canonical base [DID](https://docs.convex.world/docs/cad/did) |
| `:name` | Optional drive name |

```java
var drive = DLFSDrive.create();
var fs = drive.fileSystem();
Files.writeString(fs.getPath("/readme"), "First draft");
var anonymous = drive.value();
drive.setIdentity(DID.forKey(keyPair.getAccountKey()), "notes");
var signed = keyPair.signData(drive.value());
var copy = DLFSDrive.fromRecord(signed.getValue());
Files.writeString(copy.fileSystem().getPath("/readme"), "Revised draft");
```

`setName(String)` and `setOwner(AString)` also work independently. Passing null
removes that field. Changing identity preserves the directory and file hashes.
A filesystem edit shares the operation's timestamp. A changed identity or a
new version combining concurrent edits takes the application clock as given.
Supply a clock that advances between versions when receivers need to order them.

`copy()` creates an independent working copy sharing the same immutable data.
`fork()` instead publishes back to its source on sync. Concurrent filesystem edits
use DLFS reconciliation. A one-sided identity change survives concurrent file
edits. Competing changes to the owner and name pair fail with
`MergeConflictException` and preserve both working versions.

Use `DLFSDrive.wrap(cursor)` for an existing record or
`DLFSDrive.connect(cursor, persister, clock)` for explicit blob checkpointing and
time. Use `DLFSDrive.wrap(Cursors.immutable(record))` to reopen a fixed version.
To adopt an existing directory, call `DLFSDrive.fromRecord(DLFSDriveRecord.create(root))`.
Record validation checks the directory header without traversing its descendants.

The owner and name identify the subject. Anyone can edit an independent copy and
sign their own version. Before accepting a version for a particular drive, check
the record's owner and name against the intended identity and verify the signer
under the [owner rule](https://docs.convex.world/docs/cad/lattice_auth).
The [signed draft example](../../convex-core/docs/LATTICE_APPLICATIONS.md#timestamped-publication)
shows how to batch edits and sign only on request or sync.

The published `:fs` registry still stores directories and drive tombstones in the
signed owner map. A registered drive derives its name from the slot, its timestamp
from the directory and its owner from the registry key when available. Public
keys give `did:key`, account addresses give numeric `did:convex` DIDs, and
canonical DIDs pass through. Other local owner keys leave the DID absent.
Rename through the registry or take a detached copy to change identity freely.
The registry signature covers the owner map as before.

### Live entries

`DLFSEntry` is the common file and directory API. A drive is the root
`ADLFSMountedEntry`. Resolve a path once to keep a live handle to that name,
even before the file exists. Calling `snapshot()` on a component returns
a component fixed at the observed version. A missing name gives a component
whose `exists()` stays false. Use `entry()` for just the immutable filesystem
projection (`DLFSSnapshot`), or null for a missing name.
Moving a file leaves the handle at its old path. Reusing that name makes the
new file visible through the same handle.

```java
var drive = DLFSDrive.create();
var docs = drive.createDirectory("docs");
var file = docs.createFile("notes");
var before = file.snapshot();
drive.execute(draft -> {
    var edit = draft.resolve("docs/notes");
    edit.setData(Blob.fromHex("6869"));
    edit.setMetadata(Strings.create("text/plain"));
});
ABlob bytes = file.data(); // 0x6869, while before is still empty
String text = Files.readString(file.path()); // "hi", first use of NIO
```

A snapshot keeps its descendants even if the original name is deleted or
the mount closes. It needs no parent. Store-backed data still needs an open
store. A live entry can be read-only and continue to change. A snapshot
rejects edits. Capturing it again preserves the version.

Capture is an immediate read. It does not start a transaction, take an
exclusive claim, sign or publish. A native directory shares its immutable
node. A database view can capture its table state now and render a row only
when its bytes are requested. Use `toNode()` for explicit export to CAD028.

Choose the scope before capture. A file or directory snapshot contains the
selected subtree without the parent drive or name. A drive snapshot includes
the whole drive record with its owner and name. A registry snapshot fixes
all of one owner's drives together. A region snapshot also keeps the signed
envelopes. Derive related reads from the same snapshot when they must agree.

Resolving names, reading, editing, streaming and taking snapshots all work
without mounting a filesystem. `DLPath` carries logical names. Its binding
supplies the NIO adapter when requested through `drive.fileSystem()`,
`path.getFileSystem()` or a Java API such as `Files.readString`. The adapter
sees the same working state immediately. An individual directory snapshot
can also be mounted as its own root.

```java
var directory = docs.snapshot();
try (var fs = DLFS.mount(() -> directory)) {
    String note = Files.readString(fs.getPath("/notes"));
}
```

For [durable history](../../convex-core/docs/LATTICE_APPLICATIONS.md#keeping-history)
keep each selected `drive.snapshot().value()` reachable from the retained
application root. Use `frozen.fork()` for temporary work on a captured
`DLFSDrive`. It shares the initial record and accepts local edits, transactions
and further snapshots. A nested fork can sync into this working copy.
Calling `work.sync()` targets the immutable snapshot, so it throws
`ReadOnlyCursorException` and leaves the edits intact.

```java
try (var frozen = DLFSDrive.wrap(Cursors.immutable(previousRecord));
     var work = frozen.fork()) {
    Files.writeString(work.resolve("docs/notes").path(), "revised");
    // Inspect the result or capture work.snapshot() before discarding the fork.
}
```

Use `frozen.copy()` for an independent writable drive with no sync destination.
Merging an old record into the current drive applies normal reconciliation
and can preserve later edits and deletions.

To edit just one native [CAD028](https://docs.convex.world/docs/cad/dlfs)
node, fork the file or directory snapshot. The fork starts with the same
immutable node. A file can change its bytes and metadata. A directory
becomes the root for its descendants, including creates, moves and deletes.

```java
var original = drive.resolve("docs").snapshot();
var work = original.fork();
work.resolve(Strings.create("notes")).setData(Blob.fromHex("6869"));
var revised = work.snapshot();
```

The detached fork has no parent name, signer or blob persister. It uses
the local clock for edits. Nested forks can sync into the working copy.
The original snapshot refuses publication. To rename or delete the captured
entry itself, fork its parent directory. To keep the drive's clock and
incremental persistence for large writes, fork the drive and resolve the
entry there.

For an edit to publish back to the live drive, fork or transact on the drive.
A live entry bound outside the callback still edits its original drive.
Entry edits wrap IO failures in `UncheckedIOException`. Streaming methods
report `IOException`. Use a private fork for one-shot input because an
optimistic transaction may retry its callback.

Strings and `DLPath` use filesystem navigation. Lattice requests supply
literal names, one per segment. Both address the same logical tree.
The drive's `value()` is its backing state. A descendant's `value()` is
the selected node and can materialise a whole virtual subtree. Prefer
`snapshot()` for lazy access. A read-only mount keeps its edits disabled.

### Large files and working memory

For large writes, supply a disk-backed persister such as an open Etch store
or `host::persist` when connecting the drive or its enclosing region. Stream
from the source so the caller never has to hold a full byte array or blob.

```java
var drive = DLFSDrive.connect(recordCursor, store, Utils::getCurrentTimestampCell);
try (var input = Files.newInputStream(sourcePath)) {
    drive.resolve("archive.bin").write(input);
}
```

For generated data use `file.newWriter(DLFSCondition.ANY)` in a
try-with-resources block. Write in chunks and call `commit()` when complete.
Closing without committing leaves the previous file in place. The writer
persists completed blob branches every 1 MiB, even before the file becomes
visible. Etch returns soft references so the JVM can reclaim saved branches
under memory pressure. Keep the store open while using those values. With
no persister the entire blob stays in memory. An in-memory store also
retains data on the heap.

For data already in a native working copy, `file.persist(store)` saves the
selected entry and `drive.persist(store)` saves the whole working drive.
Release old snapshots and input buffers that still refer to the original
data. Waiting until the end to persist a large file leaves the full write
in memory during construction. Saving cells alone neither publishes a fork
nor retains a durable application root. Follow the host's
[persistence policy](../../convex-core/docs/LATTICE_APPLICATIONS.md#retention-durability-and-networking)
for retention and recovery.

### Custom drives and Java NIO

`ADLFSDrive<V>` exposes the directory projection through `entry()` and
a Java NIO filesystem through `fileSystem()`. Custom drives implement
`rebind(cursor)` for a fresh binding. Derive reads and edits from the supplied
cursor, including children resolved later. The default adapter uses that same
binding for NIO operations, including edits inside a transaction draft.

A drive starts read-only. To support edits, report the binding's writability
through `isReadOnly()` and implement the relevant component operations.
For example, a flat map can implement just the conditional `install` operation.
That enables exclusive creation, replacement, seekable writes, append,
truncation and copying files into the map. Deletion and renaming still
require their own operations. The drive can keep its application data format.

Channel writes update the working copy in chunks. Use `newWriter` and
`commit()` to replace a whole file atomically. For large files supply a content
persister so finished blob branches can leave working memory as the writer
grows. Forking the filesystem uses the component's fork. Sync publishes
according to that component's rules.

The generic adapter can also create a shallow directory copy when the target
supports directory creation. Recursive directory copies and `COPY_ATTRIBUTES`
need a native destination. Cross-drive moves require two native drives so
the source can be deleted conditionally.

### Directory watches

**Experimental in 0.8.21.** This applies to `watchChanges`, the DLFS
`WatchService` implementation and the HTTP event stream, including its
embeddable handler. The API and delivery guarantees may change.

A watch observes commits at one working location. This includes component
edits, NIO and WebDAV writes, and incoming merges that change the local view.
A private draft stays private. Its parent sees the published result on sync.
Registration has no initial listing and starts no replication.

```java
var drive = DLFSDrive.create();
var docs = drive.createDirectory("docs");
var changes = new java.util.concurrent.ConcurrentLinkedQueue<DLFSChange>();
try (var watch = docs.watchChanges(changes::add)) {
    docs.createFile("notes");
    System.out.println(changes.remove()); // CREATE, notes
}
```

The callback receives one immediate child name per visible change. A nested
edit modifies the containing child directory. A rename gives a deletion and
a creation. Changes to the watched directory's own metadata or deletion
history alone are silent. The native watch follows the path, sending
`INVALIDATED` when the directory disappears and `OVERFLOW` on recreation.
Keep callbacks short and close the watch explicitly. The usual
[component watch rules](../../convex-core/docs/LATTICE_APPLICATIONS.md#watching-local-changes)
apply, including synchronous callbacks and possible out-of-order concurrent delivery.

NIO clients can register an existing directory on its own filesystem.

```java
var fs = drive.fileSystem();
try (var service = fs.newWatchService()) {
    var key = fs.getPath("/docs").register(service,
        java.nio.file.StandardWatchEventKinds.ENTRY_CREATE);
    docs.createFile("another");
    var ready = service.take();
    for (var event : ready.pollEvents()) System.out.println(event.context());
    if (!ready.reset()) System.out.println("Directory no longer watched");
}
```

Create, modify and delete events carry relative paths. Each key buffers up
to 512 events. On `OVERFLOW`, refresh the listing. Removing the directory
invalidates the key. Register again if it returns. Closing the filesystem
closes its watch services. Live read-only components can be observed. Fixed
snapshots and supplier-only mounts have no working location to watch.

Native directories compare the changed entries of their live indexes.
Virtual drives compare the immediate children of two projections without
exporting their subtrees. Return equal snapshots for unchanged children to
avoid conservative modification notices. A custom drive can override
`watchDirectory` for a cheaper comparison.

#### HTTP event stream

The DLFS server has this endpoint only when it is enabled, with `http.watch: true`
in the configuration file or `server.setWatchEnabled(true)` before starting.
It is off by default.

`GET /api/v1/dlfs/watch/{drive}/{path}` with `Accept: text/event-stream`
watches an existing directory. Omit the path for the drive root. The server
uses WebDAV's identity routing. Omit credentials for anonymous mounts or send
the same bearer token as for WebDAV. Invalid credentials are rejected.
The endpoint accepts DLFS filesystems only and limits each server to 128
simultaneous streams.

```text
: ready

data: {"kind":"create","name":"notes"}

data: {"kind":"modify","name":"notes"}

data: {"kind":"delete","name":"notes"}

data: {"kind":"overflow"}

```

Start a fresh listing after the ready comment and after any overflow.
Treat events as hints to recheck names. There is no replay or global ordering.
The server sends idle comments every 15 seconds. A removed directory, expired
credential or server shutdown ends the stream. On reconnect, establish a
new baseline. For retained versions use [component history](../../convex-core/docs/LATTICE_APPLICATIONS.md#keeping-history).

To embed the feed on a separate Javalin server, share one `DLFSWatchAPI`
and supply a directory and an access check for each request. For example,
an application with a request-specific `mayRead` policy can register

```java
var streams = new DLFSWatchAPI();
var directory = drive.fileSystem().getPath("/docs");
routes.get("/updates", ctx ->
    streams.watch(ctx, directory, () -> mayRead(ctx, directory)));
```

The check runs before registration and before each batch or idle comment.
It should cover both the current credentials and the binding of the directory.
The handler waits on the request thread, so use virtual threads. Call
`streams.close()` before stopping the server to wake idle subscribers.

### Read-only filesystem views

A `DLFSView<V>` renders a cursor over any
application state as a live read-only drive. For a single file or directory
without a mount, use `DLFSEntryComponent<V>` with a function from the captured
value to a `DLFSSnapshot`.

A virtual entry can be lazy or cyclic. Forking a detached virtual projection
is unsupported. Fork the backing component if it supports edits, or explicitly
export a finite subtree with `toNode()` to work on a native copy.

An adapter backed by host files or another external service must define
how it captures a stable version or refuse capture. A cursor snapshot alone
cannot freeze an external resource. Lattice transactions can retry an edit
and cannot undo external effects. Keep host writes out of projections and
retryable callbacks. Make any external publication an explicit operation
with its own authority and failure handling.

Use `subtree` to give a directory its own root. The mount follows the path
through changes, including deletion and recreation. Closing it leaves the
source drive open.

```java
try (var docs = drive.subtree("/docs")) {
    String text = Files.readString(docs.fileSystem().getPath("/readme"));
}
```

Entries can come from different implementations. For example, mount a native
drive alongside a [SQL schema](../../convex-db/README.md#filesystem-views).

```java
try (var database = schema.asDrive();
     var fs = DLFS.mount(() -> DLFSEntry.directory(Map.of(
         Strings.create("files"), drive,
         Strings.create("db"), database)))) {
    String note = Files.readString(fs.getPath("/files/readme"));
    String row = Files.readString(fs.getPath("/db/users/1.cvx"));
}
```

Each lookup captures the root once. `DLFSEntry.directory` captures each live
child at construction, omits absent entries and reuses a single capture for
repeated references to the same handle. Independent children may be sampled
at different times. For one point in time, derive the children from a single
immutable root. If coordinating edits requires exclusion, use an existing
transaction boundary covering the participating writers.

A directory supplies distinct path segments through `names()` and resolves
one segment through `child(name)`. A generated
file can defer computing `data()` by returning false from `isDirectory()`.
Override `size()` as well if the byte length is available without rendering.
A read-only channel on a projected drive retains the bytes it opened, even
if the component supports edits. Writable channels and native channels read
the current contents at their path.

The component's `value()` exposes its backing state. To share a read-only
projection of a writable drive, give readers `DLFS.mount(() -> drive)`.
The supplier grants no editing authority. Sharing `drive.fileSystem()`
directly gives access to the operations supported by that drive.

### Entry semantics

When adapting an earlier immutable `DLFSEntry` implementation, implement
`DLFSSnapshot` and return `DLFSSnapshot` from `child(name)`. Use
`DLFSSnapshot.PathResolver` for bulk lookups. The stored format is unchanged.

| Earlier call | Current API |
|---|---|
| `component.snapshotComponent()` | `component.snapshot()` |
| `file.snapshot()` for a nullable filesystem projection | `file.entry()` |
| `file.snapshot()` for a native vector | `file.toNode()` |
| `file.snapshot() == null` to check absence | `!file.exists()` or `!frozen.exists()` for a captured version |

`DLFSEntry.of(node)` wraps a native [CAD028](https://docs.convex.world/docs/cad/dlfs)
node and `toNode()` returns that same node, including tombstones and any
extension fields. Native children of virtual directories retain that property.
For other children, the exporter reads the entry operations below. Return
`DLFSEntry.of(node)` from `child(name)` when a subtree already has a native
representation that must survive export intact.

| Entry operation | Native meaning | Default for a virtual entry |
|---|---|---|
| `data()` | File bytes, null for a directory | Null |
| `size()` | Byte count, zero for a directory | Derived from `data()` |
| `metadata()` | Opaque application value | Null |
| `modified()` | Effective content modification time | Zero |
| `updated()` | Update time used for merge ordering | `modified()` |
| `identity()` | Null | Null |

For example, a graph view can expose the same person at both
`/people/alice` and `/teams/research/lead`. Return the same stable key from
`identity()` at both paths. Within that mount, `Files.isSameFile` recognises
the alias and NIO exposes the key through `fileKey()`. Include the source
in the key when composing independent datasets. Two native paths remain
distinct even if they share an identical node and hash.

Requesting a virtual node or hash can render the entire requested subtree.
An exported virtual directory takes the latest update time among itself and its
children while preserving its own modification time. Cloning renders a
detached, writable tree. Each alias becomes a separate path in the copy.
Only finite trees can be exported. Cyclic views must return stable identities
or reuse directory objects so export can detect a repeated ancestor and
report `FileSystemLoopException`. Methods without checked exceptions wrap
it in `UncheckedIOException`.

### Path lookup

Use `fs.entry(path)` to read a file or directory without exporting its
descendants. Native and mounted filesystems resolve relative paths from the
mount root and normalise `.` and `..` before lookup. The same `DLPath` can be
reused across edits. Each operation reads the current tree.

Path comparison works on the names as written. For example, `docs/note`
and `/docs/note` are distinct paths even though both resolve to the same
entry from the drive root. The absolute path ends with `note` and
`docs/note`. A suffix beginning with `/` must match the entire path.

For a captured entry, `entry.resolve(path, start)` walks a normalised path
from the given segment. An empty suffix returns that entry. Implementing
`child(name)` is sufficient for ordinary directories. Implement
`DLFSSnapshot.PathResolver` when the backing data can answer several segments
in one operation.

For example, a custom database resolver mounted under `/db` receives the full path
`/db/users/1.cvx` and `start == 1` in `resolveRemaining`. Use
`path.getCVMName(start)` for the table and `path.getCVMName(start + 1)`
for the filename. A resolver can also delegate the remaining names to
another captured entry via `child.resolve(path, start + 1)`. Return null
for a missing entry and throw `NotDirectoryException` if a file blocks
further traversal.

Native subtrees support bulk lookup automatically. Their containing
[cursor](https://docs.convex.world/docs/cad/cursors) supplies the working
state. DLFS maintains the [node format](https://docs.convex.world/docs/cad/dlfs),
including ancestor times and directory tombstones, during edits.

### Factory Methods

```java
// Standalone drive with its own lattice cursor
DLFSLocal drive = DLFS.create();

// A drive in a lattice, opened through its owner; large NIO writes persist
// incrementally through the region's store
DLFSDrive drive = region.drives(owner).createDrive("myDrive");
DLFileSystem fileSystem = drive.fileSystem();

// Alias for a standalone local drive
DLFSLocal drive = DLFS.createLocal();
```

### Java NIO Filesystem

Standard Java NIO operations work transparently:

```java
var drives = DLFSDrives.create(() -> operationTimestamp);
DLFileSystem drive = drives.createDrive("home").fileSystem();

Path file = Files.createFile(drive.getPath("readme.txt"));
Files.write(file, "hello".getBytes());
Files.createDirectory(drive.getPath("subdir"));

// Read back
byte[] data = Files.readAllBytes(drive.getPath("readme.txt"));
```

### Fork and Sync

`fork()` creates an isolated working copy: a component with its own working state
whose publication reconciles with `DLFSLattice`.
Changes are invisible to the original until `sync()` merges them back via
lattice merge:

```java
DLFSLocal drive = DLFS.create();
Files.createDirectory(drive.getPath("/data"));

// Fork for isolated batch operations
DLFSLocal batch = drive.fork();
Files.writeString(batch.getPath("/data/file1.txt"), "Batch write 1");
Files.writeString(batch.getPath("/data/file2.txt"), "Batch write 2");

// Original doesn't see changes yet
assert !Files.exists(drive.getPath("/data/file1.txt"));

// Sync merges all changes atomically via lattice merge
batch.sync();

// Now visible
assert Files.exists(drive.getPath("/data/file1.txt"));
```

### Replication

```java
DLFileSystem driveA = DLFSDrives.create(() -> timestampA).createDrive("home").fileSystem();
DLFileSystem driveB = DLFSDrives.create(() -> timestampB).createDrive("home").fileSystem();

// Make changes to both
Files.createFile(driveA.getPath("fileA.txt"));

Files.createFile(driveB.getPath("fileB.txt"));

// Merge B into A — both files present after merge
driveA.replicate(driveB);
```

### Content Addressing

```java
Hash rootHash = drive.getRootHash();           // Content hash of entire tree
AVector<ACell> node = drive.getNode(path);     // Get raw node at path
```

## Lattice Integration

### Cursor-Backed Drives

A `DLFSLocal` is backed by an `AForkableCursor<AVector<ACell>>` which may be a
standalone `Root` or a child cursor navigated from a parent drives map. Components
create absent drives explicitly and supply their merge policy:

```java
// Connect a collection of named drives
AForkableCursor<AHashMap<AString, AVector<ACell>>> drivesRoot =
    Cursors.root(Maps.empty());
DLFSDrives drives = DLFSDrives.connect(drivesRoot, store);

// Create a named drive if absent and use the
// containing application's store as its persister
DLFileSystem drive = drives.getOrCreateDrive("myDrive").fileSystem();

// File operations automatically update the cursor, which propagates
// up through the lattice hierarchy
Files.createFile(drive.getPath("data.txt"));
```

### WebDAV Access

See [WebDAV Layer](#webdav-layer) above for the full HTTP server architecture.
WebDAV serves drives over the same lattice cursors as other views of them, such as
the [DLFSBrowser](#dlfsbrowser), so a change made through one is seen by all.

### Hosted Components and Network Sync

`LatticeHost` is the generic store-backed application boundary in `convex-core`.
It may be created directly over a local `AStore`, or exposed by `NodeServer` for a
networked application. A physical `DLFSRegion` can be connected at the root or at
any nested lattice path without depending on NodeServer:

```java
var host = LatticeHost.open(store);
var app = host.addApplication(new DLFSApplication(host, ownerKeyPair::signData,
    Keyword.intern("documents")));
var node = new NodeServer<>(host);
node.launch();
DLFSDrives drives = app.drives(ownerKeyPair.getAccountKey());
DLFSDrive drive = drives.createDrive("home");
Files.writeString(drive.fileSystem().getPath("/data.txt"), "value");
app.sync();
node.getHost().sync();
```

For a non-networked host, explicitly open `LatticeHost.open(store)`,
and register `root.addApplication(new DLFSApplication(root, ownerKeyPair::signData))`.
There is no hidden-host factory: retain the root and publish with `root.sync()`.

`DLFSDriveManager.mount(identity, drives)` exposes owner components to WebDAV and
MCP and remains the place for local mappings that span owners, physical regions
or hosted roots. `DLFSServer` owns transport only and never owns the application,
host or store lifecycle. Supply a completion callback when creating the manager
to choose publication after successful mutations, for example
`new DLFSDriveManager(drives, () -> { app.sync(); root.sync(); })`.
The callback belongs to service wiring; domain components know only their cursors.
The component hierarchy passes its `Persister`, normally the host's store, to each
drive's `DLFSLocal` adapter, while `sync()` remains the explicit publication and replication
boundary. NIO channels install store-backed references every 1 MiB written,
including overwrites. File writers save content at the same interval before
their single install. Neither operation selects retained GC roots. A region, drive collection or
drive `fork()` is a temporary working component and only merges logical changes when
explicitly synced.

## Production Readiness

### Current State

| Component | Status |
|-----------|--------|
| DLFSNode (pure merge/navigate) | ✅ Robust core, bounded foreign validation |
| DLFSLattice (lattice semantics) | ✅ Robust core, directional tie semantics |
| DLFSLocal (Java NIO filesystem) | ⚠️ Focused API; unsupported operations fail explicitly |
| Cursor-backed drives | ✅ Working (AForkableCursor) |
| Factory methods (create/connect) | ✅ Implemented |
| Fork/sync batch operations | ✅ Implemented |
| Deterministic merge (no time param) | ✅ Implemented |
| DAV class 1 server | ✅ Working, bounded and loopback by default |
| DLFSBrowser GUI | ✅ Working (lifecycle managed) |
| Standalone multi-drive management | ✅ Working in process (GUI + WebDAV) |
| Cursor-backed drive registry | ✅ Atomic create/rename/delete with explicit sync |
| Hosted DLFS components | ✅ Generic root parent, arbitrary region path, owner drive maps, temporary forks |
| DLFSBrowser on the desktop's P2P node | ✅ Shared by its windows, not published |
| Network replication via NodeServer | ⚠️ Signed owner maps; peer selection and bootstrap orchestration remain limited |

### DLFSBrowser

The DLFSBrowser shows the user's [owner-signed drives](#owner-signed-drives), which
Convex Desktop's P2P node keeps at `[:local <node key> :drives :fs]`. The node
does not publish that slot ([Local state](../../convex-p2p/README.md#local-state)).
If the node's root lattice has the `:fs` region, the browser also offers the drives there,
apart from the local ones. Whether that region is replicated is the node's setting, not
the browser's. Every browser window works on the same drives. A browser can instead open
a store file, which it saves itself. It has no key of its own.

The user picks an owner from the keys in their key ring. The browser shows that
owner's drives and signs each change with their key. Until the key is unlocked,
the drives are read-only. With no owner picked, it shows every owner's drives in
the store, read-only, each named with the start of its owner's key.

A WebDAV server starts alongside, serving the drives shown to programs on the same
computer, live and without a login. The status bar shows where the drives are, the WebDAV URL,
and UNC path (Windows). The server routes to one of two components:

- **Read-only, as it starts:** the drives over a read-only cursor, with nothing to
  sign with. A change is refused with `403 Forbidden`, or a tool error over MCP.
- **The browser's own drives, once the user allows changes:** other programs can
  change files and create, rename and delete drives, each change signed by the
  owner. This ends when the user turns it off, or when the owner or store changes.
  It is never saved, and is offered only while the user can change the drives.

Drive management: create, delete, and switch drives via the UI.

### Persistence

Component-backed drives obtain the root component's `Persister`, normally the host's
store, and save through it rather than through separate persistence adapters. `DLFSDriveManager.sync()` marks the explicit publication boundary.
Persisting immutable blob structure before that boundary replaces direct references
with soft references but does not select a GC root. The filesystem neither owns nor
closes the supplied store.
Mounted manager routes may adapt multiple owners' `DLFSDrives` components.
Standalone drives (via `DLFS.createLocal()`) and the two-argument cursor factories
remain entirely in-memory and need explicit persistence if required.

## CAD045 Conformance

DLFS follows the lattice application best practices defined in CAD045:

| Principle | DLFS Implementation |
|-----------|---------------------|
| **Lattice layer** | `DLFSLattice` extends `ALattice<AVector<ACell>>` with recursive directory merge via `IndexLattice` |
| **Pure functions** | `DLFSNode` — all merge/navigate/update operations are pure, deterministic, and side-effect-free |
| **Cursor-backed mutability** | `DLFSLocal` wraps `AForkableCursor<AVector<ACell>>`; all writes via `cursor.updateAndGet()` |
| **Factory methods** | `DLFS.create()` (standalone), component-backed `DLFSDrive.fileSystem()` |
| **Fork/sync** | `DLFileSystem.fork()` → component working state reconciled with `DLFSLattice` for isolated batch operations; `sync()` merges back |
| **Lattice merge** | Component NIO adapters apply the drive's bound `DLFSLattice` inside a cursor update |
| **Foreign validation** | `DLFSLattice.checkForeign()` validates node structure (vector length, timestamp type) |
| **Ownership** | `DLFSRegion` binds an `OwnerMapLattice` to its verifier; explicit signers cannot replace that rule |
| **NIO compatibility** | Focused basic-file API; unsupported operations throw explicitly |

## Owner-Signed Drives

`DLFSRegion` stores a map from owner identities to signed maps of named drives.
The default verifier requires the owner's `AccountKey` to match the signing key.
Custom owner identities supply a verifier, for example one backed by a local DID
resolver. The same bound rule checks incoming envelopes and locally produced
signatures. The wire structure does not depend on how that authority is resolved.

Keep one region per working root. A service that receives updates without
a default signer can open each owner's registry with a signer scoped to
that view.

```java
var region = DLFSRegion.connect(regionCursor, persister);
var live = region.drives(owner, keyPair::signData);
var draft = region.draftDrives(owner, keyPair::signData);
draft.component().getOrCreateDrive("home").resolve("notes").setData(blob);
draft.sync();
```

Repeated live openings of the same owner and drive share a working location,
including through separate NIO handles. Each draft has its own location and
keeps edits unsigned until a signature is requested or the wrapper publishes.
The region retains its verifier, clock and persister. Supplying a signer here
leaves the region's own authoring policy and other views unchanged.

Live edits cross one `SignedCursor` at the owner's slot. Its signer is an explicit
function, normally `keyPair::signData` for a single-key application. Incoming
delivery retains the established envelope when a relay cannot sign a combined
drive registry. A drive draft and the enclosing region use the same registry
reconciliation function. Region forks reconcile each owner independently and
reuse existing envelopes. If a combined registry needs a new signature and no
authorised signer is available, `sync()` throws `MergeConflictException` and
publishes none of the region's edits.

The signer can return null when an owner is unavailable. Invalid signature bytes
or a substituted payload fail before the atomic update commits. A failed fork sync
leaves both destination and working state unchanged. Neither host context nor
application context confers signing authority on DLFS components.

## Future Enhancements

### Filtering for Public/Private Drives

A publication filter on a propagator group (`LatticePropagator.setPublicationFilter`)
can leave private drives out of the view the group announces and sends, while they are
still persisted locally. A filter shapes the view; it is not access control: every node
the group serves can read the filtered view. Serving drives only to chosen nodes needs
a group policy for who may read, which does not exist yet
([#823](https://github.com/Convex-Dev/convex/issues/823)).
