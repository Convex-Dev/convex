# Lattice host persistence

`LatticeHost` owns its retained root and durability operations. Applications
choose when to publish working state into the host. `NodeServer` supplies optional
replication notifications and inbound delivery; it does not control saving.

## Host state

The host retains one snapshot before invoking an attached publisher:

```text
application working update and application.sync()
          |
          v
LatticeHost.sync()
  store.setRootData(snapshot)
          |
          +-- return store-backed published snapshot
          |
          +-- NodeServer notification to each propagator, if attached
```

A successful `sync()` confirms logical publication to the host store, if one is
present. It does not confirm a physical durability barrier or that a propagation
group has announced or sent its view. Wait on `propagator.whenAnnounced(condition)`
when that later boundary matters.

## Networking is optional

A local application needs a host and its components. Add a store for retained
state; add `NodeServer` and propagators only when replication is needed. The same
`host.checkpoint()` operation saves with or without networking. An ephemeral
networked application uses `MemoryStore`; a purely local host can have no store.

## Propagator stores

Each `LatticePropagator` owns a serving store. The store is used for:

- materialising the group's filtered publication view;
- novelty collection and bounded delta encoding;
- answering `LATTICE_QUERY` and `DATA_REQUEST`; and
- acquiring trusted partial values before they reach the host.

A propagator never writes a store root. Even when a group uses a physically
different persistent store, `LatticeHost` remains the only writer of the host root
pointer, and launch seeds each serving store from the host's current value.

## Logical publication and durability

`AStore.setRootData` retains a root and its reachable tree. The store's `flush()`
provides its physical durability barrier. The host exposes three boundaries:

- `sync()` retains and offers one snapshot to attached replication.
- `flush()` completes a barrier for already-retained data, without advancing the root.
- `checkpoint()` retains, offers and flushes one snapshot under the host publication lock.

