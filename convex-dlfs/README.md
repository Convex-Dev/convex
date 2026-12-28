# Convex DLFS

[![Maven Central](https://img.shields.io/maven-central/v/world.convex/convex-dlfs.svg?label=Maven%20Central)](https://search.maven.org/search?q=world.convex)
[![javadoc](https://javadoc.io/badge2/world.convex/convex-dlfs/javadoc.svg)](https://javadoc.io/doc/world.convex/convex-dlfs)

The **Data Lattice File System (DLFS)** — a decentralised, content-addressed,
lattice-mergeable filesystem built on Convex immutable data structures, with a focused
Java NIO implementation and a DAV class 1 server for access from ordinary file clients.

## Overview

DLFS stores a whole filesystem as an immutable Convex lattice value. Because the
underlying data structures support recursive lattice merges, independent replicas can
be reconciled using timestamp and tombstone rules. Equal-timestamp conflicts are
directional: the current local (`own`) value wins. Applications own the mutation clock
and must supply a sound timestamp policy; DLFS never advances a timestamp from observed
state. Reusing a timestamp is valid for local updates, while operations which must be
ordered across replicas require caller-supplied timestamps expressing that order.

It exposes the filesystem in three ways:

- **Java NIO `FileSystem` API** — use DLFS through standard `java.nio.file.Path` /
  `Files` operations.
- **WebDAV server** — mount or browse drives from curl, an OS file manager, or any
  WebDAV client. Drives appear as top-level directories under `/dlfs/{drive}/{path}`.
- **MCP tools** — drive operations are exposed as Model Context Protocol tools for use
  by AI agents.

## Features

- Content-addressed, immutable storage with CRDT-style `fork()` / `sync()` / `merge()`
- Java NIO `FileSystem` provider for the implemented basic file operations
- DAV class 1 server built on Javalin, with virtual-thread request handling
- Per-identity, multi-drive registry — each authenticated user gets their own drives
- Optional Ed25519 JWT bearer-token authentication
- Model Context Protocol (MCP) integration

## Installation

### Maven

```xml
<dependency>
    <groupId>world.convex</groupId>
    <artifactId>convex-dlfs</artifactId>
    <version>0.8.20</version>
</dependency>
```

### Gradle

```groovy
implementation 'world.convex:convex-dlfs:0.8.20'
```

## Usage

Use `DLFSDrive.create()` for an anonymous drive. Call `drive.setIdentity(ownerDID, name)`
to name it later. See [unsigned drive records](docs/DLFS_DESIGN.md#unsigned-drive-records)
for snapshots, independent copies, signing and mounted drives.

Use [live entries](docs/DLFS_DESIGN.md#live-entries) directly in lattice
applications. For example, `drive.resolve("notes").setData(blob)` creates or
replaces a file without mounting a filesystem. Call `drive.fileSystem()` when
a Java NIO client needs access to the same working state.

### Run a WebDAV server

The module has a standalone entry point which composes the full lattice application
stack on a `LatticeNode` without the Convex CLI:

```bash
java -cp convex.jar convex.dlfs.Main \
  --config dlfs-config.json5
```

`DLFSConfig` parses JSON5 directly into an immutable Convex `AMap` and provides typed
views over four sections: the generic lattice `node`, `dlfs` application policy,
the local `http` transport and explicit `security` decisions. See the packaged
[`config-example.json5`](src/main/resources/convex/dlfs/config-example.json5) for a
commented example. `CONVEX_DLFS_CONFIG` may supply the file path; the old port,
drive and inbound switches remain useful as development overrides.

```json5
{
  node: {
    port: 19888,
    store: "dlfs.etch",
    etch: {version: 3},
    keypair: "<32-byte Ed25519 seed hex>",
    url: "tcp://dlfs.example.org:19888",
    bootstrap: [
      {key: "<remote AccountKey hex>", url: "tcp://seed.example.org:19888"},
    ],
  },
  dlfs: {
    maxFutureTimestampSkew: 30000,
    path: ["fs"],
    drive: "home",
    mounts: [
      {identity: null, owner: "node"},
      {identity: "node", owner: "node"},
      // {identity: "did:key:z...", owner: "<replicated AccountKey hex>"},
    ],
  },
  http: {bind: "127.0.0.1", port: 8080, maxRequestBytes: 67108864},
  security: {
    latticeInbound: "deny",
    writeAuthentication: "node-key",
  },
}
```

`dlfs.maxFutureTimestampSkew` is the maximum accepted lead, in milliseconds, for
timestamp-ordered DLFS updates and tombstones received from another replica. It
defaults to 30 seconds; lower it only when participating hosts have tighter clock
synchronisation. This belongs to the DLFS application; other components on the
same host may use different allowances or no clock-based admission. Move existing
`node.maxFutureTimestampSkew` settings into the `dlfs` section.

Each bootstrap entry names a peer under `url`, as `--peer` does, with an optional
expected `key`: the node must prove that key, or with none the key it proves first. The
connection manager holds the connection under the conservative message-size cap until
the node proves it; a node that does not is disconnected, never admitted. Bootstrap
peers are connected in the background, resolved again and reconnected when they cannot
be reached or their route is lost, and given up after ten minutes without success.
Bootstrap contacts are not a separate DLFS concept: they use the same lattice
connection and propagation path as DLFS state.
Bootstrap configures the outbound side only; the remote node must separately grant an
inbound lattice view.

The default configuration remains a zero-setup, loopback-only example with a
temporary Etch store and an ephemeral node key. Configure both `node.store` and
`node.keypair` before relying on identity or data across restarts. The key seed makes
the config file a secret. An encrypted `node.etch` policy therefore requires a
persistent key and records its public key as the store hint.

Inbound lattice access defaults to `deny`. Setting `latticeInbound: "public"`
exposes the complete primary lattice view to every inbound connection; it is not a
private-peer allowlist. HTTP binds to `127.0.0.1` by default. A non-loopback listener
with `writeAuthentication: "none"` is rejected unless
`allowUnauthenticatedHTTP: true` explicitly acknowledges the risk. `"node-key"`
validates bearer tokens for mutations using the stable node identity, while
`"deny"` makes the service read-only.

For a current two-node local replication setup, give each process a stable and distinct
key, store, port and `tcp://127.0.0.1:...` URL, set `node.allowPrivateURL: true`, list the
other node under `node.bootstrap`, use the same `dlfs.path`, and explicitly set
`latticeInbound: "public"` on both. This is suitable for a controlled local network,
not an Internet-facing private deployment. A replicated remote owner remains hidden
until `dlfs.mounts` maps a local HTTP identity to that owner's key.

The NodeServer hosts a registered DLFS application at `:fs`, so root
publication follows the real persistence and replication path. It accepts only the
configured DLFS region; compose additional applications to serve other regions. `dlfs.path` may place
the region under a custom, otherwise unused top-level region, for example
`["applications", "documents"]`. `dlfs.mounts` is deliberately local service policy:
it maps anonymous, the symbolic local `"node"` DID, or an explicit `did:key` identity
to the local owner (`owner: "node"`) or any replicated owner `AccountKey`. Replication
never makes another user's drives automatically visible over HTTP.

The equivalent programmatic setup is:

```java
EtchStore store = EtchStore.createTemp("convex-dlfs");
AKeyPair keyPair = AKeyPair.generate();
var host = LatticeHost.open(store);
var app = host.addApplication(new DLFSApplication(host, keyPair::signData));
var node = new NodeServer<>(host);
node.launch();
DLFSDriveManager drives = new DLFSDriveManager(
    app.drives(keyPair.getAccountKey()), () -> { app.sync(); host.sync(); });
drives.createDrive(null, "home");
drives.sync(); // publish initial drives through the same application/host policy

DLFSServer server = DLFSServer.create(drives);
server.start(8080); // use 0 for a random port

// Drives are now served under http://localhost:8080/dlfs/{drive}/{path}
```

Before starting, `server.onFailure(handler)` can replace default logging of
unhandled HTTP exceptions with structured application reporting. The handler
receives the original exception on a request thread and must not throw. Failed
requests still receive HTTP 500; normal HTTP and bad-request responses keep
their existing handling.

The server binds to `127.0.0.1` by default. Calling `setBindHost(...)` is an explicit
decision to expose it on another interface. `createEphemeralWithAudience(keyPair)`
adds JWT validation and requires authentication for mutations. Production code
normally supplies an explicitly configured `DLFSDriveManager` to `create(...)` or
`createWithAudience(...)` instead of using detached ephemeral storage.

DLFS is currently a robust-core project rather than a finished storage product. In
particular, the standalone drive registry is process-local, directory MOVE/COPY and
DAV locking are not implemented, and region-selective peer choice, immediate bootstrap
synchronisation and mutually authenticated private lattice views still need stronger
orchestration. Operators remain responsible for backup and trusted replication policy.

The `convex dlfs start --etch <file>` command uses a cursor-backed registry and requires
a stable keystore key (`--key` or `--public-key`). This prevents a restart from silently
selecting a different owner. Registry mutations and file writes are persisted
synchronously at the service `sync()` boundary.

`convex dlfs start --peer <peer>` connects to another DLFS node before serving, and is
repeatable. A peer is named as `tcp://host:port`, `tls://host:port`, `host:port` (a
missing port is the default peer port, 18888) or a
`did:web` whose document lists the node's key under `authentication` and its endpoints
as `ConvexLatticeNode` services
([CAD043](https://docs.convex.world/docs/cad/did)); `<key>@<peer>` requires that key.
DLFS nodes listen on TCP only ([#797](https://github.com/Convex-Dev/convex/issues/797)),
so `tls://` reaches one only through a proxy that terminates TLS. A peer named by
address is admitted under the key it proves, which the command prints, and a `did:web`
under a key its document lists; startup fails if a peer cannot be reached or proves no
such key. A peer whose route is lost later is resolved again and reconnected, and given
up after ten minutes without success. A `did:key`, or a `did:web` with no endpoints,
cannot be used: a DLFS node keeps no node records to find it by. The peer must serve its lattice view to inbound
connections: `convex dlfs start --serve-inbound` does, as does `convex.dlfs.Main` with
`latticeInbound: "public"` or `--serve-inbound`. Without it, `convex dlfs start` refuses
inbound lattice connections.

A `convex dlfs start --serve-inbound` node also sends its updates back to any node that
connects and proves its key, so two such nodes replicate both ways when one names the
other: start the serving node, then the other with `--peer`. Anyone who can reach its
node port can read every replicated drive and receive its updates. Each node serves
only its own drives over HTTP; the other node's drives are replicated but not shown. A
node that joins receives the other's existing state with its next update or root
announcement, within about 30 seconds. Use `--serve-inbound` only for drives you are willing to
publish: serving drives to chosen nodes only is not supported
([#823](https://github.com/Convex-Dev/convex/issues/823)), and the option is
provisional until it is.

### Watch a directory

**Experimental in 0.8.21.** Directory watches are available through DLFS
components and Java NIO, and as an HTTP event stream if you enable it.

The HTTP stream is off by default. To serve it, set `http.watch: true` in the
configuration file, or call `server.setWatchEnabled(true)` before starting an
embedded server. Anyone who can read a drive over WebDAV can then watch it.
`convex dlfs start` does not serve it.

With the stream enabled and a `home` drive mounted for anonymous reads, try

```sh
curl -N -H 'Accept: text/event-stream' http://127.0.0.1:8080/api/v1/dlfs/watch/home
```

After `: ready`, create a file on the drive. Each event names an immediate
child. A change inside a subdirectory reports a modification of that directory.
List again after overflow or a reconnect. See [directory watches](docs/DLFS_DESIGN.md#directory-watches)
for Java examples, identity routing and delivery guarantees.

### Host DLFS in a lattice application

`DLFSApplication` is a `Regions` component over the complete hosted lattice root,
registered with the host as its application. It composes a physical, multi-owner
`DLFSRegion` at a path of region keys, with no separate root lattice definition,
and other components can be registered alongside DLFS. The stack accepts a generic `LatticeHost` and has no
dependency on `NodeServer`.

```java
// Local: restore or create the standard :fs region in any AStore
var root = LatticeHost.open(store);
var app = root.addApplication(new DLFSApplication(root, myKeyPair::signData));
DLFSDrives myDrives = app.drives(myKeyPair.getAccountKey());
DLFSDrive drive = myDrives.getOrCreateDrive("home");
if (drive == null) throw new IllegalStateException("Cannot open home drive");
FileSystem home = drive.fileSystem();
Files.writeString(home.getPath("/hello.txt"), "Hello");
app.sync();   // complete this application's preparation/publication
root.checkpoint(); // retain the host root and complete its durability barrier

// Optional HTTP access uses a manager for identity routing
DLFSServer server = DLFSServer.create(new DLFSDriveManager(myDrives, () -> {
    app.sync();
    try { root.checkpoint(); }
    catch (IOException e) { throw new UncheckedIOException(e); }
}));
server.start(0);
```

`getOrCreateDrive(name, maximumDrives)` enforces the live-drive limit atomically
within shared working state. Opening an existing drive preserves its contents and
timestamps, even when the limit is reached. Invalid names, malformed entries and
failed creation return null. Concurrent deletion can also make a drive unavailable;
the operation does not retry creation after deletion. Independent replicas enforce
their own limits. Use `drive(name)` for lookup only and `createDrive(name)` when an
existing drive should make creation fail. These operations do not publish the root.

Networked bootstrap supplies the host; the DLFS component API is unchanged:

```java
NodeConfig nodeConfig = NodeConfig.port(0);
var did = DID.forKey(myKeyPair.getAccountKey());
try (store;
     var host = LatticeHost.open(store);
     var network = new LatticeNode<>(host, nodeConfig).setIdentity(did, myKeyPair)) {
    var networkedApp = host.addApplication(new DLFSApplication(host, myKeyPair::signData,
        Utils::getCurrentTimestampCell, 30_000,
        Keyword.intern("app"), Keyword.intern("example"), Keyword.intern("documents")));
    network.launch();
    var group = network.createPropagator();
    network.serveAllInbound(group); // explicitly allow inbound access to this view

    DLFSDrives ownerDrives = networkedApp.drives(myKeyPair.getAccountKey());
    DLFSDriveManager routes = DLFSDriveManager.createRouter(() -> {
        networkedApp.sync();
        try { host.checkpoint(); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    })
        .mountAnonymous(ownerDrives)
        .mount(did.toString(), ownerDrives);
    if (ownerDrives.getOrCreateDrive("home") == null) {
        throw new IllegalStateException("Cannot open home drive");
    }
    networkedApp.sync();
    host.checkpoint();

    try (var networkedServer = DLFSServer.createWithAudience(routes, myKeyPair)) {
        networkedServer.start(0);
        // Run the application's service loop here, until shutdown is requested.
    }
    routes.sync();
    host.checkpoint(); // saved, and sent to peers as the network closes
} // closes the network, the host, then the store
```

The propagator inherits the node's identity key and can be configured with peers
while running. An empty peer list is safe. Closing the network stops its listener
and propagators; it never closes the store.

The callbacks above promise durable completion by calling `checkpoint()` before
returning. A callback using `host.sync()` instead retains and offers the root to
replication but leaves the physical barrier to the service's policy, for example
a scoped `host.autoFlush(Duration.ofSeconds(1))`. A failed checkpoint must fail
the request; it does not undo a file write already made locally. Shutdown follows
the [standard order](../convex-peer/docs/SHUTDOWN.md).

Custom owner authority and region placement can be supplied together:

```java
var files = host.addApplication(new DLFSApplication(host,
    ownerVerifier, ownerSigner, clock, 30_000,
    Keyword.intern("app"), Keyword.intern("example"), Keyword.intern("documents")));
var home = files.drives(ownerDid).getOrCreateDrive("home");
```

`ownerVerifier` checks an owner cell and signing public key using locally available
authority data. `ownerSigner` receives the owner and payload, returning a signed
payload or null if it cannot author for that owner. Passing null as signer opens a
relay/reader. The transport identity does not supply either authority policy.
The complete assembly, reopen and failed-HTTP-barrier scenarios run in
[`DLFSLifecycleExampleTest`](src/test/java/convex/dlfs/test/DLFSLifecycleExampleTest.java).

The standard assembly is `LatticeHost` → `DLFSApplication` → `DLFSRegion`
→ `DLFSDrives` → `DLFSDrive`. The application is not owner-scoped: it can obtain
components for multiple owners. Local identity-to-owner and cross-region mappings
remain `DLFSDriveManager` routing policy; the HTTP server owns no lattice or store
lifecycle.

A custom application can embed `DLFSRegion` in a region container of its own,
which makes it over the container's cursor for its key.
`new DLFSApplication(host, myKeyPair::signData)` uses a live region, so edits are
immediately part of the host's working state. To stage files, register a fork of
the application:

```java
var app = host.addApplication(new DLFSApplication(host, myKeyPair::signData).fork());
```

Incoming merges and local edits share the fork's working state, and nothing
reaches the host until `app.sync()`. Another application on the same host that
uses the files views `:fs` (`Regions.view`) rather than merging it. Without a
signer, `new DLFSApplication(host)` is a relay: it can accept existing signed
envelopes, but cannot write or author a combination that requires a new signature.

Ownership, signing and clocks are explicit DLFS policies; a host or application
`LatticeContext` does not grant signing authority. The standard owner key is an
`AccountKey`. For indirect identities, the full `DLFSRegion.connect` overload takes
an owner/key verifier and an owner-aware signer, alongside the clock and allowed
future timestamp skew. A signer may return null for owners it cannot author.
Every signature it supplies must pass the same owner rule as incoming delivery.
Forks and transaction views retain these policies. A mutable key resolver can
support rotation without reconstructing the component tree; callbacks must be
safe for concurrent use and retries during atomic updates.

A directly connected region is a lightweight view. Syncing its fork updates
only its destination subtree. Host persistence remains a separate operation.
For [large files](docs/DLFS_DESIGN.md#large-files-and-working-memory), supply
an Etch store or `host::persist` and stream with `drive.resolve(path).write(input)`.
Periodic checkpoints let the JVM reclaim saved blob branches while the write
is still in progress. Passing `null` keeps the entire blob in memory.

The application does not own or close its root or store. Owner components are cheap
views and are not retained globally; long-lived services keep the `DLFSDrives`
components they route, which also retains their cached NIO views. Isolated work uses
`app.drives(owner).fork()` or `app.drives(owner).drive(name).fork()` and explicitly
syncs the temporary component when its changes should merge back.

For a private batch that can also produce a signed snapshot, use
`DLFSRegion.draftDrives(owner)`. The draft retains the region's clock, blob
persister and signing policy. File edits and drive operations stay unsigned.

```java
var draft = app.dlfs().draftDrives(myKeyPair.getAccountKey());
var home = draft.component().getOrCreateDrive("home").fileSystem();
Files.writeString(home.getPath("/example.txt"), "hello");
var snapshot = draft.signedValue(); // optional, leaves the region unchanged
draft.sync();                       // publish into the region
```

Syncing a file system or the drive collection leaves the batch private.
Wrapper sync reuses the snapshot's signature if the reconciled payload is
unchanged and the signer remains authorised.

Each channel checkpoints blob data through the host `AStore` every 1 MiB written.
Appends and overwrites count toward the same interval, even across seeks.
The component hierarchy supplies that store to each drive's file system. This replaces eligible direct references with
store-backed soft references, but does not sync the cursor or choose retained GC
roots; those remain application policy. `fork()` on a region, drive collection or
drive creates a temporary component which keeps the same store and only merges
logical changes when explicitly synced.

A drive in a lattice is always opened through its owner, `DLFSDrives`
(`createDrive`, `drive`), which supplies its store; there is no way to open one from a
bare cursor. The store is not owned or closed by the filesystem. It should be the same
store used to publish the containing lattice root.

`DLFSDriveManager` remains the service-facing local routing and mapping layer. It
can manage explicitly detached per-identity drives, or route identities to multiple
`DLFSDrives` components for WebDAV and MCP. Applications that span physical regions
or lattice roots choose and compose those mappings locally rather than encoding
them into a region.

Connect any WebDAV client, e.g.:

```bash
curl -X PROPFIND http://localhost:8080/dlfs/
```

## Design

DLFS supports NIO copy and move between drives, and ordinary `Files.copy` /
`Files.move` with other providers. Aliased views obtained from the same component
root recognise the same working drive; atomic moves are supported within that
drive. Cross-drive moves copy first and remove the source only if it still matches
the copied snapshot. A concurrent source edit leaves both versions and reports an
error. `ATOMIC_MOVE` across independent drives is rejected.

Opening a file with `SYNC`, `DSYNC` or `DELETE_ON_CLOSE` throws
`UnsupportedOperationException`. Opening a missing file for writing needs `CREATE`
or `CREATE_NEW`.

Nodes have an optional content modification time (`mtime`) independent of their
application-controlled merge clock. NIO `COPY_ATTRIBUTES` and moves preserve
`mtime`; ordinary copies use the destination operation time. Reads do not update
state. Access time is reported as `mtime`, creation time as the epoch, and setters
for these unsupported times are ignored. See the node format and compatibility
details in the design document.

See [docs/DLFS_DESIGN.md](docs/DLFS_DESIGN.md) for the architecture, and
[docs/DLFS_AUTH.md](docs/DLFS_AUTH.md) for the authentication model.

## License

Copyright 2017-2025 The Convex Foundation and Contributors

Code in convex-dlfs is provided under the [Convex Public License](../LICENSE.md).
