# Lattice Cursor Design

A cursor gives atomic access to one immutable CVM value. A component chooses
where to edit, how to construct missing storage and how to reconcile its edits.
This guide describes the Java implementation of [CAD035](https://docs.convex.world/docs/cad/cursors).

For the distinction between local reconciliation, lattice merge and consensus,
see [Lattice application design](LATTICE_APPLICATIONS.md#atomicity-invariants-and-ordering).

## Class hierarchy

```text
ACursor<V>                                get / atomic update / persist / path
├── AView<V>                              read-only view, including caches
└── AForkableCursor<V>                    typed paths, fork(), reconcile(merge)
    ├── Root<V>                           atomic value holder and outermost boundary
    ├── ForkedCursor<V>                   working copy with a destination
    ├── ReadOnlyCursor<V>                 live or fixed read-only storage
    │   └── ImmutableCursor<V>            one captured location
    ├── BoundaryCursor<V>                 forwards writes and stops claims
    └── ATransformCursor<V,S>             atomic view over source S
        ├── PathCursor<V>                 navigation through existing containers
        ├── ProjectionCursor<S,V>         supplied read and rebuild functions
        ├── PersistingCursor<V>           persists changed writes
        ├── StampedCursor<V>              explicit clock and stamp function
        ├── SignedCursor<V>               explicit signing function
        └── ALazyCursor<V>                construction on the first changed write
            ├── LazyCursor<V>             one key with an optional default
            └── DefaultCursor<V>          a default for an absent or nil source
```

`Transactions` runs optimistic and exclusive operations over forkable cursors.
Views pass a claim request to their source until it reaches a boundary or
root. Components provide signing, stamping and other policies as functions.
Callers supply a `Persister` to [persist](#persistence) a value.

## Atomic operations and paths

`get`, `set`, `getAndSet`, `compareAndSet`, `getAndUpdate`, `updateAndGet`,
`getAndAccumulate` and `accumulateAndGet` operate on one immutable value.
Update callbacks may retry and must be side-effect free. They receive the
current value through the cursor's view, including any explicit default.

`get()` returns the cursor's declared value type. Both nested `get(keys...)`
overloads return `ACell`: a child need not have its parent's type. Callers cast or
validate the result explicitly when they require a narrower type.

`get()` and both nested `get(keys...)` overloads are required reads. They throw
`MissingValueException` for an absent entry or a path below nil. A root holding
nil and an entry storing nil are present: reading either returns null.
`getOrDefault(fallback)` handles expected absence without throwing;
`getOrDefault(fallback, keys...)` does the same for a nested path without creating
a cursor. A stored nil does not select the fallback. `exists()` tests presence,
including nil. Each operation reads one snapshot; separate calls need not observe
the same snapshot. Traversal through a scalar, an incompatible Index or sequence
key, or an out-of-range position all mean the addressed value is absent. Required
reads throw `MissingValueException`; optional reads return their fallback, and
presence checks return false.

`path(keys...)` creates a view without reading or changing state. Each update
attempt checks the path as it reads the current value, before invoking the
callback. A failed comparison or an unchanged result rebuilds no ancestors.
A changed write uses `PathCursor.assocExisting` to rebuild the path atomically.
A plain path write through a signed envelope throws `IllegalArgumentException`.

Generic paths can read fields of a CVM record such as `AccountStatus`. Writing
through the record throws `ReadOnlyCursorException`, including for a lazy field
or a resolved JSON path. A getter can compute a fresh object on each read, and
ordinary association can turn the record into a map. You can replace the whole
record or supply a typed projection whose writer preserves the record type.

```java
Root<AccountStatus> account = Root.create(initial);
var balance = ProjectionCursor.create(account,
    a -> CVMLong.create(a.getBalance()),
    (a, value) -> a.withBalance(value.longValue()));
```

**A required read and a write have different preconditions.** A path can
read a record field that it cannot write. A missing or unsupported path
throws `PathWriteException` on every write, including an unchanged write
or a CAS that would not match. The exception identifies the failing key and
depth. A signed, stamped or default view over a path still writes through it.

Create entries by writing their container with `assoc`, `assocIn` or an update
function. Where absence means empty, a component can supply
[construction](#component-supplied-construction) through `AMapComponent.entry`
or `LazyCursor`. Use a plain path when deletion must prevent later writes.
A location that cannot be constructed refuses every write. A value-specific
check, such as obtaining an authorised signature, runs only on a changed write.

Transformations propagate source absence without applying their read function.
A projection over present storage returns the value its supplied function defines,
including nil; it cannot infer entry presence from that function. Time caches retain
presence together with the cached value. A plain cursor has no default: a required
read of a missing location fails. A `DefaultCursor` substitutes its default for both
a missing and a nil source, unlike `getOrDefault`, which substitutes only for
absence; its reads and unchanged writes still create no state.

When migrating callers, retain required reads where absence is a defect. Use
`getOrDefault(null)` only where missing state is expected, or `exists()` when only
presence matters. CVM collection lookups and `RT.getIn` retain their existing rules.

Multi-key paths use one `PathCursor`. External key conversion remains a lattice or
component concern; cursors accept canonical CVM keys.

`readOnly()` preserves reads and refuses writes, including persistence
and unchanged writes, with `ReadOnlyCursorException`. Derived paths and
views write through it. A fork has writable working storage, but publishing
back through the read-only view fails. The read-only view itself refuses
reconciliation. Ordinary paths and transforms over it only read on sync.
`AView` also refuses writes and has no fork operation.

### Fixed snapshots

`cursor.isReadOnly()` reports a write restriction through paths, transformed
views and transaction boundaries. A fork can be writable even when its
destination refuses publication.

`cursor.readOnly()` follows its source. `cursor.snapshot()` takes a single
read and returns an `ImmutableCursor` holding that version. A missing location
stays absent, and a stored nil stays present. The cursor retains no source,
parent path or publication destination. Capturing a fixed cursor returns it
unchanged. Use `Cursors.immutable(value)` for a value already in hand and
`Cursors.absent()` for a known missing location. A
`ReadOnlyCursor.computed(supplier)` evaluates on each read. It can defer
an expensive export of an immutable view. Its own `snapshot()` evaluates
the supplier once and holds the resulting cell.

```java
var live = root.readOnly();
var frozen = root.snapshot();
root.set(next);
// live reads next. frozen still reads the earlier value.
```

For several disjoint paths in one value, `root.paths(a, b).snapshot()`
captures the selected map from one read of the common root. Separate calls
to `snapshot()` can observe different versions. Capturing a value neither
publishes it nor guarantees retention. Keep the store available while
accessing store-backed cells.

## Values and the cells that hold them

Two equal CVM values can occupy different Java objects. For example, persistence
can replace an in-memory tree with an equal tree whose children are held softly.

Roots, forks and paths into their storage follow the reference semantics of
Java's `AtomicReference`. Both `set` and `getAndSet` install the supplied object,
even an equal copy. This applies to intermediate writes on a transaction draft.

`compareAndSet` tests the **reference at that location** with `==`. It installs
the supplied object on success. A sibling edit can change the root while
leaving the child reference intact. A path CAS can still succeed in that case.
Persistence can change the child reference without changing its value, causing
CAS to fail. Read again and rebuild the edit against that snapshot before retrying.

`getAndUpdate` and `getAndSet` return the exact object observed on the successful
attempt. Reloading a soft reference in the old tree after publication cannot
change this result or the success reported by `compareAndSet`.

`updateAndGet` and `getAndUpdate` perform that retry for the caller. Returning
the input keeps it. Returning a different reference replaces it, even when equal.
The same rule applies to the accumulation methods. A caller can choose a different
condition inside the update, for example to compare by CVM value and edit the
current tree.

```java
cursor.updateAndGet(current ->
    Utils.equals(current, expected) ? edit(current) : current);
```

A direct replacement can discard sharing with the saved tree. Build edits from
the current input to retain its untouched branches.

A path inherits the comparison rule of its source, including through a
transactional boundary. A resolved JSON path works the same way. Writable
projections can produce fresh objects on every read, so they compare by value.
Authoring and lazy views also compare by value to avoid signing, stamping or
constructing storage for an unchanged result. A one-way transformation is
read-only and refuses CAS along with all other writes.

Components define their own editing policy. For example, `MapComponent.put`
and its lazy `entry(key).set` keep an equal existing value. A raw storage
`path(key).set` at the same entry installs the supplied reference.

Transaction commit and fork publication reconcile by value. Once the result is
chosen, unchanged map and Index branches reuse the destination's cells, even
when the edit came from an independent copy. Replacing one value under an
existing key retains the exact sibling references at every level. If a changed
result already shares those references, the holder keeps the prepared root.
The common base has no representation preference.

These are the Java guarantees for [CAD035 representation precedence](https://docs.convex.world/docs/cad/cursors#representation-precedence).
Precedence follows the operation. The destination is senior during publication,
even if only the fork was persisted. On adoption, the published result is senior
for both the fork's working value and its baseline. On persistence the saved
representation is senior at the saved location. Persisting through an Index
path preserves the exact stored key, even if another key addresses the same slot.

A prepared edit retains the chosen result's exact keys and presence, including
explicit nils. Vectors, sets and records are whole values at this level.

A cursor and its forks must use [compatible store references](https://docs.convex.world/docs/cad/stores#references-and-store-identity).
Transfer a foreign value into the receiving store before incorporating it.
The cursor has no store of its own and does no implicit transfer.

## Persistence

Persisting a value builds new cells and leaves the ones it was given as they are.
On an Etch store the new cells reach their children through soft references, so
stored data can leave memory; the original cells keep strong references to theirs.
The two values are equal, though CAS distinguishes their references. Stored data
is released only once whoever holds the value has switched to the new cells: a holder
left on the original keeps the whole tree in memory, however much of it is stored.

A `Persister` persists any value, not only a cursor's: every store is one, and a
builder such as `BlobOutputStream` takes one to save content as it is written.
`persist(persister)` makes that switch for a cursor, replacing the cells it holds
with the equal ones a `Persister` returns, such as `LatticeHost::persist`, in one
atomic step. The cursor holds no store. An edit landing meanwhile repeats the
persist on the edited value; persisting again only finds the cells already stored.
After three attempts the cursor keeps the value as it stands, so writes that never
pause cannot hold a persist up, and a later persist switches what is then held. A
fork persists its working value, then its reconciled baseline without taking a claim,
replacing the baseline only if no sync has moved it meanwhile.

Views hold no value of their own, so a view persists the value at its own place. It
hands its source the persister narrowed to that place, and the cursor that holds the
value switches to the persisted cells there and keeps the cells it holds everywhere
else. To persist a whole working copy, persist the cursor that holds it. Persistence
preserves the value through each view. A signed view keeps its key and signature
and calls no signer. A stamped view keeps its timestamp. An absent location
stays absent. A projection, whose
write is a supplied function, stores its value and leaves its source as it is. A
read-only view refuses to persist, as it refuses any write.

Data structures support this by holding the cells they are given: an assoc of an
equal value in other cells returns an equal structure holding those cells.

Saving a value switches nobody else. A fork is separate storage, so a host sync that
saves its destination leaves the fork on the cells it already held. A long-lived fork
keeps what is written to it in memory until the application explicitly persists it,
or until it syncs with no edits since its last sync and so adopts the saved value.
The host root switches as part of its own
sync, even when a write
[lands during the save](../../convex-peer/docs/PERSISTENCE.md#ordering).

A `PersistingCursor` persists as part of each changed write instead, so its source
only ever holds stored cells. As the destination of a fork it persists once per
commit, and the fork adopts the stored cells the commit returns, so persisting at
commit also releases that fork's memory. It saves nothing before the commit, and a
fork beneath that fork keeps its own cells until it is persisted or syncs with
nothing edited. It persists within its source's atomic update: a write that retries persists
again, finding the cells already stored, and a failed persist fails the write with
nothing changed. Placed nearest the storage, beneath any signing or stamping view, it
persists the value as stored. On a cursor written directly, every edit pays for the
store write and leaves its intermediate versions in the store, so the usual place
for it is beneath a fork. Like any persist, it stores cells without retaining a root.

## Component-supplied construction

A plain path writes only where its entry exists. Creating a child's place lazily is
the choice of the component that holds it. A component that supports lazily created
children gives each child a way to create its own location within the component's
value: a lazy cursor that creates the location on a changed write, a callback that
makes sure the location exists, or a reference to the parent whose domain operation
creates it. Which is simplest is the implementer's choice. The component keeps that
means internal: its API offers domain operations and child components, not cursors,
and its `resolve`, `entry` and domain operations produce children that already
handle a missing location.

A lazy cursor (`ALazyCursor`) is made with its construction: whoever makes one
supplies how its location is found in the source value and how it is constructed.
The base fixes the rest. While the location does not exist it reads as the cursor's
default value, or as absent where there is no default, even where the source is
absent; a stored nil is present. A changed write constructs the location and
anything missing on the way to it, and a write that leaves the value unchanged
constructs nothing. Where the location cannot be constructed, every write is
refused, whatever the value. Reads never construct. Any component can be built over
one, so binding a child to a lazy cursor makes that child lazy.

`LazyCursor` is the standard implementation: one key of the data structure its
container cursor holds, with a default. It constructs its location in the
container's current value; where the container is absent, the container cursor's
own default supplies it, so a chain of lazy cursors with a default at each level
constructs a whole path in one atomic write. When its default is a data structure,
the cursor checks that both stored and proposed non-nil values have the default's
CVM type. It rejects an incompatible write before changing the container.

The container itself can be any data structure that accepts the key. If a
component needs a particular container type, it must enforce that requirement.
For example, an `AMapComponent` entry refuses a map of the wrong kind. At the
host root the container is always an Index, so a component can use a lazy
cursor at its key or a region supplied by a container (`create` or `view`).

```java
// The record may be absent; its items field is created by the first add
var record = DefaultCursor.create(cursor(), Maps.empty());
var items = new SetComponent<>(LazyCursor.create(record, ITEMS));
```

A component whose value is a map extends `AMapComponent` and binds each child to
`entry(key)`, a lazy cursor with no default whose construction is the component's
own. Its map operations and the entry view are protected, so the component
chooses what to expose; `MapComponent` and `IndexComponent` expose the map
operations for code that wants a generic map. An entry reads as a path does: a
missing key is absent and a stored nil is present. It rejects an incompatible stored
container, and on a changed write inserts its key, creating a correctly typed
container first if there is none. The pure `createContainer()` hook can supply
initial contents or refuse creation. Reads and writes that change nothing leave
missing storage absent. Where the container is missing and the hook refuses, every
write through the entry is refused, whatever the value, so a working copy over it is
refused at sync, changed or not, and keeps its edits.

For custom representations, a component can use
`ProjectionCursor.create(source, read, write)` to expose a child without requiring
existing containers. The cursor only executes the supplied
functions; the component's write function chooses what to construct. A projection
is present wherever its source is, so the child below reads as nil when its key is
missing. A child whose absence matters is a transform that reports it from
`viewValue`, as the collection entries do:

```java
var child = ProjectionCursor.create(source,
    parent -> parent == null ? null : parent.get(KEY_CHILD),
    (parent, value) -> {
        ACell previous = parent == null ? null : parent.get(KEY_CHILD);
        if (Utils.equals(previous, value)) return parent;
        return (parent == null ? PARENT_LATTICE.zero() : parent)
            .assoc(KEY_CHILD, value);
    });
```

Both functions must be pure and preserve unrelated source state. The write
function must reject invalid input before returning a replacement, because
`updateAndGet` can call the read function after installation. Reading the
replacement must return the written value. Writing the current view back must
leave the source unchanged by value. Construction and the child edit commit
in the same atomic source update. Obtaining or reading a view leaves storage
unchanged.

`DefaultCursor.create(cursor, emptyContainer)` supplies a known container for reads
and for update functions, without any merge definition; a plain path below it
still writes only to an entry that exists. `LatticeComponent.assocIn` writes a
value at a path, constructing only an absent base from the lattice's zero.
Unknown missing container types fail; keys never determine container types.
JSON value components construct nothing; a parent needing construction supplies it. No-op writes do not materialise ancestors.
Owner envelopes still require an explicit signing boundary.

Standalone components initialise their roots explicitly:

```java
Root<ASet<ACell>> root = Cursors.root(lattice.zero());
root.updateAndGet(values -> values.include(item));
```

## Forks, transactions and publication

A **commit** installs the reconciled value at the transaction's cursor.
A **fork** has its own working root. Committing there leaves the destination
untouched until the fork publishes. Both operations use the same three-way
reconciliation contract.

When a child edits the same location as its parent, give it
`parentCursor.workingView()`. Edits and transaction claims are shared.
The child can sync its own forks into the working state, while only the
parent cursor can publish the enclosing fork.

### Reconciliation inputs

| Argument | Transaction commit | Fork publication |
|---|---|---|
| `base` | Initial value read by this run | Value adopted at creation or the last successful sync |
| `own` | Completed draft | Current working value |
| `other` | Current value at the transaction cursor | Current value at the fork's destination |

A component supplies a complete three-way reconciliation function. When one
side equals the base, the function takes the other side. When both changed,
even to equal values, the policy decides the result. Publication can skip
the function when either side is the exact base object. Equal copies can
reach the function, including after persistence. Once the function selects
a value, publication reuses the destination's cells at unchanged locations.

`ALattice<V>` implements `convex.lattice.cursor.ThreeWayMerge<V>`. For example,
pass a set lattice directly to `fork.reconcile(union)` or
`Transactions.execute(root, action, union)`. Its default three-way rule takes
a one-sided change by value and calls the binary `merge(own, other)` only
when both sides changed. This assumes accepted local snapshots. Use the
component's delivery API for foreign data and supply a component policy when
reconciliation needs context, signing or additional invariant checks.

For a null base, call through `ThreeWayMerge<V>` or use a typed base. On
`ALattice`, a literal `null` in the first position is ambiguous with the
legacy `merge(LatticeContext, V, V)` overload.

`ALatticeComponent.reconcile(base, own, other)` delegates changes on both
sides to `reconcile(own, other)`, which throws `MergeConflictException` by
default. Override the two-argument method when the two values suffice, or
the three-argument method when the decision needs the base. `LatticeComponent`
uses the supplied lattice with `own` first, which matters for directional ties.
When a region publishes independently, the enclosing application's policy
can preserve the value already at the destination for that region.

### Retries and conflicts

| Event | What happens next |
|---|---|
| Another writer wins the CAS | Discard the proposal. Retry with the same `base` and `own` and a fresh `other`. |
| Optimistic commit raises `MergeConflictException` | Claim the boundary and read again. Reuse the completed run if the input is equal, otherwise run the callback once more. |
| Commit conflicts under a claim | Fail the transaction. |
| Fork publication fails | Keep the working edits and the previous baseline. |

A CAS retry can repeat reconciliation and authoring without rerunning the
transaction callback. An edit to a sibling outside the transaction's path
can cause such a retry. It does not change the transaction's input.

### Entries and regions

For maps with independent entries, `destination.mergeThreeWay(base, own, merge)`
applies the edit to a hash map or Index of the same kind. The callback
receives three complete entries in the order `base`, `own`, `destination`.
It runs only for slots changed on both sides, including identical edits
and two removals. A null entry is absent. An entry with a null value
stores nil. Return a complete entry in the same slot, or null to remove it.

For a registered region, the container handles removal. Two removals leave
the region absent. A removal on one side and an edit on the other conflict.
Only two present entries that both changed need the child component's policy.

An Index matches slots by [effective key bytes](https://docs.convex.world/docs/cad/encoding).
The stored key is part of the entry. Replacing a keyword with a string
that addresses the same slot counts as a change. For example, to keep
the exact destination entry on conflicts, including a deletion, use

```java
destination.mergeThreeWay(base, own, (was, mine, theirs) -> theirs);
```

An empty base gives a union whose callback handles every collision.
Components that assign meaning to removing the whole map handle that
decision before merging entries. A policy that needs to check an
invariant across keys can validate the combined result or reconcile the
whole value.

### Transaction drafts

`Transactions` requires an initial value. A missing location raises
`MissingValueException` before the callback, even if an ordinary write could
create it. A lazy view with a default starts from that default. Stored nil
is present.

Each run uses a fresh, thread-safe `Root`. Finish all work on the draft before
returning. Nested transactions on that draft commit into it. Later edits to a
retained draft stay private. `transact` returns the callback result of the run
that committed. Reconciliation and authoring can change the installed value
without changing that result. `execute` returns nothing.

Without a supplied policy, a plain cursor accepts the draft if the destination
value is unchanged and keeps the destination if the draft is unchanged.
Otherwise the edits conflict. The engine records no read set. A component
that combines concurrent edits must preserve its own
[invariants](LATTICE_APPLICATIONS.md#transactions-across-regions-and-working-copies).

An exclusive transaction claims the boundary before its initial read and
never retries the callback. A live read-only view holding a value allows the
callback to run, then refuses even an unchanged commit. An immutable cursor
has no boundary to claim and refuses exclusive execution up front. Validation or
reconciliation can also fail. Failure leaves the draft unpublished and
cannot undo effects outside it.

### Absence during publication

An entry can disappear between the initial read and a publication attempt.
The enclosing container checks presence on each attempt. When a lazy entry
without a default disappears, publishing a changed draft or fork throws
`MissingValueException` before invoking the value policy. An unchanged draft
leaves the deletion in place if the entry permits creation. A plain path or a
view that cannot create its location refuses even an unchanged write.

A fork can start at a missing location with nil in working storage. A changed
sync can create the entry if its destination permits it. If another writer
also creates the entry, the policy receives the two present values with a
null base. A fork that started at stored nil has an existing entry to edit.

### Forks and component bindings

`fork()` creates a `ForkedCursor` with the same value type as its destination.
For a writable detached copy of a present value use `Cursors.root(cursor.get())`.
For a fixed version use [`cursor.snapshot()`](#fixed-snapshots). Each call to
`reconcile(merge)` supplies the fork's policy. Ordinary roots, paths and
transforms just read their value on reconciliation, even over a fork.

Sync holds the fork's working root under a claim for the duration of the
attempt. After the destination accepts the publication, the fork adopts the
result as its working value and baseline. Reads remain available throughout.
Reconciliation and destination writes must never mutate or sync the
publishing fork or wait for another operation on it.

A component binds the supplied `storage` directly. Its `cursor()` can add an
editing view. A fork rebinds the component to new working storage. A typed
transaction uses `TransactionalComponent.rebind` to build a component on each
draft. Rebuild children and editing views there. Share only dependencies
safe to reuse and copy mutable state as needed. Only the cursor value commits.

`sync()` first calls `syncChildren()` for managed children, then reconciles
bound storage. A transaction gathers its draft's managed children before
commit. Wrappers bound to the same fork share publication. The bound value
can be nil even when the editing view has a default. Publishing to a host's
cursor stops there. The host controls retention and replication separately.

**View placement determines when authoring happens.** A signing or stamping
view within bound storage runs on each changed publication attempt.
For example, `SignedCursor.create(slot, signer).fork()` keeps an unsigned
draft and signs when publishing. A view built over the working cursor
authors each changed edit instead. For timestamp-ordered merges, stamp
edits in the working copy so reconciliation sees the new timestamp.

### Claims and lock order

A **claim** reserves the nearest `BoundaryCursor`, or the root if there is
none, for one thread. A view forwards claim requests to its source. A
boundary stops the request but forwards writes. Separate region boundaries
can therefore be claimed concurrently. A claim on the enclosing root still
blocks changes through those regions.

Reads and persistence continue during a claim. Other threads' writes through
a claimed boundary wait for release. A claimed root still permits replacement
of a value by an equal representation. A whole-container write can bypass a
region's claim, and the claiming thread can write outside its draft. The
commit reconciles any resulting change or fails.

`TransactionalComponent.exclusive()` exposes a read-only view and runs
transactions against the original storage. Transactions and fork syncs take
claims internally. If an exclusive callback must also write through another
boundary, acquire the necessary claims through nested exclusive operations
in this order to avoid deadlock.

1. Claim the fork whose edits you intend to publish.
2. Claim the regions that contain its destination, innermost first.
3. Claim the enclosing container. Use a common parent for siblings.

A thread may reacquire its own claim. Never wait for another thread that
needs a claim you hold.

For example, in the container callback, edit its draft, transact on the
staged copy itself and sync that copy last. Sync publishes the copy's
working value immediately. It cannot include an unfinished draft. The
container reconciles the publication with its own draft at commit. If the
callback fails, the sync still stands. See [local ordering](LATTICE_APPLICATIONS.md#when-a-decision-needs-local-ordering).

## Signing and stamping composition

Components can opt into authoring every changed write through a view over their
storage. A component that maintains a timestamp edits through a `StampedCursor`,
which stamps each changed write; `ATimestampedComponent.stamp` sets a keyword record's
`:timestamp`. Incoming values are merged through the storage beneath that view,
so they keep their own timestamps. Stamping does not decide how values merge.

`ATimestampedComponent` is the base class for the commonest combination: a component whose
whole value is one record, stamped on edit and merged whole by last write wins.
Its `cursor()` is the stamped view, its merge keeps the newer record, and
`ATimestampedComponent.lattice()` gives enclosing signed or staged boundaries the same
ordering without re-stamping.

The cursor mechanisms compose directly:

```java
var rule = owners.signingFor(owner);
var unsigned = SignedCursor.create(slot, value -> rule.sign(value, signer));
var edits = StampedCursor.create(storage, getTimestamp, ATimestampedComponent::stamp);
```

`ATransformCursor` supplies the atomic operations for paths, projections and authored views.
It reads a view value, rebuilds the source on a changed write, and preserves the
source on a no-op. Returned values reflect the source's write policy, including
stamping. Read functions must accept the values that policy can produce.

A transform behaves as any cursor does for its consumers. It is absent where it
finds no value, including wherever its source is absent; a view that should hold a
value when nothing is stored is a lazy cursor with a default. A transform creates no
place by default: a navigating view refuses a missing entry or container with
`PathWriteException`. A transform whose definition knows how to build its storage
builds it in its write: a default from its default, an authoring view its envelope
or record, a component's projection what its write function supplies. Each still
writes through its source, so it lands only where the source's place exists or
is created by the source.

`ProjectionCursor` rebuilds from the current source on retries, preserving siblings.
Signed and stamped views also rebuild on each attempt. A signed view calls its
author again. A component can reuse the last signature if the payload matches
and the owner still authorises the key. `StampedCursor` reads its clock again,
so a write that loses a race is stamped no earlier than the write it lost to.
Writes through descendant views pass through the same authoring boundary atomically.

`SignedCursor` unwraps `SignedData` on reads and uses the bound function on writes.
A null signing result fails the write. The component binds the owner lattice's rule
so local authoring uses the same authorisation as incoming verification.

`StampedCursor` preserves the value type and injects the supplied timestamp. It
cannot distinguish local edits from incoming state: the component retains the
underlying cursor when incoming merges must preserve their original timestamps.
Neither wrapper merges values or controls publication timing. Use `SignedComponent`
for unsigned working state that is signed only when published, and
`ALocalComponent` for a service's stamped record in `:local`.

## Code and specifications

- `convex.lattice.cursor`: atomic storage, paths, function-based views, drafts and wrappers.
- `convex.lattice.ALatticeComponent`, `ALatticeApplication`, `LatticeHost`: structure,
  merge policy and publication lifecycle.
- `convex.lattice.LatticeContext`: optional policy for lattice adapters; domain
  components bind their own signing and clock functions.
- [CAD035 Lattice Cursors](https://docs.convex.world/docs/cad/cursors): the cursor rules this implements.
- [CAD024 Data Lattice](https://docs.convex.world/docs/cad/data_lattice): lattice specification.
- [CAD038 Lattice Authorisation](https://docs.convex.world/docs/cad/lattice_auth): authorisation.