Applications must publish their own staged changes first. A checkpoint never
accepts private application drafts and never exchanges a forked host with its
origin. Checkpointing a private host with a separate store therefore saves a
private draft; explicit fork sync or delivery accepts it into another host.
`persist(host::persist)` writes a draft's cells to its host's store without publishing
it; the draft is still not retained until it is synced and checkpointed. Persisting is also
what allows a draft's saved cells to leave memory. `host.persist()` does the same for
the host root, through the host's own store. Component `sync()` only reconciles
into its destination; persisting intermediate working state is an explicit
application decision. Host retention and durability operations remain separate.
A host save leaves a draft on the cells it already held, as
[cursor persistence](../../convex-core/docs/LATTICE_CURSOR_DESIGN.md#persistence)
explains.

A service that accepts delayed durability can have the host save on a schedule.
Nothing runs on a timer unless the service starts it, and a host has at most one
of each worker:

- `host.autoSync(Duration, Runnable)` runs the service's application sync, such as
  `application::sync`, then syncs the host, so the root is retained and offered to
  replication. The host never chooses which applications sync: drafts of those
  the service leaves out stay unpublished. A failed application sync skips that
  interval's host sync. The application sync runs on the worker's thread, outside
  the host's publication lock. `host.autoSync(Duration)` has no application sync,
  for applications that write straight into the host root.
- `host.autoFlush(Duration)` completes a barrier for already-retained data. It
  never syncs applications or the host.

Each worker exposes its first background failure through `failure()` and keeps
running. Closing one drains it and finishes its work: the automatic sync syncs
the applications and checkpoints once more, and the automatic flush flushes once
more. Closing the host stops both, syncs the applications once more, then
checkpoints once, so a host always closes with a full save; a failure of that
application sync is reported through `failure()` rather than stopping the save. Close the workers, or
the host, before the borrowed store. A one-second sync and a 30-second flush are
reasonable defaults. A request requiring durable completion calls
`host.checkpoint()` before reporting success; an interval alone is not a
completion guarantee.

Host construction expresses opening intent: `create` rejects a retained root,
`open` adopts one, and `replace` explicitly writes a replacement.
`RelayHost.open(lattice, store, context)` adds one live relay application using
these ordinary host rules. Storage flags are not `NodeConfig` settings.

## Ordering

All publication entry points run inside the host's ordered sync, which captures
the current root, publishes it and switches the root to the store-backed result
while the root still holds that snapshot. Launch seeds replication through this path. The same host lock
serialises checkpoints and flushes with root publication; an older snapshot
cannot arrive late and replace a newer retained root. Network close does not
publish another snapshot.

If a local write intervenes during publication, the root no longer holds the
snapshot: the store-backed result is not installed and the racing write stays
pending for the next sync. The sync result is the exact completed publication, while the live
cursor may contain additional pending changes. The root then persists as it
stands, racing write included, so what was saved can still leave memory. Its
cells are written, but the store's root pointer stays at the published snapshot.

Propagators merge nothing. Each group serialises only the announcement of the
host's published root into its own serving store. A value replicated back from a
peer therefore reaches the host like any other incoming value, and the receiving
application's lattice decides whether it displaces a local edit; under the
standard own-wins rule an older replicated copy cannot defeat an already
published local edit on a tie, while strictly newer values win.

Consecutive node notifications use a latest-update queue and may
coalesce because lattice snapshots are monotonic. Coalescing affects transport
work, not the ordering or durability of the node root.

The switch is the host persisting its own root, not a write: cursor writes compare
by value, as CAD035 specifies, and only the holder of a value replaces its cells
with equal ones
([Values and the cells that hold them](../../convex-core/docs/LATTICE_CURSOR_DESIGN.md#values-and-the-cells-that-hold-them)).
The pipeline does not change generic lattice conflict resolution.

The node and a propagator may deliberately share the same thread-safe `AStore`.
Only the node calls `setRootData` while attached; propagators merely announce
cells into that store. Separate serving stores provide a stronger disclosure
boundary for filtered public views.

## Inbound persistence boundary

Inbound protocol work happens in the selected propagator group:

1. bounded queue admission;
2. [push admission](LATTICE_NETWORKING.md#who-may-push) before persisting a
   pushed value or acquiring missing cells into the serving store;
3. a fresh admission check before `NodeServer.mergeInbound(path, value)` hands
   the completed value to the host and its applications, each taking what it wants;
4. host `sync()` if the merge changed the published root; and
5. asynchronous notification of every attached group.

An unverified connection cannot acquire partial trees. By default it can still
push a complete public value for an application to validate and merge. Revoking
permission during acquisition prevents delivery at step 3. Cells already acquired
or staged by separate `DATA` messages may remain in the serving store.

The response to a correlated update follows step 4. This means the sender learns
whether host publication succeeded without being coupled to optional propagator
workers.

## Failure semantics

Node-store failures are visible:

- a host-store root-write failure makes `sync()` fail;
- a launch-time node-store failure aborts launch and unwinds node resources;
- an explicit barrier failure is returned from host `checkpoint()` or `flush()`;
- a final automatic-flush failure is returned from the durability resource's `close()`.

The in-memory cursor is not rolled back after a publication failure. Recovery is
an application/operator decision because the underlying store may have completed
part of the write.

Propagation failures are isolated:

- materialisation, filter, broadcast, connection or application-handler failure
  affects only that group;
- a failed group cannot fail the host sync or another group;
- endpoint shutdown continues independent cleanup after acquisition or worker
  timeout; and
- `NodeServer.close()` still reaches `STOPPED` unless its own resource fails.

A failure while handling one connection, one message or one group's publication,
including running out of memory or stack, fails that work alone and is logged.
Running out of memory merging a received value says nothing about its sender, so the
value fails with a `:LOAD` result that does not count towards closing the sender's
connection. Only a failure of the JVM itself (`InternalError`, `UnknownError`) is
not contained there. It stops the group's inbound processing or publication,
whichever it struck, and is recorded as that group's failure; a group whose inbound
processing has stopped refuses inbound messages.

## Lifecycle

Launch order protects serving consistency:

1. attach the node's publication callback to the host;
2. announce and retain the host's current root (restore, if any, happened when
   the host was assembled);
3. seed every attached serving view independently;
4. start propagator workers.

The owning service chooses any initial checkpoint and starts any automatic sync
or flushing explicitly. Networking does not install a durability worker or shutdown hook.

The application opens any `LatticeListener` only after node launch has prepared
the attached propagation endpoints.

Shutdown syncs drafts and checkpoints the host, then closes the node, the host and
the store, as `try (store; host; node) { application.sync(); host.checkpoint(); }`
does; see [shutdown](SHUTDOWN.md).

## Waiting in tests and applications

Do not sleep or assume that a host sync completed propagation. Wait for the
state you need:

```java
app.sync();                     // the application publishes into the host root
ACell published = node.getHost().sync(); // the host root is now published to the node store
propagator.whenAnnounced(published::equals).get(timeout, unit);
                                // this group serves it, and its broadcast is queued
```

`whenAnnounced(condition)` completes with the group's latest announced value if
it already satisfies the condition, otherwise with the first later one that does,
so an announcement already in flight cannot satisfy it early. Announcements
coalesce, so test for the state wanted rather than one exact value when other
writes may follow. `whenAnnounced()` waits for any announcement, and
`nextAnnounce()` for the next one, whatever its value.

For network convergence, wait on the pull future, correlated protocol result or
an application-level future/latch that represents the condition being tested.
