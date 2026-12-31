# Lattice application design

The Convex Data Lattice is an engine for **distributed, self-sovereign
application state**. Participants can work independently, choose what to
share and verify what they receive. A lattice application defines how that
state is edited, accepted and merged.

This document explains the design and its boundaries. Method contracts belong in
source Javadocs; runnable assemblies belong in the [examples](#examples).
[CAD045](https://docs.convex.world/docs/cad/lattice_apps) is the normative reference.

## Design principles

Use these principles when designing and reviewing lattice components,
applications and networks. They apply the [Convex design principles](https://docs.convex.world/docs/cad/principles)
and the [Data Lattice model](https://docs.convex.world/docs/cad/data_lattice)
to decisions about who controls state and how it travels.

1. **Sovereign identity.** Participants control who may act for them, what
   they publish and which relationships they maintain. Changing a host or
   relay should preserve the owner's identity and authority over their state.
2. **Local-first operation.** Make local data and edits useful while offline.
   Identify operations that require a live peer or an agreed order. Define
   how independent edits reconcile when connectivity returns.
3. **Composable components.** Keep domain operations consistent whether state
   lives in memory, in a store or on a network. Let services assemble
   discovery, transport, replication, messaging and authorisation independently.
   Keep application policy with the component that understands the data.
4. **Independent discovery.** Anyone can introduce peers, publish a directory
   or offer connectivity. Participants can choose several sources, replace
   them or connect directly without relying on a compulsory registry.
5. **Selective replication.** Let each participant decide what to acquire,
   merge and retain, and what to serve to each audience. Preserve chosen
   references even when their targets are unavailable or evicted. Keep the
   data needed offline. Treat replication for others as best effort unless
   the node has explicitly undertaken to retain it. Bound the resources each
   choice consumes. Make clear which data leaves the device and which copies
   may remain elsewhere after sharing stops.
6. **Explicit authority.** Discovering a node, connecting to it, saving it
   privately, following it, recommending it and granting access are separate
   decisions. Check authority for the requested action independently of how
   the request arrived.
7. **Verifiable provenance.** Preserve the evidence needed to verify each
   independently signed value against its owner, even through intermediaries.
   Distinguish who made a claim from who relayed it, whether it is current
   and whether the recipient accepts it.
8. **Zero trust on receipt.** Treat every incoming message as untrusted.
   Even a familiar peer that answers a challenge correctly may be compromised.
   [Validate each message](#validation-on-receipt) before accepting its data
   or acting on a request.

### Applying the principles

Suppose two publishers recommend the same node. A reader saves it with a
private note, then stops following one publisher and changes hubs. The reader
should still have the saved entry, the private note and the other publisher's
recommendation. The note stays private, each recommendation remains attributable
to its publisher, and none of these actions grants access to the reader's data.

Use cases like this to test what survives a change of peer, a disconnection
or a withdrawal. See [discovery and interaction](../../convex-p2p/docs/DISCOVERY.md)
for what the current P2P implementation supports.

## The problem and the state model

Several nodes can hold and edit copies of shared data independently. They may be
disconnected, receive updates in different orders, or receive the same update
repeatedly. The application needs rules for combining those copies without a
central authority ordering every write. It also needs to preserve each owner's
authority over their part of the data.

The application state is an immutable CVM value: a tree of maps, indexes, sets,
vectors and signed envelopes. Editing produces a new value and atomically
replaces a reference. Unchanged branches can be shared between versions. This
makes a snapshot stable while other work continues, and gives persistence and
replication the same value representation as local application code.

A lattice defines how values combine. Associativity permits different groupings,
idempotence makes repeated delivery harmless, and commutativity makes arrival
order irrelevant. Check which properties a rule provides. For example, a tie
that favours the local value makes argument order significant.

### Atomicity, invariants and ordering

An **invariant** is a condition the component promises to preserve, such as
stock never going below zero. The component must preserve it when editing,
reconciling concurrent work and accepting incoming state.

| Concept | Meaning |
|---|---|
| Atomic commit | A reader of the destination sees the entire committed change or none of it. |
| Transaction | Operations work on a private draft and attempt one atomic commit into the component's storage. |
| Exclusive transaction | The callback runs at most once. While the transaction holds a local claim, other threads wait to change state through that boundary. |
| Serialisability | The final state and the results seen by callers could have come from running the transactions one at a time in some order. |
| Consensus | Participants agree on a common order of transitions. |

Atomicity alone does not guarantee serialisability. Two transactions can
make decisions from the same snapshot and commit both changes. The component
must check that the combination is valid. If all replicas must apply
transitions in one agreed order, establish that order through
[consensus](CONSENSUS.md) first. Each replica can then apply the agreed
transitions atomically.

### Two ways to combine state

**Local reconciliation** decides what a transaction or fork can publish.
`reconcile(base, own, other)` compares the starting value (`base`), the
prepared edits (`own`) and the current destination (`other`). The component
can combine the changes or report a conflict.

**Lattice merge** combines the local and incoming values on delivery. It
can also serve as a reconciliation policy when those two values suffice.
The reverse need not hold. For example, [adding a counter's change](#adding-changes-and-checking-limits)
requires a common base and would count a duplicate delivery twice.

For applications using a `KeyedLattice`, `project(value)` selects the declared
branches recursively without changing the original value. It stops at each
non-keyed child, preserving whole signed values. Use the result as a publication
view or pass it to the application's normal merge for validation on receipt.

## Responsibilities

| Part | Responsibility |
|---|---|
| Value | Immutable application state, including any signed envelopes |
| Merge rule | Decide how two versions of a value combine |
| Cursor | Atomic access to a value or a position within it |
| Component | Domain operations, acceptance policy and publication at one boundary |
| Application | Compose components, choose what incoming state to receive and when to publish, and make its domain's network decisions |
| Host | Hold the published root and provide retention and durability operations |
| Node | Deliver and replicate published state, doing the network work its applications' decisions call for |
| Service | Assemble and run the host, its applications and networking, and shut them down in order; see [service anatomy](#service-anatomy) |

A component supplies the rules for its part of the state, including construction,
validation, signing and timestamps. It can delegate merge decisions to a reusable
lattice. The cursor provides atomic access.

The host delivers incoming state to registered applications. Each decides what
to accept. A host with no receiving applications ignores incoming state.

Pass clocks, signers and authority resolvers explicitly and retain them in
private views. Moving a component to another host must preserve its authority
and interpretation of incoming data.

## Concurrency without locks

Choose the smallest component that contains everything the operation reads
and writes. Update the current value in one operation. A separate read and
write can overwrite an intervening change. A Java lock on one component
object cannot protect against edits through other views, incoming merges
or fork publications. It can also deadlock with a transaction.

| Operation | Use |
|---|---|
| Read several values consistently | Read one immutable snapshot of their common parent. |
| Compute one edit from current state | `cursor().updateAndGet(v -> ...)` or a domain operation built on it. |
| Commit several edits together | `execute`, or `transact` to return a result. |
| Run a callback at most once | `exclusive().execute(...)` or `exclusive().transact(...)`. Commit can still fail. |

For example, use the venue's transaction to check and book a seat and record
the guest. Get both children from the draft.

```java
void book(Keyword seat, AString guest) {
    execute(venue -> {
        if (venue.bookings().get(seat) != null) throw new IllegalStateException("Taken: " + seat);
        venue.bookings().put(seat, guest);
        venue.guests().add(guest);
    });
}
```

With the default strict reconciliation policy, a competing booking forces
the later transaction to recheck the seat against the updated venue. A
custom policy that combines bookings must prevent double booking itself.
The transaction engine does not track which seats the callback read.

**Keep retryable callbacks pure.** An update function or optimistic transaction
callback may run more than once. Work only on the value or private view supplied.

An `exclusive()` transaction never retries its callback. The callback can have
external effects, but a failed commit cannot undo them. For example, if a
message depends on a successful commit, send it after the transaction call
returns successfully.

See [forks and transactions](#forks-and-transactions) for commit and publication,
and [transactions across regions and working copies](#transactions-across-regions-and-working-copies)
for decisions that depend on several values.

## Data and merge boundaries

Design the state tree around independently mergeable values. Choose a rule for
each boundary: union for additive collections, a register for whole-value
replacement, or a domain-specific merge. Components sharing a region must agree
on its representation and rules. Reuse definitions from the
[region catalogue](LATTICE_REGIONS.md).

Compose rules from the leaves upward. A record can give each named field its
own rule; a map or index can apply one family of rules to its entries. The rule
may depend on the entry key: an owner slot must verify that owner, and a
content-addressed entry must match its identity. Whole-container merge and
delivery to an individual entry must agree on that meaning.

Collection operations and replication semantics are separate choices. Reusing
a set or map component gives atomic local edits without forcing every field
containing that collection to merge by union. Navigation below a register is an
editing convenience; it does not make those fields independently mergeable.

Reusable components are therefore placement-free: one built over a cursor takes
its replication from where that cursor sits and adds no merge of its own, so the
same component can be private in a `:local` record or published in an owner's
signed value. `AccessList`, the standard component for blocklists and allowlists,
is one: an `Index` from each key to a small optional record, read against an
injected clock. Inside a register such as a `:local` record, removing a key
carries over with the record, with no tombstone. An allowlist and a blocklist are
separate lists, and what each refuses or admits is the application's decision.

Adding or replacing an access-list entry leaves every other entry stored,
including expired ones. Reads treat expired entries as absent without deleting
them. Applications choose capacity limits and cleanup schedules explicitly.
`removeIf((key, value) -> ...)` atomically removes matching stored entries and
returns the number removed. The predicate sees raw values, including nil and
expired entries, and must be side-effect free because concurrent edits can retry
it. For age-based cleanup, capture a cutoff before the call and compare the
relevant entry field against it. The former expiry-capacity constructor and
automatic eviction have been removed; construct an access list with its cursor
and clock.

The boundary determines what concurrent edits can preserve. A set inside a
last-write-wins record is part of that record: competing versions select one
whole record, even if the local editing API offers set operations. A union set
instead retains additions from either side. Removing an entry under union is
not a replicated deletion; use a tombstone or a newer enclosing register value.

Merge should be associative, idempotent and commutative where the domain permits.
The current timestamp rules retain the local value on an exact tie. Different
values with equal timestamps can therefore remain different across replicas;
authoring policy must supply ordering where an update must supersede another.
There is no hidden logical clock that repairs ties.

For [Convex KV](https://docs.convex.world/docs/cad/kv_database), choose the
merge boundary when writing a document. Store a CVM map with `set` to replace
the whole document by timestamp. Use `hset` for a field map when independent
fields should survive concurrent edits. A missing field carries no deletion
information. Delete individual fields with `hdel`. Deleting a whole field map
and reusing its key can restore old fields when a stale copy arrives after
recreation. The new entry records its last update time but no previous deletion.

For counters, each independent writer needs a distinct replica ID.
`KVDatabase.create(name, keyPair)` uses the signing account key in hex.
Direct `LatticeKV` stores and connected databases need explicit IDs for
multi-writer counters. Restore each writer's state before reusing its ID.
Existing contributions under the former shared ID remain in the total.
Increments already lost by merging shared contributions cannot be recovered
from that total. The Java counter API throws on signed 64-bit overflow.

Local updates preserve fields they do not understand. Absence can justify
creating a container; an unfamiliar representation cannot. A relay may verify
an envelope and its ordering metadata without understanding every payload field.
A domain view can reject an unsupported operation while still retaining and
replicating that value.

This supports applications evolving independently. A component validates what
its operations and merge rule need, while preserving unrelated data. Recognising
a new field must not be a prerequisite for forwarding an otherwise acceptable
signed record. Construction and reads do not create empty replicated state;
the component creates a missing container only when a changed write needs it.

## Composition and sharing

An application is a component assembled at the host root. The root's keys are
regions: facilities that many applications use, such as `:fs`, listed in
[CAD053](https://docs.convex.world/docs/cad/lattice_regions), and `:app`, under
which each application keeps its own state at `[:app <name>]`
([CAD045](https://docs.convex.world/docs/cad/lattice_apps)). A root application
registers the regions it serves: `:app`, holding each application's domain
component under its name, and beside it any facilities used. A transaction on a
transactional root application spans them all. Region paths belong to this
assembly; domain components receive storage at their own position. The same
component can therefore live at a default region, a custom path, or inside
another application. Nodes can participate in different sets of regions while
agreeing on the definitions of the regions they share.

A component can be live in its supplied storage or hold a staged working copy.
Live edits are immediately visible there. Staged edits become visible at their
destination only when the component publishes. This choice belongs to the
component's construction and is independent of whether its host has networking.

The main design choices for a component are:

| Choice | What it determines |
|---|---|
| Position and extent | Which value it owns, which children it exposes and which siblings it preserves |
| Live or staged state | Whether edits are immediately shared or remain private until publication |
| Merge and acceptance | Which incoming values are meaningful and how competing versions reconcile |
| Authoring boundary | Which complete value is stamped or signed, and whether each happens per edit or once per commit or publication |
| Atomicity | Which related operations must commit together; see [concurrency without locks](#concurrency-without-locks) |
| Dependencies | Which authority information, signers, clocks and large-data storage it needs |

Typical publication boundaries are a whole application, a domain region and an
owner's signed value. The choice follows the unit of work: a region can hold an
unpublished import, while an owner's draft can collect several edits into one
signature. Boundaries can nest. An aggregate that must publish atomically owns
its complete merge rule; placing children under it does not by itself combine
their publication boundaries.

Several applications can share a host without sharing private working state.
They publish only the regions they own and preserve unrelated regions. Sharing
the same component instance also shares its pending changes; whoever made the
component publishes them. Separate staged components at the same path reconcile
their independent copies when publishing.

A region several applications use is merged by one of them, which creates it and
so receives incoming values for it. Each of the others views it: a region container
makes a viewed region from a factory, as it makes a created one, and syncs, rebinds
and reconciles it the same way, but delivers it no incoming values. Two merging
inclusions would each apply their own merge rule, and one that keeps fewer entries,
such as a registry bounded by retention, would be undone by the other. An
application normally works on a shared region through the merging application's
domain operations. One that needs a shared region inside its own forks or
transactions views it, and its edits there go through the region's domain
operations too. When it publishes, a region changed on both sides is reconciled by
the region's component; a component that may be changed by another application
meanwhile supports a three-way reconcile, so that each side keeps what only it
changed, removals included.

A region container (`Regions` or `SingleRegion`) is a component, at the root or
nested, that routes incoming values to its children. It manages the regions it
makes from factories: a factory gives its region either a fork of the cursor it
is given, so that the region edits and transacts in isolation, or a live view
that writes straight into the container. The container's sync syncs each region
it made, in registration order, then reconciles its own storage as any component
does. It never syncs a child registered as an existing instance, which belongs to
whoever made it. Syncing regions is sequential, not atomic: earlier successful
work remains if a later region fails.

A child bound directly to its parent's editing cursor shares the parent's
publication and claim boundary. The parent's merge rule covers it. Give a
child a region of its own when it needs separate publication, staging or
exclusive transactions. A transaction reads its component's value, so a
component that must transact at a potentially absent location needs a
default there, such as `DefaultCursor.create(cursor, Index.none())`.

A root application made only of regions extends a region container and is registered
with the host as it is. One with root-level behaviour of its own, such as a merge
across its regions or a private copy of the whole root, extends
`ALatticeApplication`, holding a region container where that helps, as
`P2PApplication` does to make its regions while merging them itself. The host
registers either, since it takes any root component.

A component's cursor and storage are its own, and protected. Code outside it reads
its value with `value()` and changes it through its domain operations. The host
exposes its writable root cursor as the destination of the applications it hosts.

Building an application does not register it. The main class does both in one
expression, `host.addApplication(new App(host, …))`. A component built over the
host's cursor but never registered is a view: it reads and writes the root, but
the host delivers nothing to it.

Components must tolerate their destination changing through another view,
publication or incoming merge. Live views observe shared changes directly;
staged views reconcile when they publish. Keeping a component open does not
give it exclusive ownership of the value at its path.

### Working with child components

Keep child components cheap to construct. An `AMapComponent` can bind a
child on demand with `new Stock(entry(STOCK))`. Pass along any configuration
the child needs, such as a clock or signer. Defer reads and writes until
a domain operation needs them. A lookup in a [map](#maps-of-child-components)
or [sequence](#sequences-of-child-components) binds one child. There is no
need to build or cache a collection of child objects.

Reuse a child for repeated operations at the same location. A live child
follows changes at that location. When the parent is rebound, build its
children from the new cursor. In a transaction, obtain children from the
draft on every attempt. Editing a child retained from the live parent
would bypass the draft.

| Task | Approach |
|---|---|
| Apply a domain operation | Use the child so its checks and editing rules run. |
| Read several children consistently through their domain methods | Take one [snapshot](#component-snapshots) of the common parent and bind the children there. |
| Scan a large collection for stored values alone | Read the containing component's immutable value once and traverse it directly. This avoids binding a child and looking up its value again for every entry. |
| Commit changes to several children together | Use a [transaction](#forks-and-transactions) on their common parent. |

### Index components

`AIndexComponent<K,V,S>` supplies atomic edits and lazy entry cursors for
indexes with one value per key. The cursor holds a cell of type `S`.
Domain subclasses choose which operations to expose. `AMapComponent`
adapts maps for `MapComponent` and the blob-keyed `IndexComponent`.
`BTreeComponent` stores an [ordered tree's vector root](../README.md#experimental-persistent-ordered-trees)
and takes its comparator from the application.

```java
var root = new Root<AVector<ACell>>();
var order = Comparator.comparingLong(CVMLong::longValue);
var names = new BTreeComponent<CVMLong,AString>(root, order);
names.execute(draft -> {
    draft.put(CVMLong.ONE, Strings.create("Ada"));
    draft.put(CVMLong.TWO, Strings.create("Grace"));
});
var captured = names.tree();
names.remove(CVMLong.ONE);
// The captured tree still has both entries.
var first = captured.entryAt(0);
```

Each range visit reads one snapshot. A direct `put` replaces an equivalent
key's value and returns the previous value. Use `containsKey` to distinguish
a stored nil from a miss. Reading, removing or clearing an absent index leaves
it absent. A parent can bind a child to `entry(key)` and create the index on
the child's first changed write.

For a secondary index, bind both the rows and the index to the **same parent
transaction draft**. Check uniqueness there and apply both changes before
returning. The parent decides how to maintain or rebuild the index when it
merges rows. The tree component supplies no incoming merge rule. Syncing a
fork that changed on both sides raises a conflict. See the
[composition and rollback tests](../src/test/java/convex/lattice/BTreeComponentTest.java).

### Maps of child components

The experimental `ComponentMap<K,V,C>` binds a child of type `C` to the
stored value `V` at each key `K`. Use `ComponentMap.hashMap` for a hash map
or `ComponentMap.index` for an Index. For example, a topic binds its queues
to the partition map and passes along its clock.

```java
ComponentMap<ACell,AVector<ACell>,LatticeQueue> partitions =
    ComponentMap.hashMap(entry(TopicLattice.KEY_PARTITIONS),
        (id, slot) -> new LatticeQueue(slot, clock));
partitions.get(CVMLong.ZERO).offer(message);
```

`get(key)` passes the requested key and a live entry cursor to the factory,
even for a missing key. The first changed write creates the entry.
`forEach` visits the stored keys from one snapshot and binds live children.
With an Index, different keys with the same bytes can address the same
entry. Rebuild the view when rebinding its parent, as
[`LatticeTopic`](../src/main/java/convex/lattice/queue/LatticeTopic.java)
does. Use the parent for transactions, snapshots and publication.

### Sequences of child components

Use the experimental sequence components when a child's place is its
zero-based position. A project extending `AMapComponent` with `ACell` values
can expose tasks whose stored state is an `AString`. Each call to `get(i)`
binds a fresh `Task` to the project's current editing view.

```java
public VectorComponent<AString,Task> tasks() {
    return new VectorComponent<>(entry(TASKS), Task::new);
}
```

To add a task and edit it atomically, use the same draft for both steps.
If the sequence is still absent, transact on its parent.

```java
var tasks = project.tasks();
tasks.execute(draft -> {
    long i = draft.append(TODO);
    draft.get(i).complete();
});
```

`VectorComponent` grows by `append`, which returns the position assigned by
the atomic edit. `ListComponent` grows by `prepend`. Both expose `insert`,
`remove`, `clear`, `getValue` and `setValue` for direct access to the stored
elements. Growth can initialise missing storage under a lazy map entry.
Opening a child creates nothing. Until its position exists, the child's
cursor reads as absent and refuses writes. A stored nil occupies a position.

Arbitrary insertion and removal can cost O(n) and change which task a
retained child edits.
Use a keyed collection when identity must survive reordering.

An iterator captures the initial size and visits live positions. Use
`tasks.execute(draft -> draft.forEach(Task::complete))` to complete all
tasks atomically. Iterate `tasks.snapshot()` for a consistent view of the
tasks. To count completed tasks from their stored states alone, read the
initialised vector once.

```java
long completed = 0;
for (AString state : tasks.value()) {
    if (DONE.equals(state)) completed++;
}
```

To restrict edits, extend `AVectorComponent` or `AListComponent`. Both
inherit `ASequenceComponent<V,S,C>`, where `V` is the stored element type,
`S` the sequence and `C` the child component. A domain can expose only
its own way of adding tasks.

```java
class Tasks extends AVectorComponent<AString,Task> {
    Tasks(AForkableCursor<AVector<AString>> cursor) { super(cursor); }
    @Override public Task get(long i) { return new Task(entry(i)); }
    public long addTask() { return append(TODO); }
}
```

For a mixed vector, extend `AVectorComponent<ACell,ALatticeComponent<?>>`
and select the child type by position in `get`. The domain supplies any
external paths and merge rules. Concurrent edits on both sides of a fork
conflict by default. See the [sequence examples and tests](../src/test/java/convex/lattice/SequenceComponentTest.java).

### Migrating component access from 0.8.20

Recompile applications and their adapters together. A caller compiled against
public `cursor()` or `storage()` can fail at runtime when those methods become
protected. Choose the replacement according to what the caller needs.

* **Optional read.** Give the component a domain getter that reads
  `cursor().getOrDefault(null)` once. A separate `exists()` check followed by
  `value()` can see two different states.
* **Live read-only view.** If an embedding API requires a cursor, select the
  authorised path inside the component and return a read-only view. For example,
  a component already bound to a checked owner can return
  `cursor().<ACell>path(USERS, owner).readOnly()`. An absent path stays absent
  until populated. Keep any checks on the owner's continued access in the
  underlying view so they still apply on later reads.
* **Default for editing.** Replace `source.withDefault(empty)` with
  `DefaultCursor.create(source, empty)` where the component binds its editing
  view. Reading the default leaves storage untouched. See
  [component-supplied construction](LATTICE_CURSOR_DESIGN.md#component-supplied-construction).
* **Signed draft.** Replace `owners.draft(key, signer).storage()` with a
  [typed draft](#wrapping-an-unsigned-component) if the wrapper will publish.
  For a domain component that already owns publication, an `OwnedMap` subclass
  can instead construct it over `authoringCursor(key, signer).fork()`. Edits
  stay private until that component syncs. The fork puts signing at publication.
* **Timestamped edits.** For the old `Timestamped` wrapper's stamp-on-edit
  behaviour, extend `ATimestampedComponent` with a clock and use its editing
  cursor for children. Use a [timestamped draft](#timestamped-publication)
  when a batch should get one timestamp at publication.
* **Persistence.** Move the persister from the component constructor to
  [`persist(persister)`](#retention-durability-and-networking) at the point
  where the application saves its working state.

## External component paths

`ALatticeComponent` exposes `value()`, `exists()` and `resolve`. Resolution is
`resolve(AString[] segments, int start, int end)`, the method domain components
override: it returns the component at segments `[start,end)` of a caller's
request, and an empty range returns the current component. A parent reads the
segments it owns and routes the rest to a child as
`child.resolve(segments, start + n, end)`, so `start` stays a position in the
request and routing allocates nothing. The array is the caller's, lent for the
call: a component reads it, never writes it, and copies anything it keeps.
`resolve(AString... segments)` resolves the whole array, refusing a null segment,
and `resolve(Path path)` a copy of the path's request, positioned as the path. A
component may override either to narrow its return type, as the value components
do. Resolution creates no stored state and keeps children on the current editing
view, including within a draft or transaction.

A `Path` is an immutable sequence of string segments, made from a caller's
request with `Path.of(segments...)`. Slices share the request's segments, so
nothing is copied, and each keeps its `position()` in the request, while
`request()` returns the whole request. `conj(AString)` and `concat(Path)` build a
longer path as a new request. A path is a non-canonical vector of strings for
in-memory use: it equals, hashes and encodes as the vector holding the same
strings, so lattice code can compare or store it like any vector. Other vector
operations that change it, such as `append` and `assoc`, give the canonical
vector, whatever values they add.

The base supports only the empty path. Each parent defines its external namespace
and selects the component responsible for the rest of the path. External addressing
is independent of the `child(ACell)` hook used for incoming merge delivery.

A segment that names no place in a component's namespace throws
`NoSuchPathException`, as the base does for any other path. It is thrown only by
resolution, while the caller's segments are in hand. It carries the path from that
segment, still positioned in the request, so a service can tell a caller's unknown
path from a fault and say where the path stops. This differs from a place that
exists but holds no value, which reads as absent. Like `PathWriteException` below,
it is a `LatticePathException`, an `IllegalStateException`: the path is well
formed, but does not fit the namespace or data it addresses.

Two value components supply reusable addressing policies:

| Component | Segment interpretation |
|---|---|
| `ValueComponent<V>` | Literal `AString` keys, without inspecting the current value during resolution |
| `JSONValueComponent<V>` | Keys as the JSON rendering shows them, explicitly selected by the parent |

The JSON variant lets a client address what it reads in the
[CAD044](https://docs.convex.world/docs/cad/json) rendering of a value, for these
containers and key types:

- In a vector or list, a segment is a position: a non-negative decimal integer
  with no sign, whitespace or leading zero.
- In a map or Index, a segment names the first existing key, including one holding
  nil, from: the string itself; the keyword, then the symbol, with that name; then
  the blob, address and integer that `Blobs.parse`, `Address.parse` and
  `AInteger.parse` read from it. Blob keys therefore take hex with or without `0x`.
- A segment naming no existing key keeps its string key, as parsing JSON would.
  The component there is absent, and is written only once its container holds
  that key.
- Sets and other values have no addressable children.

Selecting this variant declares the intended addressing policy; it does not
validate the whole value as JSON.

JSON resolution selects keys from one snapshot. A returned component keeps those
keys: resolve again to interpret a later container shape. A resolved position
becomes absent if its container becomes a map, as does an integer map key if its
container becomes a sequence, and writes through such a handle refuse the
incompatible container. Neither variant creates a missing entry or container, or
supplies a merge rule. A parent needing those behaviours provides them explicitly.

A resolved value component keeps only its keys, in its cursor: the literal
segments, or the keys JSON resolution selected. A write through it that cannot be
made throws `PathWriteException` with those keys from the first that cannot be
written, and that key's depth among them, as any cursor path write does. Either
its entry does not exist, or its container is absent or cannot hold its key: a
scalar, a set, a position past the end of a sequence (appending included), or a
key of the wrong kind. For an absent container, the container is the value the
keys before it reach, or the component's own value when nothing precedes it. A
write through a signed envelope is refused with `IllegalArgumentException`, as for
any cursor. A write that changes nothing is refused in the same places: the
refusal depends on where the write would go, not on its value. A new entry is
made by writing its container.

`value()` uses the strict cursor read contract from
[CAD035](https://docs.convex.world/docs/cad/cursors): absent or unresolvable
locations throw `MissingValueException`, while stored nil returns null.
`exists()` is true for stored nil. Inside the component an optional read can use
`cursor().getOrDefault(fallback)`. Resolution does not grant signing authority or
change the publication rules of
[CAD045](https://docs.convex.world/docs/cad/lattice_apps).

## Publication and delivery

State crosses distinct boundaries:

```text
private edits -> component destination -> published host root
                                              |
                                    retention and replication
                                              |
                                       durability barrier
```

Each publication stops at its immediate destination. Publishing a child does
not publish an enclosing draft; publishing an application does not save the host.
The host publishes only state already present in its root. It never implicitly
accepts outstanding application or user drafts.

This lets an application choose immediate publication, a batch boundary or an
explicit user action without changing its domain operations. It also prevents
an unrelated network event or another application's save from accepting work
that is still under review.

Incoming delivery is a separate operation. A receiving application can merge
into live state, keep the result staged, or ignore it. Delivery does not invoke
application publication. An acknowledgement of delivery therefore does not
promise that private results have been published or saved.

Root and path delivery must enforce the same merge and authorisation rules.
Routing cannot bypass an enclosing signed boundary: a remote sender supplies a
complete envelope, not an unsigned update to a field inside it. Domain views
that only provide local operations need an explicit receiving component when
they are exposed to replication.

Delivery to several applications is sequential and can partially succeed.
Receiving merges must tolerate duplicate delivery; failures do not undo earlier
applications' changes. Registration itself neither replays previous deliveries
nor publishes pending edits.

Acceptance does not define disclosure. A component can ignore unknown incoming
regions while preserving unknown regions already held locally. That does not
produce a restricted serving view: disclosure needs an explicit projection.
Absence in a partial view is not evidence that the corresponding data was deleted.

## Component snapshots

Use `component.snapshot()` for a read-only component over its
current working state, including unpublished edits. The default calls
`rebind(storage.snapshot())`. It captures one storage value without a
transaction, child sync, signature or persistence. The component rebuilds
its editing views and children against the fixed cursor. A component that
doesn't support rebinding must supply its own implementation or refuse
the operation. Override the return type when callers need a specific
domain API.

Read-only applies to the captured storage. Rebinding can retain configuration
such as a signer. A signed component can still sign the frozen payload when
explicitly asked. For just the data, share the immutable value.
`TimestampedDraft.snapshot()` returns its working child on fixed storage.
The publication baseline and signing destination stay with the draft.
Use `record()` or `signedValue()` on the draft to prepare a publication.

The default covers children derived from the binding, including different
paths in one root. Independent mutable sources need an override that captures
them too. An enclosing component can coordinate those captures when
required. A cursor snapshot by itself gives no ordering across roots.
See [fixed snapshots](LATTICE_CURSOR_DESIGN.md#fixed-snapshots).

### Watching local changes

Watches are experimental. Components and cursors offer `watch` and `watchWeak`.
Components also offer `watchAsync`.

Use `component.watch(callback)` to follow a working location until you close
the returned `Watch`. For example, a watch on a fork sees its private edits.
The destination sees only the result published by `sync()`.

```java
var live = new UnionSet<CVMLong>(Root.create(Sets.empty()));
var draft = live.fork();
var edits = new ArrayList<ASet<CVMLong>>();
try (Watch watch = draft.watch((before, after) -> edits.add(after.value()))) {
    draft.add(CVMLong.ONE);
    draft.sync();
}
```

The callback receives two fixed, read-only views of the same location. Test
`exists()` before `value()` when that location can be absent. A stored nil is
present. Registration sends no initial snapshot. Each successful commit that
changes the visible value or presence triggers one call, even through another
binding, ancestor replacement or incoming merge. An unchanged sibling, an
equal replacement and a failed commit are silent. A fork also sees any change
it adopts during reconciliation. Watching starts no network activity.

`watch` and `watchWeak` run callbacks on the committing thread, which may still hold
a claim. Keep them short and avoid writing back or waiting for other writers.
Concurrent commits can deliver concurrently and out of order. A callback
exception leaves the commit intact and other watches active. Closing a watch
is idempotent and allows an in-progress dispatch to finish.

Use `component.watchAsync(callback)` when a callback might block. Each change
starts a new virtual thread with the same fixed snapshots. The writer does
not wait for it. Calls can overlap and run out of order even with one writer.
Closing the watch neither waits for nor cancels callbacks already dispatched.
Slow callbacks can accumulate without limit, each holding its snapshots.

To handle a single writer's changes in order, pass them from a synchronous
watch to a single-thread executor. Changes from concurrent writers can still
arrive out of order. The executor's queue is also unlimited. Here, closing
stops the watch first, then waits for the changes already queued.

```java
try (var worker = Executors.newSingleThreadExecutor();
        Watch watch = component.watch((before, after) ->
            worker.execute(() -> save(after.value())))) {
    // Edit the component while the worker saves each version.
}
```

If a consumer only needs to refresh, use a synchronous watch to signal a
[LatestUpdateQueue](../src/main/java/convex/core/util/LatestUpdateQueue.java)
directly. The queue holds one pending signal. A single consumer can wait on
`take()` and read the current state, even if notifications arrived out of order.

```java
var refresh = new LatestUpdateQueue<Boolean>();
try (Watch watch = component.watch((before, after) -> refresh.offer(Boolean.TRUE))) {
    // On the consumer thread, wait for a change and read the current value.
    refresh.take();
    render(component.value());
}
```

Both `watch` and `watchAsync` keep the callback active even if you discard the handle.
For a subscription that should end with its owner, store the result of
`watchWeak` on that owner. For example, a view can hold a field like this
and close it when the view is disposed.

```java
private final Watch updates = component.watchWeak((before, after) -> refresh());
```

Keep the handle for as long as you want to receive updates. It keeps
temporary callbacks and cursor views usable. Once the handle becomes
unreachable, its registration is removed automatically, even on an idle
source. Keeping only the callback is insufficient. Cleanup depends on
garbage collection, so close the handle for immediate removal.

By default, `watch`, `watchWeak` and `watchAsync` on a component call the
corresponding methods on `component.getWatcher()`. Override `getWatcher()`
to customise all three. Overriding only `component.watch(...)` affects only
that method. Custom watchers that capture an owner in a projection
or require cleanup on a particular thread should supply their own
`watchWeak(...)` or use `Watcher.create` with an observable cursor.
The default watcher uses the visible value and needs no `rebind()`.
For typed domain methods, override `getWatcher()` with a more specific return
type. For example, if `Counter.rebind` supports fixed snapshots, callers of
`counter.getWatcher().watch(...)` can use `Counter` methods on both snapshots.

```java
@Override public Watcher<Counter> getWatcher() {
    return Watcher.create(storage, this::rebind);
}
```

Strong and weak watches share common path prefixes, including separately
constructed entry views of the same key on one map component. At a branch
in a hash map or Index, only changed watched keys need their views
evaluated. Other containers and general projections use their ordinary
reads. Delivery order across locations is unspecified.

Fixed snapshots and computed cursors without a working root reject registration.
See [ComponentWatchTest](../src/test/java/convex/lattice/ComponentWatchTest.java).

### Keeping history

Capture at the boundary you want to revisit. A working snapshot can include
edits that will never be published. For an exact publication, keep the
published value including any signed envelope. A later signature over the
same payload cannot tell you which envelope was present at capture.

The experimental [`History<V>`](../src/main/java/convex/lattice/History.java)
component stores exactly one `AVector<V>`. Each element is the immutable
value itself, so unchanged branches can be shared. Its zero-based position
identifies the event even when the same value recurs. A hash stored as bytes
would identify content without retaining it.

For example, a root holding an application and two earlier versions could be

```clojure
{:state   {"counter" 2}
 :history [{"counter" 0} {"counter" 1}]}
```

Keep the history alongside the application. Capturing the enclosing root
would nest the previous vector in every entry. To reconstruct this two-field
root immediately before append `i`, pair the state at `i` with the first
`i` entries. For example, at position 1 the counter was 1 and the history
contained only `{"counter" 0}`.

```java
var state = Keyword.create("state");
var versions = Keyword.create("history");
var root = Cursors.root(Maps.of(state, Maps.of("counter", 0), versions, Vectors.empty()));
var app = new ValueComponent<ACell>(root.path(state));
var history = new History<ACell>(root.path(versions));
long i = history.capture(app);
var past = app.rebind(history.at(i));
var priorRoot = Maps.of(state, past.value(), versions, history.prefix(i).value());
```

To visit several versions, `var saved = history.versions(app::rebind)`
captures the history once. `saved.get(i)` and iteration bind typed children
on demand. They read from that fixed snapshot, so later appends stay out
of the view and writes through the children fail.

Use `History.create()` for an independent timeline. To record a subtree,
pass the resolved component to `capture`. To revisit a path with its original
parent context, capture the parent and resolve the path on its historical
binding. A component that supports forks can edit a private copy of a
historical version. Syncing it back to the immutable cursor fails.

Capture reads the working value once, then appends it atomically. For an
exact pre-append root under concurrent writes, bind both components to a
common transaction draft. A missing source fails and a stored nil is recorded.
Concurrent edits to a history fork and its destination conflict on sync.
The prototype defines no network merge or automatic pruning.
See [HistoryTest](../src/test/java/convex/lattice/HistoryTest.java).

Capture alone gives no durability or garbage collection guarantee. Checkpoint
the root containing the versions you need. On reopening, read the retained
value from the open store and bind the corresponding component to
`Cursors.immutable(value)`. A virtual view also needs the matching projection
and configuration. Keep its reads independent of live services and clocks,
or save the rendered output if exact reproduction requires it.
See [CAD048](https://docs.convex.world/docs/cad/stores) and
[CAD049](https://docs.convex.world/docs/cad/etch_gc).

#### Looking up a version by time

Supply a timestamp reader to keep the same vector in non-decreasing time
order. For a drive with a standard `:timestamp` record, use the existing
map reader.

```java
var history = History.create(ATimestampedComponent.mapOrder());
history.capture(drive);
// After further captures, revisit the drive at the requested time.
var version = history.asOf(time);
if (version.exists()) {
    var past = drive.rebind(version);
    var workingCopy = past.fork();
}
```

`asOf(t)` uses binary search to find the **last append at or before t**.
Equal timestamps retain append order. A time before the first entry gives
an absent immutable cursor. An older append fails and leaves the history
unchanged, even if the source clock has moved backwards.

The reader can be any stable `ToLongFunction<V>`. For a directory node,
for example, use `new TimestampOrder<>(DLFSNode::getUTime)`. The reader
selects the meaning of time. To search by capture time, store that time
with each value. Reading a live clock during a search would change the
ordering of earlier versions.

The reader belongs to the binding. Supply it again when reopening stored
history with `new History<>(cursor, reader)`. All writers must preserve
the order. Use `validateOrder()` to check an imported vector once before
accepting it. For an existing vector known to be sorted, `history.asOf(t, reader)`
also works without configuring an append policy.

#### Try the time machine

Run [TimeMachineExample](../src/test/java/convex/lattice/app/TimeMachineExample.java)
as a Java application, or run this command from the repository root.
On Windows use `.\mvnw.cmd` in place of `./mvnw`.

```sh
./mvnw -q -pl convex-core test-compile org.codehaus.mojo:exec-maven-plugin:3.6.3:java "-Dexec.classpathScope=test" "-Dexec.mainClass=convex.lattice.app.TimeMachineExample"
```

Each landing saves the fuel level and a DLFS file, `/flight.txt`, in one
transaction. Rewinding to day 7 takes you back to the Moon. Compare the
root hash with the one printed on day 5. Fork that checkpoint and the
ship can fly to Venus while the original ends up on Ceres.

Try adding `"-Dexec.args=14 Europa"` to the command. Pick any day from
0 to 20 and a destination. Each run starts a fresh mission in memory.

The mission uses `history.prefixAsOf(day)` to get a fixed timeline
**including** every checkpoint on that day. Its last entry and the
timeline together reconstruct the application just after that save.
[TimeMachineTest](../src/test/java/convex/lattice/app/TimeMachineTest.java)
also shows how to recover a deleted file and how a rejected checkpoint
rolls back the entire flight.

## Forks and transactions

A **fork** is a reusable private working copy. A **transaction** creates a
fresh draft for one operation. Both use the component's reconciliation policy
when publishing to their immediate destination.

| Operation | Destination |
|---|---|
| Commit on a live component | Its location in the enclosing state |
| Commit on a fork | The fork's working state |
| Nested commit on the outer draft | That draft, still private until the outer commit |
| Sync a component fork | The location from which it forked |

A commit into a fork leaves publication to a separate `sync()`. This lets a
component prepare a batch of edits before publishing or signing. A failed sync
keeps the fork's edits. Publication at one boundary gives no guarantee of
replication or durability.

### How a transaction commits

1. Read the component's value as `base`. A missing location without a default
   raises `MissingValueException` before the callback runs. Stored nil is a value.
2. Run the callback on the draft. A parent that manages forked children calls
   `syncChildren()` on the draft to gather their edits. The resulting value is `own`.
3. Reconcile with the current destination, `other`. Apply any required signing
   or stamping and install the result atomically.

When only one side changed, take that side. When both changed, the default
`ALatticeComponent` policy reports a conflict. A component may instead
combine the changes or choose a side according to its rules. For example,
`LatticeComponent` passes `own` first to its lattice, so a rule that prefers
its first argument on a tie favours the working copy.

If another writer wins the compare-and-set (CAS), publication retries the
same draft against the latest `other`. If reconciliation instead throws
`MergeConflictException` during optimistic commit, the transaction takes a
local claim and reruns the callback if its input changed. A conflict under
the claim fails the transaction. A fork has no callback to rerun.

`transact` returns the result computed by the callback whose draft committed.
Reconciliation can change the stored value without recomputing that result.
`execute` returns nothing.

To coordinate work around every transaction on a component, override
`runTransaction(exclusive, action)`. Both `transact` and `execute`, including
their asynchronous and exclusive forms, go through it once per transaction.
Delegate to `TransactionalComponent.super.runTransaction(exclusive, action)`
to keep the usual draft and commit rules. Any retry happens inside that call.
A component can always request exclusive execution by passing `true`.

### Transactions on selected paths (experimental)

Use `ancestor.paths(...)` when a decision depends on a few disjoint paths.
It returns a live cursor over a map keyed by the complete path vectors.
Include paths that the decision only reads, such as a quota.

```java
var jobs = Vectors.of(JOBS);
var user = Vectors.of(USERS, alice);
var quota = Vectors.of(QUOTA);
var selected = ancestor.paths(jobs, user, quota);

var id = Transactions.transact(selected, draft -> {
    checkQuota(draft.get(quota));
    var job = createJob(draft.path(jobs));
    addToIndex(draft.path(user), job);
    return job;
});
```

A concurrent edit outside the selection can retry the ancestor CAS without
repeating the callback. A conflict inside the selection retries the whole
decision under the ancestor's claim. Both edits commit together.

For **independent** operations, each callback can have its own draft path.
On retry, the transaction reuses the results for inputs unchanged by value.

```java
Transactions.executeAll(ancestor,
    Transactions.at(jobs, draft -> archiveCompleted(draft)),
    Transactions.at(user, draft -> updatePreferences(draft)));
```

Choose existing paths. The map omits missing paths and retains stored nil.
It accepts replacements only. To create or remove an entry, select its
container. `executeAll` requires every input to exist before it runs a callback.

These operations use the supplied cursor's write policy. Select paths on the
unsigned side of a signing view. Navigation does not recreate child component
policies or run a component's transaction override.

### Host forks

A host fork is a detached host with its own applications and optional store.
Sync exchanges roots through each host's normal application delivery. The
applications on each side decide what to merge and publish. Saving the fork
does not exchange roots or restore that relationship on reopening.

Use a separate store for a large or durable draft. Exchanging roots must
transfer reachable cells to the receiving store so it can keep the accepted
state after the draft store is discarded.

### Transactions across regions and working copies

A region container combines changes to different regions. If both sides
edit the same region, its child reconciles the two values. The container
handles removals. This works when each region can change independently.

**Edits to different regions can interact.** Suppose at least one of two
switches must stay on. Two transactions each see both on and turn off a
different switch. Combining their edits by region leaves
both off, even though each commit is atomic. The enclosing component can
check the combined state in `reconcile` and throw `MergeConflictException`
if it would turn off both switches.

### Adding changes and checking limits

For an [additive counter](../src/test/java/convex/lattice/app/AdditiveCounterTest.java)
with an initial integer and unconditional additions, `reconcile` can return
`other + (own - base)`. The difference is the draft's net addition. Two
transactions starting at 10 and adding 1 can each return 11 from their
drafts. Each commit applies its own addition atomically to the latest
count, giving 12. A serial execution would return 11 to one caller and
12 to the other.

This assumes each independent edit commits once and the sums fit the
integer range. A reset, a conditional update or a duplicate delivery
cannot in general be distinguished from an addition using three snapshots.
Keep that policy local to forks and transactions. Replicated counters
need a way to recognise updates already included in a snapshot.

In [ShopExample](../src/test/java/convex/lattice/app/ShopExample.java), two
orders can each see the last item in stock. The shop rejects a combined
change that would make stock negative. An optimistic transaction then
checks the new stock and finds the item sold out. A fork that oversold
fails to sync.

### When a decision needs local ordering

Use `exclusive()` on a common parent when the decision must run in sequence
with other local writes. Choose a boundary that **every relevant writer passes
through**. For example, claim the container for a decision across two regions.
Keep the callback short because other writers through that boundary wait.

A region claim cannot stop a write made directly to its parent. A fork's
claim protects its working copy, and sync still has to reconcile with its
destination. For operations involving several claims, follow the
[claim order](LATTICE_CURSOR_DESIGN.md#claims-and-lock-order).

## Ownership and authoring

A [node](https://docs.convex.world/docs/cad/lattice_node) stewards a lattice
root. A principal is an entity such as a person, organisation or agent that
can own state or authorise actions. A [DID](https://docs.convex.world/docs/cad/did)
can name a node or a principal. One node may serve many principals and one
principal may use several nodes.

Keep the roles explicit. For example, a service might store a user's records,
manage credentials for an agent and relay a message from another node. When
the agent asks to edit the user's records, the application still needs to
establish who authorised that edit. Hosting data, managing keys, providing a
service and acting for an owner each have their own scope. Publishing a
roster of the principals served is a separate disclosure decision.

An owned region maps identities to signed values. The identity may be a public
key, a DID or another identifier interpreted by the region's authority policy.
The cryptographic signature proves which key signed; the bound authorisation
rule decides whether that key may write for this owner. Several keys can be
authorised for one identity.

`DIDKeyAuthorizer.CONVEX` accepts a direct Ed25519 `did:key` and its
[hosted identities](https://docs.convex.world/docs/cad/did#hosted-identities-in-convex-applications).
For example, an agent identified by the suffix `:u:sample:g:scout` can
have the venue sign for it without holding a private key. Keep permissions
keyed by the complete DID. Check that the signed payload names that exact
subject before accepting it. Otherwise a signature made for one subject
could be attributed to another controlled by the same key.

Use `DIDKeyAuthorizer.STRICT` for direct keys alone, including when the
owner appears only outside the signature. `HOSTED` is an alias for
`CONVEX`. The `forState` authorisers add account and selected named DIDs
to the Convex default. This policy concerns signing authority. DID
document resolution, encryption recipients and transport identity have
separate rules.

Verification and signing are separate capabilities. A replica can verify and
retain an existing envelope without a private key. If merging would create a
new payload, an authorised signer must produce its envelope. Without that
capability, the public merge retains the established value rather than inventing
a signature. The owner is responsible for reconciling divergent signed state.

An owner collection keeps three decisions separate. The owner verifier
authorises a key. `PayloadMerge.of(accepts, delivery)` checks unsigned payloads
and combines incoming values. The child's `reconciler()` combines accepted
local edits against their common base. For example, a counter can keep the
maximum on delivery and add independent increments on publication. For a
counter component with `valid` and `receive` methods, bind its rules once.

```java
PayloadMerge<AInteger> incoming = PayloadMerge.of(Counter::valid, Counter::receive);
var owners = new KeyOwnedIndex<>(storage, incoming, counter.reconciler());
```

The admission check must cover a first envelope at an empty slot. It also
applies to locally signed results. These functions need no lattice, zero
value or child paths. If one lattice supplies both delivery and publication,
the shorter `new KeyOwnedIndex<>(storage, lattice)` binds it for both.
`OwnedMap` and `OwnedIndex` also take an owner verifier before the reconciler.
When an owner rule supplies only admission and delivery, concurrent payload
edits raise `MergeConflictException` unless the collection supplies a local
policy.

`AOwnedMap` publishes a fork or transaction owner by owner. A change on just
one side survives, including removal. For an entry changed on both sides,
`reconcilePayload(owner, base, own, other)` calls the bound function. Override
that method to select a policy by owner. A policy spanning owners belongs in
the collection's three-way `reconcile`. Forks reuse the supplied function.
When the function depends on a particular child binding, supply the rebound
child's function in `rebind`.

An authoring collection can override `signer()` to supply its existing
owner-aware signer for delivery and publication. Selecting either signed
input reuses its envelope. If publication needs a new envelope and no
authorised signer can produce it, `sync()` throws `MergeConflictException`.
The destination and fork keep their snapshots, so the caller can retry.
An override of `mergeValues` controls incoming delivery only.

Authorising several writers for an identity does not coordinate those writers.
They still need compatible merge and timestamp policies for the entire signed
value. Signing a subtree makes the owner responsible for that subtree; neither
transport identity nor permission to connect grants authority to author it.

Local authoring uses the same owner and payload rules as incoming acceptance.
A signer cannot change the requested payload or substitute its own authority
policy. Signed editing views keep this enforcement around ordinary domain
operations. Unsigned drafts allow a batch to be signed once when it reaches its
signed destination; intermediate drafts remain private.

On an `ASignedComponent`, `value()` reads the unsigned value. Use `signedValue()`
when you need a signed snapshot. A live view returns its current envelope.
On a draft, the first request signs the current payload and leaves the draft
private. Later requests and `sync()` can reuse the last signature for an equal
payload, including after persistence. Each use checks the owner's current
authorisation. If the key is no longer authorised or reconciliation changes
the payload, the draft needs a new signature. Without an authorised signer
that operation throws `IllegalStateException`. An absent slot or nil draft
returns `null`.

### Wrapping an unsigned component

`SignedWrapper` gives an ordinary component a private unsigned working copy.
For example, with a key-owned index of sets and an authorised key pair:

```java
var draft = owners.draft(keyPair.getAccountKey(), keyPair::signData,
    UnionSet<CVMLong>::new);
draft.component().add(CVMLong.ONE);
draft.execute(attempt -> attempt.component().add(CVMLong.TWO));
var snapshot = draft.signedValue(); // optional, still private
draft.sync();                       // publish to the owner's slot
```

The factory binds a child directly to the supplied cursor. The wrapper keeps
that child and makes a fresh one on each fork or transaction attempt. Edits,
child sync and nested commits use unsigned storage. Wrapper sync prepares the
child and reconciles through its policy before signing. A snapshot covers the
current working value and leaves outstanding forks alone.

Opening a draft does not configure its parent. The wrapper delegates to its
own child at draft sync. Bind the same policy at collection construction
when a later collection sync must reconcile using that rule. A plain signed
draft without a child or domain override refuses concurrent local edits.

Use the wrapper for incoming envelopes. Its signed lattice verifies and merges
them. The child is for local operations. To bind an existing signed destination
directly, use `new SignedWrapper<>(rule, destination, signer, factory)`.

### Timestamped publication

If the application already maintains a timestamp, supply a reader. For example,
a backup of one named DLFS drive can use the timestamp on its drive record.
Here the backup accepts only the given DID, key and drive name.

```java
var publicKey = keyPair.getAccountKey();
var owner = DID.forKey(publicKey);
var name = Strings.create("home");
var order = new TimestampOrder<AHashMap<Keyword, ACell>>(record ->
    DLFSDriveRecord.isValid(record) && owner.equals(record.get(DLFSDriveRecord.OWNER))
        && name.equals(record.get(DLFSDriveRecord.NAME))
        ? DLFSDriveRecord.timestamp(record) : null);
var owners = new OwnedMap<AString, AHashMap<Keyword, ACell>>(storage, order,
    (subject, key) -> owner.equals(subject) && publicKey.equals(key));
var draft = owners.draft(owner, keyPair::signData, drive::rebind);
```

The reader returns an integer cell in the signed 64-bit range or nil to reject
the record. Check any application-specific constraints needed for admission.
The owner collection verifies the envelope and selects the entire record with
the later timestamp. A tie keeps the held envelope. A replica needs only the
owner rule and ordering. It never opens a drive or runs child reconciliation.

For the standard `:timestamp` field use `ATimestampedComponent.mapOrder()` or
`indexOrder()` as defined by [CAD045](https://docs.convex.world/docs/cad/lattice_apps).
A live `ATimestampedComponent` can validate timestamps supplied by its domain
operations or stamp each changed write from a clock.

To stamp a batch of private edits once at publication, supply a writer
separately. The following profile keeps its name and timestamp in the same map.

```java
var order = ATimestampedComponent.mapOrder();
var owners = new KeyOwnedIndex<>(storage, order);
var stamp = ATimestampedComponent.stamping(order, clock, ATimestampedComponent::stamp);
var draft = owners.timestampedDraft(owner, keyPair::signData, stamp,
    MapComponent<Keyword, ACell>::new);
draft.component().put(Keyword.intern("name"), Strings.create("Ada"));
var snapshot = draft.signedValue();  // private, optional
draft.sync();                        // publish to the owner's slot
```

For unsigned storage use `ATimestampedComponent.draft(storage, stamp, factory)`.
`TimestampedDraft.record()` prepares a private record. Sync reconciles the full
record using the child's policy before stamping and signing. An unchanged
snapshot can be reused while the key remains authorised. A failed publication
leaves the destination and working edits intact. Clearing to nil removes the
local record. To replicate a deletion, publish a timestamped empty record.

### Projecting a child from a record

Use `ProjectionCursor.create(storage, read, write)` for a writable view of part
of a record. Use `new ProjectedComponent<>(storage, read, write, factory)` when
the child also supplies the reconciliation policy for that part. The factory
binds the child directly to the projection. The reader and writer handle nil
records, and the writer preserves unrelated fields of the current record.
The child is available through `component()`. For a large batch, fork the child
and sync that fork back to the projection once.

Projection works independently of signing and timestamping. When composed
inside a draft, the outer draft still reads and publishes complete records.

### Clocks and admission

Clocks apply to local writes. Incoming values retain their signed timestamps;
merging does not re-stamp them. Resolve authority data outside atomic operations
so verification uses locally available information.

An operation that chooses its own timestamp keeps it through atomic retries,
while a `StampedCursor` reads its clock on each attempt. Reusing a timestamp
creates a tie rather than an implicit increment. This keeps time
policy explicit and reproducible; applications needing ordered delete and
recreate operations must supply timestamps that express that order.

### Validation on receipt

A connection tells us how a message arrived. A valid challenge response
shows that a signing operation took place for that challenge. A compromised
node can produce one. Neither the connection nor the response establishes
who authored a subsequent message or whether its contents are valid.

Apply resource limits and check the message format and protocol context.
Verify required signatures over the relevant contents, check the signer's
authority and validate the payload against the receiving application's rules.
A valid signature can cover a malformed value or a request the signer has
no right to make. Where replay matters, check freshness or duplication too.

For example, a hub may relay another owner's signed update. The receiver can
limit what it accepts from that hub, but the owner's update faces the same
validation whether it arrives directly or through the hub. A trusted route
never exempts an update from these checks.

Merge is the acceptance boundary for incoming data. Recognising the shape of a
candidate accepts neither its signature, its owner nor its contents, so each
component's merge enforces its own rules, on the incoming value only and as it
merges. Its parameter is any cell, since untrusted data has no type until it is
checked: a value that is not of the component's type changes nothing. Each value is
judged by the component that defines it: a container hands its children's values on
unchecked, and checks only what it defines itself, such as its keys. Held state passed those rules when it was admitted and is not checked again.
A merge checks the incoming value where it differs from what is held, and all of it
where nothing is held, so its cost follows the change rather than the size of the
value. Updating authority data affects later checks without removing or displacing
anything accepted before ([CAD038](https://docs.convex.world/docs/cad/lattice_auth)).
Reconciling a fork must give the same result as merging, and both sides are held
values, so it repeats none of these checks. Raw cursor access remains trusted
application code; component boundaries are not a sandbox between code sharing a
process.

`ComponentChecks`, in `convex.test.lattice`, checks a component against these merge
and reconcile rules for its tests. Given sample deliveries, or two domain edits for a
component that receives none, each check returns the first rule the component breaks,
or null, so a test asserts that the result is null. Given a container's child and
deliveries for it, `checkChildDeliveries` checks that the container leaves each one to
the child, judging none of them itself.

## Retention, durability and networking

The host can have no store, a memory store or a durable store. Opening restores
retained state before applications are constructed. Starting afresh over existing
state must be explicit. The service owns the store's lifetime; applications and
network attachments borrow it.

Writing immutable cells, retaining a root and completing a durability barrier
are separate operations. Cells written without a retained root are not a promise
of recovery. A checkpoint retains one host snapshot and completes the store's
barrier. It excludes private application drafts and writes arriving after that
snapshot. A failed barrier does not roll back publication already performed.

Choose a [watch](#watching-local-changes) according to the change you need to see.

| Watch | Fires when |
|-------|------------|
| `host.watch(...)` | The working root changes, for example on application sync. |
| `host.retained().watch(...)` | The store accepts a changed root during host sync, before replication. |
| `host.durable().watch(...)` | A successful host flush confirms a changed root on a persistent store. |

```java
try (Watch watch = host.durable().watch((before, after) -> saved.set(after.value()))) {
    application.sync();  // commits to the working host
    host.sync();         // writes the store root and offers it for replication
    host.flush();        // confirms the retained root to the watch
}
```

`retained()` and `durable()` are live, read-only `ValueComponent` views.
Reading either view writes nothing. Check `exists()` before reading an unset
root. An explicitly stored nil is present. The retained view starts with the
store's current root, if any. A later publisher or flush failure leaves it
in place. Without a store or with a discarding `NullStore`, it stays absent.

The durable view starts absent even on open, since the store may have pending
writes. It stays absent on a memory-only host. Several syncs can share one
flush. Only the last retained root is confirmed, excluding newer working
edits. A failed flush leaves the last confirmation unchanged. Use
`host.checkpoint()` to sync and flush one snapshot together.

Automatic sync and flush, checkpoints and the final save on close follow
the same rules. Equal roots and `persist()` alone are silent. Use one host
to write the store root and flush through that host. Direct store operations
bypass these watches. Keeping a previous snapshot does not protect its cells
from store garbage collection.

Retained and durable watches and the publisher run synchronously under the
host's publication lock. They can read the host. Calling `sync()`, `flush()`,
`checkpoint()` or `close()` on that host, or closing its automatic sync or
flush worker, throws `IllegalStateException` in the callback. An uncaught
watch exception is logged at WARN and the outer operation continues. Keep
callbacks short and never wait for another thread to publish or close the host.

Component `sync()` reconciles working state into its immediate destination. It
does not persist intermediate working state. The destination owns its update
behaviour, which may include signing or storage writes. An extender may add
persistence to its own sync policy.

Any component can persist its working state explicitly with `persist(persister)`,
naming the function to persist through, normally `host::persist`. A component over
a working copy of its own switches that copy to the stored cells, so they can
leave memory. Before the copy has synced this is an interim save of work in
progress, such as a large import; after a host save it only switches to cells
already stored. A component over a path or view persists the value at its own
place, and the working copy that holds it switches there and nowhere else: to
persist a whole working copy, persist the component bound to it. The call then
reaches the children the component manages in working copies of their own, as
`sync()` does. A child someone else holds, such as a draft or a fork of the
application, is persisted by whoever holds it. On its own, persisting publishes,
signs and retains nothing as the root; recovery also requires retaining the
snapshot and completing the store's durability barrier.

When building a large value, persist completed parts while the work is in
progress. A component can only save what its cursor already holds. For a blob
that will be installed in one edit, stream into
`BlobOutputStream.create(host::persist)` with a disk-backed host. The builder
periodically replaces completed branches with the cells returned by the
persister. Etch uses soft references for those branches, so the JVM can
reclaim them while the stream is still open. A custom builder must likewise
keep the returned cells and release references to the originals. See
[large DLFS writes](../../convex-dlfs/docs/DLFS_DESIGN.md#large-files-and-working-memory).

A host save does not switch a separate working copy's cells, so a long-lived
working copy keeps what is written to it in memory until it is persisted. An
application that saves through its host can call `persist(host::persist)` on
itself afterwards. To release a copy's memory each cycle, persist after its sync
rather than before: a sync that merges changes from both sides builds new cells,
which stay in memory until the next persist. An unchanged copy also adopts its
destination's saved cells on a later sync
([cursor persistence](LATTICE_CURSOR_DESIGN.md#persistence)). A component holds no
store, and each `persist` call names the function its working copy is persisted
through. Whether and when to persist a working copy is the application's policy.

An application can instead persist at each sync by forking from a persisting view,
`super(PersistingCursor.create(host.cursor(), host::persist).fork())`. Each commit
then stores its cells and the application's working copy adopts them. Components
that write straight into that working copy need no persistence call: what they
write is stored when the application syncs. Nothing is saved before the commit,
and a component with a working copy of its own is not released by it
([cursor persistence](LATTICE_CURSOR_DESIGN.md#persistence)).

State that is not meant to be shared externally, such as configuration or what
a node has seen of others, lives in the owner's slot in `:local`, one record per
service; it may still be replicated for backup. An
`ALocalComponent` edits a private copy of its record and writes it into the slot
with one signature when the application syncs it, so the application decides how
many edits share a signature. Domain subclasses can implement `rebind` using the
protected constructor taking working storage, a clock and an optional persister.
It binds the supplied cursor directly and reinstalls timestamping, so forks and
transaction drafts keep the domain's editing policy. Rebinding must retain the
clock and other domain configuration; signing remains at the original slot.

The service chooses when to promise durability. It can checkpoint before
acknowledging a durable request or, when delayed durability is acceptable, have
the host sync and flush on a schedule. The host never chooses which applications
sync: the service names them. Background workers must expose failures, and
closing the host always ends with a full save; see
[persistence](../../convex-peer/docs/PERSISTENCE.md#logical-publication-and-durability).
At shutdown the service saves what it keeps in a final checkpoint, which its node
sends to peers as it closes; see [shutdown](../../convex-peer/docs/SHUTDOWN.md).

Separating these boundaries avoids forcing every edit to pay for a disk barrier
or a network round trip. It also makes completion precise: a local edit, retained
snapshot, durable save and remote delivery are different promises. None means
that every replica is globally up to date. Failure in replication cannot undo
an already completed local publication.

Networking does not decide that saving policy. Attaching or closing replication
neither publishes application drafts nor supplies a durability guarantee; closing
sends only what the host has already published. A host and its applications
remain usable after networking closes. Propagator groups
choose what to serve and whom to exchange with; delivery still passes through
the application's acceptance rules.

Large-data components such as DLFS can write immutable blob branches to an
explicitly supplied store during editing. This limits memory use without
publishing the file tree. Abandoned edits may leave unreferenced cells, but do
not change retained application state.

See [persistence](../../convex-peer/docs/PERSISTENCE.md) and
[lattice networking](../../convex-peer/docs/LATTICE_NETWORKING.md) for the runtime
contracts.

## Service anatomy

A service is the process that runs lattice applications: it holds their data and,
when networked, replicates it. Everything that runs belongs to the service, which
starts each part, owns it and stops it.

| Part | Role | Classes |
|---|---|---|
| Main class | Reads configuration, opens the store and keys, assembles the other parts, launches them and shuts them down in order | One per service, such as `convex.dlfs.Main` |
| Store | Holds cells and the retained root; the other parts borrow it | `EtchStore` |
| Host | Holds the published root and its durability, and delivers incoming values to every application | `LatticeHost` |
| Application | Owns one domain: its data, how it merges, the decisions the network acts on for it, and whatever else the domain needs | One per domain, such as `DLFSApplication` or `P2PApplication` |
| Node | Does the network work for its propagator groups and listeners: the node's identity, peer name lookup, dialling, admission, pulls and retries | `LatticeNode` |
| Propagator group | Publishes one view of the host, chosen by its filter, to its own peers within its own limits | `LatticePropagator` |
| Listener | Accepts connections on one port and assigns each to a propagator group | `LatticeListener` |

The main class is the only part written for one deployment. A new service starts
from a copy of an existing one and changes what it assembles; the other parts are
reused as they are. The main class makes the service's choices:

- **Applications.** Several applications share one host root, with or without
  shared regions, as [composition and sharing](#composition-and-sharing) describes.
- **Propagator groups.** Each publishes what its filter keeps, so a propagator
  group for some regions is one whose filter keeps only those. Filters apply to
  publication only: what a propagator group receives is delivered to every
  application, which accepts what it understands. Applications offer projections
  of their own regions to build filters from.
- **Listeners.** Each listener assigns its connections to the propagator groups it
  serves, so a propagator group reached separately, such as a replication port for
  trusted peers, gets a listener of its own.
- **Network decisions.** Which applications decide the network of each propagator
  group, as [network decisions and mechanics](#network-decisions-and-mechanics)
  describes. A propagator group that no application decides for connects only to
  the peers the main class names.

A service's own front ends and APIs, such as DLFS's WebDAV server, are outside
this anatomy; how they are built and owned is the implementer's choice, often the
main class or the application.

The store opens first and closes last. The host and its applications open before
networking and stay usable after it closes. The node, its propagator groups and
listeners run from launch to shutdown, in the order
[shutdown](../../convex-peer/docs/SHUTDOWN.md) gives. A service that runs within
one block opens the store, host and node in one `try`-with-resources header, which
closes them in reverse, and saves as the block's last step; that document shows the
block.

The smallest networked service runs one application on a host, and a `LatticeNode`
with one propagator group that publishes the whole host and keeps the peers the
configuration names; when configured to, it serves every inbound connection on the
node's own listener. `convex.dlfs.Main` has this shape, with a WebDAV front end.
Everything else is added by the main class: propagator groups with their own filters
and limits, listeners with their own selectors, and the applications that decide
each propagator group's network.

### Network decisions and mechanics

The line between an application and the node is between deciding and doing. An
application makes the decisions its domain calls for: which nodes to connect to,
which to join through, what to pull from a new peer, which keys and addresses to
refuse, which key a delivered value vouches for as its sender's, and how its
messages are checked. The node does the work: sockets, dialling, retries and
backoff, challenges, pulls, route upgrades and timers. Because replication's
network work stays in the node, an application's data and merging work with no
network and after networking closes. An application can still hold other things
its domain needs, such as workers, caches or a front end.

The node connects the two by asking questions of the applications that decide a
propagator group's network, and reporting events to them:

| The node | The application |
|---|---|
| Asks which peers the propagator group should know of | Answers with keys and addresses |
| Asks which peers to join through when it has no route | Answers with its seeds |
| Asks what to pull from a newly admitted peer | Answers with paths: its [interests](#intended-lifecycle-interests-and-observation) |
| Asks whether a key or address is refused | Answers from its blocklist |
| Asks which key, if any, an inbound value vouches for as its sender's | Answers with the key, which the node then challenges the sender to prove |
| Asks how a peer name resolves | Answers with the addresses it knows |
| Reports that it is listening at an address | Publishes what it advertises there |
| Reports that a key was proved, or a dial failed, at an address | Updates what it remembers of contacts |
| Reports that a route opened or closed | Adjusts what it keeps about that peer |
| Delivers a message of the application's type, and sends one to a key when asked | Handles or relays it |

When an answer changes, as when an application blocks a node, the node asks again
and acts on the new answer.

These questions and reports are intended and not implemented. They are
implementation design within the rules of
[CAD036](https://docs.convex.world/docs/cad/lattice_node): applications may turn
discovery into desired peers for a propagator group, and only a live proof of
possession of a key an application admits upgrades an inbound connection to an
authenticated route. Today a class in the application's package connects its
decisions to the node by installing the node's lower-level handlers: the connection
manager's admission and contact handlers and discovered peers, the propagator
group's inbound value listener and message handler, and the node's peer resolver.

### P2P as an example

The P2P package's service, which `convex p2p start` runs, has these parts:

- **Main class:** `P2PNode.main` reads a JSON5 configuration of node settings,
  `seeds`, `rooms`, `store` and `keypair`, and runs a `P2PService` from it. The service
  launches the node, joins its public rooms and joins the network through the seeds; when
  closed or at shutdown it syncs the application and checkpoints the host, then closes the
  node, host and store.
- **Store:** the Etch file the configuration names, or a temporary store.
- **Host and application:** `P2PNode.create` opens the host from the store and
  registers one application, `P2PApplication`. It owns the regions `:p2p` (node
  records), `:id`, `:social` and `:local`, and the bundled application regions of
  `P2PLattice.NODE_ROOT`. It holds P2P's decisions: the validated node records and
  this node's own, the blocklist, seeds, contact records and the public rooms and
  social owners the node wants.
- **Node, propagator group and listener:** `create` builds a `LatticeNode` with
  an optional transport identity and one propagator group that publishes everything
  except `:local`, with `:social` and the public rooms cut down to what the node wants.
  `serveAllInbound()` assigns every connection on the node's own listener to that
  propagator group, except one from a blocked address.
- **Network decisions:** the `P2PNode` instance connects `P2PApplication`'s
  decisions to that propagator group through the node's lower-level handlers. It
  publishes the node's own record once the listener has its port, and offers the
  nodes in validated records as connection candidates. It joins through seeds
  whenever it has no route, pushes its record to each admitted peer and pulls
  `:p2p`, `:id` and the rooms and social owners it wants from it. It challenges an inbound
  connection that delivers a node's own valid record and, once the sender proves
  that node's key, makes it an authenticated route to that node. It keeps contact
  records, applies the blocklist and carries point messages. Joining through seeds, refusing, remembering contacts and pulling from
  new peers are generic network work that `P2PNode` does itself.

`P2PNode` therefore does part of the main class's work (`main` and the assembly in
`create`) as well as connecting P2P's decisions to the node. In the intended design,
`P2PApplication` answers the node's questions and `P2PNode` keeps only the main
class's work. A service with other applications cannot yet use P2P's decisions on a
host it assembled, because `P2PNode` opens its own host and builds its own node.

## Intended lifecycle, interests and observation

The following lifecycle, subscription and asynchronous observation model
remains a proposal. Its API remains open and needs corresponding CAD updates
before becoming normative. [Local watches](#watching-local-changes)
are available independently.

An application should be usable against local state before any peer is
reachable. Constructing a component should not start workers, open connections
or register observers; workers and connections belong to the node, as
[network decisions and mechanics](#network-decisions-and-mechanics) describes. An
explicit running lifetime, which the service starts and ends, would hold the
application's registrations, such as observers and interests; ending it would
release them without closing a shared host or store. This keeps composing
applications independent of starting services.

An interest would request acquisition and continued replication of a subtree
already defined by the application's components. A known path with no value is
valid; an unknown path cannot invent a new schema or merge rule. Several
interests form a union, with overlapping acquisition shared across applications.
An ancestor interest covers descendants for replication while individual views
retain their own observation paths. Closing the last interest can stop network
work, but cannot delete retained data or bypass the store's retention policy.

Interest expresses demand, not permission to read, write or publish. Admission
and disclosure policies still govern what can be obtained. Selection must also
respect indivisible values: observing a field inside a signed record or a
whole-value register requires acquiring and verifying its enclosing value.
Replication cannot truncate the signature or treat that field as an independent
register. If disclosure policy prohibits the enclosing value, the interest
cannot be satisfied through that route.

Observation would be optional and separate from acquisition. An asynchronous
subscription should receive an initial snapshot, including absence, followed by
changes at its path without a gap at registration. Local edits, accepted remote
changes and published drafts all count. Replacing an ancestor matters only if
the observed value changes. Notifications should preserve local installation
order per subscription, isolate slow or failing observers, and allow intermediate
snapshots to coalesce. Closing a subscription alone would leave the underlying
replication interest in place.

An explicit pull would describe a completed exchange over selected interests
and available routes, not global synchronisation. Unavailable routes and partial
failure must be distinguishable from success; successful earlier merges need
not be rolled back. Receiving state would still not authorise publication of
private drafts.

Other open questions include stronger types for owner-bound storage and the
final component/application vocabulary. The [design history](LATTICE_DESIGN_LOG.md)
records these choices and their evolution; they should not be mistaken for
additional APIs already available to implementers.

## Examples

These executable assemblies and tests exercise the design boundaries.

| Scenario | Source |
|---|---|
| Rewind a mission and fork its DLFS flight log | [TimeMachineExample](../src/test/java/convex/lattice/app/TimeMachineExample.java) and [TimeMachineTest](../src/test/java/convex/lattice/app/TimeMachineTest.java) |
| Signed user records, local edits and private drafts | [FavouritesExample](../src/test/java/convex/lattice/app/FavouritesExample.java) |
| Atomic edits versus mergeable drafts | [FavouritesTransactionTest](../src/test/java/convex/lattice/app/FavouritesTransactionTest.java) and [TaskBoardApplicationTest](../src/test/java/convex/lattice/app/TaskBoardApplicationTest.java) |
| Shared regions and independent publication | [SharedRegionsTest](../src/test/java/convex/lattice/app/SharedRegionsTest.java) |
| An application in its `:app` region, making its parts when needed, with transactions over them | [ShopExample](../src/test/java/convex/lattice/app/ShopExample.java) and [ShopApplicationTest](../src/test/java/convex/lattice/app/ShopApplicationTest.java) |
| A file and application state committed in one transaction across `:fs` and `:app` | [FileCountTest](../../convex-integration/src/test/java/convex/lattice/FileCountTest.java) |
| DID ownership and several authorised keys | [OwnedScoresApplicationTest](../src/test/java/convex/lattice/app/OwnedScoresApplicationTest.java) |
| Saving, reopening, batched durability and private host storage | [FavouritesLifecycleTest](../src/test/java/convex/lattice/app/FavouritesLifecycleTest.java) |
| Replication and staged receipt | [ReadingListApplicationTest](../../convex-peer/src/test/java/convex/node/app/ReadingListApplicationTest.java) |
| Atomic mail deposits and receipts | [MailTest](../src/test/java/convex/lattice/mail/MailTest.java) and [MailDeliveryTest](../../convex-peer/src/test/java/convex/node/app/MailDeliveryTest.java) |
| DLFS custom paths, DID owners and failed durable requests | [DLFSLifecycleExampleTest](../../convex-dlfs/src/test/java/convex/dlfs/test/DLFSLifecycleExampleTest.java) |
| Several domain applications on one host | [SharedApplicationsExample](../../convex-integration/src/test/java/convex/lattice/SharedApplicationsExample.java) |

## References

- [Component Javadocs](../src/main/java/convex/lattice/ALatticeComponent.java),
  [application Javadocs](../src/main/java/convex/lattice/ALatticeApplication.java)
  and [host Javadocs](../src/main/java/convex/lattice/LatticeHost.java).
- [Cursor design](LATTICE_CURSOR_DESIGN.md) and
  [design history](LATTICE_DESIGN_LOG.md).
- [CAD024: merge semantics](https://docs.convex.world/docs/cad/data_lattice),
  [CAD035: cursors](https://docs.convex.world/docs/cad/cursors),
  [CAD038: authorisation](https://docs.convex.world/docs/cad/lattice_auth) and
  [CAD036: replication](https://docs.convex.world/docs/cad/lattice_node).
