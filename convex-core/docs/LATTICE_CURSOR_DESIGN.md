# Lattice Cursor Design

Cursors provide atomic access to immutable CVM values. Components own lattice
structure, merge policy, signing policy and publication. Cursors carry no lattice,
shape, context or store, and do not construct missing containers.

This document describes the current implementation of CAD035's cursor mechanisms.
See [LATTICE_APPLICATIONS.md](LATTICE_APPLICATIONS.md) for application assembly,
component-owned working state and batched signing.

## Class hierarchy

```text
ACursor<V>                                get / atomic update / persist / path
└── AForkableCursor<V>                    typed paths; fork(); reconcile(merge)
    ├── Root<V>                           atomic value holder; the outermost boundary
    ├── ForkedCursor<V>                   working copy; reconciles with a plug-in three-way merge
    ├── ReadOnlyCursor<V>                 refuses every write; reads, paths and forks pass through
    ├── BoundaryCursor<V>                 writes pass through; claims stop here
    └── ATransformCursor<V,S>             shared atomic mutable-view operations
        ├── PathCursor<V>                 navigation through existing containers
        ├── ProjectionCursor<S,V>         caller-supplied read/rebuild functions
        ├── StampedCursor<V>              explicit clock and stamp function
        ├── SignedCursor<V>               explicit signing function
        └── ALazyCursor<V>                location constructed by its first changed write
            ├── LazyCursor<V>             one key of its container, with a default
            └── DefaultCursor<V>          its source's whole value, with a default
AView<T>                                  read-only cursor views
Transactions                              optimistic and exclusive subtree transactions
```

There are no `Merge`, `Ownership`, `Signing`, `Stamping` or `Shape` interfaces.
Lattice classes retain their domain methods directly. Specialised cursors accept
ordinary Java functions supplied by their owning components.

The base contract stays minimal: get, atomic update and path at one location.
Subclasses and compositions add behaviour; the base gains no capability hooks that
every subclass and view would have to forward. A service owned by a transactional
boundary gets at most one hook, resolved through existing source links: `claim()`,
for transactions and fork publication, is the only one. Storage, durability and
publication attach at the host, and a module that saves content mid-write, such as
DLFS writing blob checkpoints, takes a `Persister` as an explicit parameter. `persist` is not a
hook: it is one method with a store-agnostic `Persister`, which views inherit and
only the cursors that hold a value, `Root` and `ForkedCursor`, override.

## Atomic operations and paths

`get`, `set`, `getAndSet`, `compareAndSet`, `getAndUpdate`, `updateAndGet`,
`getAndAccumulate` and `accumulateAndGet` operate on one immutable value. Update
callbacks may retry and must be side-effect free. They receive the actual current
value, including `null`; no empty value is substituted.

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

A write lands only where the cursor's place exists. For a path that is where its
`exists()` is true: a path whose entry or any container above it is missing throws
`PathWriteException`, and so does a write to a container that cannot hold its key,
such as a vector given a key that is not an index within it. The exception carries
the keys from the one that does not fit, and its depth. A read-only view throws
`ReadOnlyCursorException`. Both refuse every write, whatever the values: a write
that would change nothing and a compare-and-set that would not match are refused
like any other. A transaction is refused as well: at its first read where its
place does not exist, and at commit on a read-only view. The refusal of a write is
decided on the value the write would land on and leaves it untouched, so a fork
whose place has been deleted is refused at sync and keeps its edits. Views over a
path, such as a default, a signed view or a stamp, write through it and are
refused with it.

A cursor creates a place only through construction supplied by whoever made it, as
a lazy cursor, below. Otherwise an entry is created by writing the container that
holds it: `assoc` and `assocIn` on the container's cursor, or an update function
there. This is the standard, and what applications should do by default. A
component may instead bind a child within its own value to a lazy cursor whose
construction it supplies, which creates the entry, and its containers, atomically
with a changed write: `AMapComponent.entry` and `LazyCursor` are the ones Convex
supplies. It suits places
whose absence means empty, such as regions, owner slots and fields. A record whose
existence matters is bound by a plain path instead, so a write after the record is
deleted is refused rather than writing it back. Such a view creates nothing on a read
or a write that changes nothing, and where the component cannot create its place it
refuses every write, whatever the value, as a path does. A value the cursor will
not accept, such as one no signer is authorised for, is refused only when it would
be written.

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

`readOnly()` returns a read-only view of a forkable cursor, which a component can
bind like any other storage. Reads pass through under the same contract. Every
write, even one that changes nothing, throws `ReadOnlyCursorException` before the
source is touched. Paths, defaults and transformed views over it write through it,
so they are refused too, and a component built over it is read-only throughout. A
fork of the view is ordinary writable storage, but its sync publishes through the
view and is refused. Syncing the view itself is refused as well: it can publish
nothing, so a component bound to it fails instead of appearing to publish its
source. Paths and views over it keep the ordinary sync, which only reads. A
transaction is a write, so one that changes nothing is refused as well. `AView` subclasses refuse writes with the same exception, an
`UnsupportedOperationException`.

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

A transaction commits into the cursor on which it was started. A live path
installs the change in its enclosing storage; a fork installs it in its own
working root. Sync is the separate reconciliation of that fork with its
publication destination. Neither step implies publication beyond its destination.

`fork()` creates an isolated working copy, a `ForkedCursor`, retaining its
destination and reconciliation baseline. Each `reconcile(merge)` supplies the policy
for that publication as a `ThreeWayMerge`, which receives the value both sides last
agreed on, the working value and the destination's value.

A fork of a missing entry starts with nil in working storage. Its first
changed sync can create the entry if the destination permits creation.
If another writer creates the entry first, the policy receives both values
and a null base. A fork of an existing entry, including one storing nil,
cannot publish an edit after that entry is removed. The fork keeps its edits.

A component supplies a complete three-way reconciliation function. When one
side equals the base, the function takes the other side. When both changed,
even to equal values, the policy decides the result. Publication can skip
the function when either side is the exact base object. Equal copies can
reach the function, including after persistence. Once the function selects
a value, publication reuses the destination's cells at unchanged locations.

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
invariant across keys can reconcile the whole value instead.

If another writer wins the CAS, publication discards the proposal and retries
with the latest destination as `other`. The common ancestor (`base`) and the
prepared edit (`own`) stay fixed for that fork sync or transaction run.
A CAS retry does not rerun the transaction callback. If the policy reports
a conflict, the transaction can make a fresh run under its claim.
A fork advances its stored baseline only after publication succeeds.

The fork retains no merge callback. On ordinary roots, paths and transformed
views, reconciliation reads the current value without invoking the function
or publishing any enclosing fork. A read-only view refuses reconciliation.

The destination has the same value type as the fork. Signing and stamping compose
through cursor views, and where an authoring view sits relative to the fork decides
when it applies. A fork of an authoring view keeps unauthored working state and
authors once, on publication: `SignedCursor.create(slot, signer).fork()` signs at
sync, and a fork of a `StampedCursor` stamps at sync. An authoring view built over a
fork instead authors each local edit. The component chooses this order through what
it binds: `fork()` forks bound storage and rebinding rebuilds the views above it, so
an authoring view within bound storage applies on publication, and one the component
builds over its storage applies to each edit. Transaction drafts follow the same rule.

A fork that takes part in timestamp-ordered merges sits outside its stamp. Inside
it, the fork's working value keeps the timestamp it was forked from, so incoming
merges and reconciliation at sync select older records over its edits.

Each fork uses an independent `Root`. Sync holds the claim on all of it while the
destination's atomic update reconciles and commits by CAS.
Fork reads never wait: a read during sync sees the working value from before it,
and a read after sync returns sees the published value. A successful commit installs the reconciled working
value and advances the baseline without further user code or merging. Failed
reconciliation or preparation commits nothing; competing destination writes remain
independent. Destination write functions and the merge must not write or sync the same fork,
or wait for operations on it. This is a callback contract, without thread ownership
or re-entrancy guards.

A component with an independent publication boundary owns such a fork and supplies
its own reconciliation rule. `ALatticeComponent.reconcile(base, own, other)` is
that component's three-way merge. The default handles one-sided changes and
reports a conflict if both sides changed. Override `reconcile(own, other)` to
resolve only the two-sided case, or override `reconcile(base, own, other)`
to use the common base throughout. No `ALattice` is required.
`LatticeComponent` adapts a lattice for components that choose to use one.
An application overrides the three-way method
to take regions that its own components publish from the destination; each such
component publishes through its own fork of the host.
A lattice join takes `own` first, since tie rules such as `LWWLattice`'s prefer that
side. Changes in different places combine only where the
component's value is independent place by place, as a CRDT's is or a container's
top-level regions are; anywhere else, a change on both sides is a conflict.
For a detached snapshot use `Root.create(cursor.get())`; atomic multi-step edits use
`Transactions`.

`LatticeHost.cursor()` is ordinary storage. Call the owning component's `sync()` to
publish; it updates only its destination and never publishes that cursor further.
The component which supplied the destination owns the next publication step, and
the host's own `sync()` persists and replicates. Lightweight components have no
independent publication work. No cursor starts a worker or timer.

Component constructors bind their supplied working cursor directly. `rebind(cursor)`
makes the same component over new storage, without creating another fork: a
component's `fork()` rebinds to a fork of its bound storage, and a transaction
rebinds to each attempt's draft. Only the cursor's value commits or publishes. The
component decides what happens to everything else it holds: a reference for what is
only read or safe to reuse, its own copy for what it changes, and child components
made on the new cursor when they are needed. Region containers keep their factories
and make children on demand, so a rebound container's children are on its own
cursor. Concrete subclasses can refine the return type without adding self-type
parameters to the component hierarchy.

The base component retains one bound `storage` cursor. Its overridable `cursor()`
exposes the editing view, which may stamp local changes. Sync always uses bound
storage, so an editing-view override cannot hide the publication boundary. Wrappers
bound to the same fork share publication; a path or transformed view over that fork
has no publication of its own. Sync returns the bound value, which may be nil even
when the editing view supplies a default. Reads and ordinary view sync never author
state. A component that manages children in forks of their own syncs them first,
through `syncChildren()`; applications may also add preparation.

`Transactions` runs a synchronous callback against a private draft. Execution
produces a transaction value and a return value. Commit applies any required
reconciliation and authoring, then atomically installs the resulting state.
`transact` returns the callback result from the execution whose transaction value
was used for the successful commit; `execute` returns nothing. The additional
transformations do not recompute the return value. Component merge policy
determines which changes survive reconciliation. The transaction value need not
be separately visible in storage before these transformations.

A transaction starts with a required read of its cursor, so a place that does not
exist throws `MissingValueException` before the callback runs, also through an
entry view that an ordinary write would create. An ordinary write creates the
place first. A lazy cursor with a default reads as it wherever its location is
missing, so a transaction through one starts from the default and its commit is a
write like any other.

If the entry disappears during the transaction, a changed draft cannot restore
it. An entry view without a default throws `MissingValueException` before
calling the value policy. A stored nil is still a value. An unchanged draft
leaves the deletion in place if the entry view permits creation. A plain path
or a view that cannot create its place refuses even an unchanged draft.

Optimistic execution is the fast path for transactions that do not collide. Commit
is a three-way merge on the transaction's own value: the value the run started
from, the run's value and the value as held. A change elsewhere under the root never
reruns the callback, and its finished result is applied to the new root. A
component's transaction commits by the component's own merge, so a concurrent change
the component can reconcile, such as one to a different region, commits with the
run. Transactions record no reads: what the merge accepts is valid by the
component's rules. By default a component's merge treats a change on both sides as
a conflict. A transaction on a plain cursor, given no merge, commits strictly: only
if its own value is unchanged, which it is if it was only persisted during the run,
and a run that changed nothing commits whatever changed meanwhile, as of the value
it read. On a conflict, the transaction takes the claim of its nearest boundary
and finishes under it. Claims on the same boundary run one at a time, and an
optimistic callback runs at most twice.

An exclusive transaction takes the claim, reads the initial value, runs the
callback on a private draft and attempts to commit before releasing the claim.
It never retries the callback. If the initial read fails, the callback never
runs. A read-only cursor with a readable value lets the callback run, then
refuses the commit even if the draft is unchanged. Validation or reconciliation
can also fail at commit. A failed commit leaves the draft unpublished and
cannot undo effects outside the draft.

A claim reserves a transactional boundary for one thread: the nearest
`BoundaryCursor` beneath the claiming cursor, or else the root, which is the
outermost boundary. While it is held, a write through the boundary from another
thread that would change its value waits, then recalculates; reads, persisting and
writes that leave the value equal carry on. A `BoundaryCursor` passes reads and
writes straight through and stops claims, so exclusive transactions under separate
boundaries, such as the regions of one container, run at the same time, while a
claim on an enclosing boundary or the root stops writes through it too. A write that
reaches a claimed boundary's storage without passing through it, such as a
whole-container commit over one of its regions, or a write the claiming thread makes
outside its draft, is merged into the claimed commit as a fork's sync is; the commit
fails where that merge refuses it, or where there is no merge. An unclaimed root can swap a matching reference in one atomic operation.

Transactions and forks take the claims they need; application code takes none
directly. A callback that writes through another fork or boundary while holding a
claim must already hold that one's claim, in the order the `ExclusiveComponent`
Javadoc gives, or it can deadlock. The application side is in
[transactions across regions and working copies](LATTICE_APPLICATIONS.md#transactions-across-regions-and-working-copies).

Typed domain
transactions use `rebind` to retain component policy; a component opts in by
declaring `TransactionalComponent` and refining `rebind` to return its own type.
`TransactionalComponent.exclusive()` gives an `ExclusiveComponent`, built from bound
storage as a fork is: a read-only view of it, whose transactions rebind the domain
component to a draft and commit to that storage under its nearest boundary's claim.
The transaction targets bound `storage()`, while the rebound view rebuilds the
component's editing views over the draft. An authoring view within bound storage
applies at each commit attempt: a signing view signs the committed value, and a stamp
there gives it the commit's time. A stamp the component builds over its storage applies
within the draft instead, with the time of the edit, and commit does not apply it
again. Unsigned staged components defer signing to publication.
Each attempt uses a fresh `Root` for its draft, supporting
concurrent edits and nested transactions through the existing cursor machinery.
The callback must finish its work before returning. Only the captured immutable
value is committed; later edits to a retained draft or its forks remain private.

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
Signed and stamped views also rebuild on each attempt: a retried write signs again,
and `StampedCursor` reads its clock again, so a write that loses a race is stamped
no earlier than the write it lost to.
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
