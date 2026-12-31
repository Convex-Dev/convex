# Discovery and interaction

The [lattice design principles](../../convex-core/docs/LATTICE_APPLICATIONS.md#design-principles)
guide how applications separate discovery, replication and authority.

Two outbound-only nodes can learn about each other through a listening hub.
Each calls `connect(hubKey, address)`. Each advertises an empty transport
vector and has an authenticated route to the hub. A node can learn the other
node's key and later its display name without either leaf having a route to
the other. [P2PDiscoveryTest](../src/test/java/convex/p2p/P2PDiscoveryTest.java)
exercises this with `P2PLattice.ROOT` and memory stores.

| Action | What it establishes |
| --- | --- |
| Discover | A retained, signed node record describes the node. Supported transports may become automatic dial candidates. The record can be evicted. |
| Connect | A successful challenge admits a route for a key. Every message still needs [validation](../../convex-core/docs/LATTICE_APPLICATIONS.md#validation-on-receipt). Explicit `connect` also asks the node to keep the peer. |
| Save privately | [Bookmarks](#saving-node-references-privately) retain a key and optional name offline. Saving a key never requests a connection. |
| Recommend | A publisher can sign a reference to a node. Preserve the publisher's identity separately from the referenced key and the relay that supplied it. |
| Grant access | The service decides which operations and data the caller may use. It must enforce that decision on each request. |

## Public Social directories

Open [SocialDirectory](../src/main/java/convex/p2p/SocialDirectory.java) once on
a running Social node and close it before the node. It watches authenticated
routes and signed identity publications, including peers that dialled in.
`lookup(key)` returns a local snapshot. The first snapshot can have only the
node DID. Looking again after 30 seconds requests a background refresh.
Losing a route drops the view. Acquired public cells can remain in the store.

The node names itself in its signed [identity](https://docs.convex.world/docs/cad/p2p_discovery).
Use `SocialDirectory.metadata` to include a `:social` vector of up to 64 distinct
Social DIDs (each up to 1024 bytes) alongside other metadata. Publish the whole
identity again with a later timestamp to change or withdraw the list. Each
subject also names the node in the `:nodes` vector of its signed Social profile
(`setListed`, even before choosing a display name) or its direct-key identity.
A hosted user or agent signs for its
[full DID](https://docs.convex.world/docs/cad/did) in the profile. A host must
serve the listed profiles and following declarations for readers to find them.

Only the identifiers travel with shared identity records. For the node key's
own DID and each candidate the reader requests the signed `:profile` and
`:following` sections from that peer. A separate Social component verifies each
declaration for its subject. Browsing never pulls feeds, visits follow targets,
pins social users, signs a follow or grants access.

## What replicates together

[P2PLattice](../src/main/java/convex/p2p/P2PLattice.java) defines two independent
owner maps. This example shows selected fields. Each letter stands for a
public key and `Signed(K, value)` means that K signed the entire value.

```text
root
├── :p2p
│   └── :nodes
│       ├── A → Signed(A, {:timestamp 10 :transports [] :pops [H]})
│       └── B → Signed(B, {:timestamp 12 :transports ["tcp://b.example:18888"]})
└── :id
    ├── X → Signed(X, {:timestamp 20 :name "Ada" :nodes [A B]})
    ├── Y → Signed(Y, {:timestamp 21 :name "Ben" :nodes [A]})
    └── Z → Signed(Z, {:timestamp 22 :name "Survey agent" :nodes []})
```

* **How might I reach A?** Fetch `[:p2p :nodes A]`. A advertises H as a
  point of presence. H may be offline or unwilling to forward a message.
  A can change this hint without X or Y signing anything.
* **What does a principal publish about itself?** Fetch its `:id` slot.
  X names A and B. Z publishes a name without advertising any node.
  Both maps use direct public keys. Resolving a DID and checking authority
  to act for its owner are separate operations.
* **Who names A?** Validate the identity records held locally and scan them
  or build a local index. Here the answer is X and Y. Neither signature comes
  from A. A reader missing Y sees only X, and A may also serve principals
  who publish nothing. A public listing issued by A would be a different
  statement with its own disclosure decision.

Each owner slot is a unit of verification and replacement. A newer timestamp
wins within that slot. Equal timestamps keep the held value, so replicas
can disagree on a tie. If X publishes `:nodes [B]` at time 22, a reader
accepting that record drops X from its reverse lookup for A. Y's claim and
A's advertisement survive. Concurrent edits to X's name and node list
compete as whole records. X cannot share just the link to A as an
independently signed claim using this layout.

### What the standard node exchanges

[P2PApplication](../src/main/java/convex/p2p/P2PApplication.java) requests
the whole `:p2p` and `:id` regions on bootstrap. It requests selected
`:social` owners and joined public rooms individually. Retained node and identity records can be
published onwards. A hub can therefore learn and pass on X's association
with both nodes even if the reader only wanted a route to A.

The node registry checks foreign NodeInfo fields and bounds record size
and the number of unpinned records it retains. The identity map checks
ownership, signatures and conventional fields before comparing timestamps.
It has no corresponding retention limits. Filtering a display after merge
leaves acquisition, retention and onward publication unchanged.

## Embedding a node

Keep the lifetime and authority of each kind of data visible in the host API.

| Data | Source | Lifetime and scope |
| --- | --- | --- |
| Authenticated connections | Connection manager for the chosen replication group | Live routes, including authenticated inbound connections. Recheck after disconnects and restarts. |
| Discovered nodes and principals | `P2PRegion` and `P2PIdentities` | Locally retained signed advertisements and publications. The node may replicate them onwards. |
| Seeds, contact history, blocks and allowed nodes | The node's [local state](../README.md#local-state) | Operational choices and observations that can affect dialing and admission after restart. |
| Personal references and labels | Storage selected by the embedding application for the acting principal | Private choices. Saving a key alone should have no effect on dialing, trust or publication. |
| Permission to use an operation | The service exposing it | Check the caller and requested action on every invocation. A signed listing provides no grant. |

An adapter can expose connections and discovery as separate reads. Use the
route keys for the first and the validated node records for the second.
A client can add its own saved keys to the default view and show discovered
nodes on request. A saved node with no current route may still be reachable.
Keep private labels out of shared records and venue-wide change events.
Excluding a path from replication provides no encryption at rest.

[`reopenDiscoveryOffline`](../src/test/java/convex/p2p/P2PDiscoveryTest.java)
shows what survives a restart. A leaf acquires signed records through a
local connection, keeps a separate local reference and checkpoints its
host. Reopening the Etch file with the same node key restores both kinds
of data before networking starts. The set of authenticated routes is empty.

## Reading and observing peers

The **node registry** holds first-party signed descriptions of nodes. A
**directory** would express a publisher's selections. Keep both separate
from private contacts and from currently usable routes. A discovery hub
can pass on records without recommending their subjects or offering to
relay point messages.

Take one [component snapshot](../../convex-core/docs/LATTICE_APPLICATIONS.md#component-snapshots)
at the common root to read both regions consistently. Given a `P2PNode node`
and the two keys of interest, a reader can use the following views.

```java
var root = node.getCursor().snapshot();
var region = new P2PRegion(root.path(P2PLattice.KEY_P2P));
var identities = new P2PIdentities(root.path(P2PLattice.KEY_ID));

Map<AccountKey, NodeInfo> nodes = region.nodes();
Map<AccountKey, IdentityInfo> publications = identities.publications();

// For individual lookups, skip enumeration.
NodeInfo ad = region.nodeInfo(nodeKey);
IdentityInfo publication = identities.publication(principalKey);
```

Both maps are immutable. Lookups return null for absent or invalid entries.
The views check the signature against the slot key and validate the
record, including its signed 64-bit timestamp. A signed timestamp alone
withdraws the publication. Its slot stays in the lattice to suppress older
versions while retained. Discovery omits it. Raw working views such as
`node.p2p(key).getIdentity()` can still see that record.

`NodeInfo` exposes the node key, transports, points of presence, relay flag,
regions, software type, version and timestamp. `IdentityInfo` exposes the
owner, timestamp, optional name and metadata, listed keys in published order
and the complete signed envelope. Check application metadata before use.
The current direct-key format requires a `:nodes` vector on live publications,
which can be empty. Older senders using `createIdentity` already provide it.
Malformed records formerly admitted by the generic timestamp rule are
ignored. The proposed expiry and DID owner rules remain open.

Use `node.getCursor()` directly for live views. Each enumeration reads one
immutable value. A region, individual identity or node record also supports
`snapshot()`. Separate calls can capture different revisions.

### Contacting a principal

A principal could name a community hub as a point of presence to help
senders find a route. The sender can use any other suitable route and
must verify the principal's claims independently. Permission for a venue
to read messages requires a separate designation. The venue declares its
own operators and can publish its own routing hints in `:pops`. See
[CAD056](https://docs.convex.world/docs/cad/p2p_discovery#contact-points-and-node-operators).
The existing `:nodes` list alone establishes neither an operator nor a
preferred recipient. Never substitute the principal key for a missing contact.

[PointOfPresenceTest](../src/test/java/convex/p2p/PointOfPresenceTest.java)
uses an application-specific `:contact` in each principal's signed offer.
The reader checks the named node's advertisement and sends to the chosen
node key with `node.sendPrivateMessage(nodeKey, value)`. Routing can use a
relay. The destination node can read the message. In this example the
principal designates that node for **receipt**.

For **delivery** through a community hub, keep the intended recipient as
the destination and use the hub as a relay. If the hub itself is the
destination of a private point message, it can read the value you send.
Only send it content already protected for the intended recipient.
Never change who can read a message just because a route failed.

These [contact roles](https://docs.convex.world/docs/cad/p2p_discovery#delivery-and-receipt)
have no standard fields yet. Delivery is best effort. A `true` result from
`sendPrivateMessage` means only that the first hop accepted the message.
A reply signed by the destination node identifies that node. Check its
authority to act for the principal separately for each operation.

On a live view, `setIdentity` writes signed data into the host's working state.
On a draft, call `draft.sync()` to reconcile with its parent first. To publish
after a change, call `node.getNodeServer().getHost().sync()` or let the service's
scheduled host sync do so. Otherwise a later unrelated publication can be the
first time peers see the edit.

### Watching local discovery changes

The experimental [component watches](../../convex-core/docs/LATTICE_APPLICATIONS.md#watching-local-changes)
work on live bindings. Use `getWatcher().watch(...)` for fixed, read-only
views with the component's own methods on both sides of a change.

| Component | Reads on either snapshot |
| --- | --- |
| `P2PRegion` | `nodes()`, `nodeInfo(key)` |
| `P2PIdentities` | `publications()`, `publication(owner)` |
| `P2PBookmarks` | `list()` for the bound principal |

For example, an embedding following one node can mark a view for refresh
when that node's validated advertisement changes, including removal.

```java
var live = new P2PRegion(node.getCursor().path(P2PLattice.KEY_P2P));
var dirty = new AtomicBoolean(true);
var watch = live.getWatcher().watch((before, after) -> {
    if (!Objects.equals(before.nodeInfo(key), after.nodeInfo(key))) dirty.set(true);
});
```

Register before the initial read. On the consumer thread, clear the flag
with `dirty.getAndSet(false)` before taking a fresh snapshot. Close the
watch when the view closes. Callbacks run on the committing thread and
concurrent changes can arrive out of order. Keep full enumeration and UI
work outside callbacks.

A watch observes the bound value. Different stored values can have the
same validated view. Watch identities separately for late names and
withdrawals. To combine both regions, refresh from one common root snapshot.
Keep bookmark updates private to the acting principal. Watching a local
component starts no network subscription.

### Observing announcements and routes

For the single propagation group assembled by `P2PNode`, an embedding can use
the following operations.

```java
var group = node.getNodeServer().getPropagators().get(0);
var next = group.nextAnnounce(); // take before reading to avoid missing a change
var links = group.getConnectionManager();
var connected = links.getAuthenticatedRouteKeys();
```

Refresh on announcement and periodically recheck routes. A route can close
without a lattice change. Announcements can coalesce. A connection can
exist without a node record and a node record can exist without a route.
For a particular condition, `group.whenAnnounced(predicate)` also checks the
latest announcement. Keep the predicate short and non-blocking.

## Saving node references privately

Bind `P2PBookmarks` to a private slot for the acting principal. It works
before a node starts and after it stops, even for a key that has never
appeared in discovery. The application chooses the principal, protects
the slot and persists its enclosing state. Keep it outside public regions.

Here `slot` is an `AForkableCursor<ACell>` and `key` is an `AccountKey`.

```java
var peers = P2PBookmarks.bind(slot);
peers.save(key, Strings.create("Community library"));
Map<AccountKey, AString> saved = peers.list();
```

* The slot can initially contain nil. For an absent entry, supply a cursor
  that can create it, such as `LazyCursor.create(parent, field)` for a map
  entry. A plain path cursor requires an existing slot.
* `list()` reads one immutable version. Test `saved.containsKey(key)` for
  membership. A saved key without a local name maps to `Strings.EMPTY`.
  Saving again replaces the name. Passing null or an empty string clears it.
* `forget(key)` returns true if it removed a bookmark. The slot is a hash
  map keyed by node key. Only `:saved` and `:name` in each entry's hash map
  belong to this component. Other application settings survive both edits.
  An entry containing only settings stays out of the list.

For a conditional import, bind to the private transaction draft and check
membership there before saving. For a consistent view across components,
bind them all on one root snapshot. The component never syncs its caller's
draft, changes seeds, contact history or blocks, or grants access. A saved
key remains visible after the corresponding discovery record is evicted.

## Private address books

Use `convex.p2p.AddressBook` for the owner's own information about a person,
agent, venue or node. It works offline with any [canonical base DID](https://docs.convex.world/docs/cad/did).
The subject need never have connected or registered. The component checks
syntax only. It neither resolves the DID nor verifies the subject.

### Using a contact with Social

Use the exact DID to look up both a private contact and a
[public Social profile](../../convex-social/docs/SOCIAL_DESIGN.md). A hosted
agent and its venue can have separate names and notes even when the venue
signs for both. A local label and the subject's public name can differ.
Saving a contact does not subscribe to its feed. Following a DID publishes
the relationship and its metadata, so keep private notes in the address book.
Unfollowing leaves those notes intact.

The key-owned `:id` record can list nodes for a principal. A direct
`did:key` can be matched by its public key. For a hosted agent, that key
identifies the controller. Its node list alone does not establish where
to contact the agent or grant anyone permission to act for it.

### Binding a book

Bind one book per owner to a private `AForkableCursor<ACell>`. The embedding
application controls who can read or edit it, where it persists and when to
delete it. Keep this slot out of published regions, discovery records and
application exports. A private slot provides no encryption on its own.
A P2P node can keep the book in a [record of its own](../README.md#local-state).

```java
var book = AddressBook.bind(privateSlot);
var did = DID.forKey(key);
book.put(did, Maps.of("description", "Library peer", "tags", Vectors.of("local")));
book.update(did, old -> old.assoc(Strings.create("room"), Strings.create("research")));
var entry = book.get(did);
```

The book maps each canonical DID string to a record. For example, the first
entry below has application data and the second has been removed.

```clojure
{"did:convex:13" {:timestamp 1790000000000
                  :data {"description" "Research account" :tags [:work]}}
 "did:web:old.example" {:timestamp 1790000000100}}
```

* `get` and `entries` show live data. The application owns every key in
  that hash map. An empty map is a live entry. Missing or removed entries
  read as null. Nil storage means an empty book.
* `record(did)` returns the complete record, including `:timestamp`, or null
  for an unknown DID. `put` replaces just the data. `update` edits it
  atomically, receiving null for absence and deleting on a null result.
  The edit may run more than once. Both preserve additional record fields
  on live edits. `remove` reports whether it removed a live entry.
* A changed local entry takes the application's time in epoch milliseconds.
  Supply a clock with `AddressBook.bind(slot, clock)` or use the system clock.
  An unchanged edit keeps its timestamp. A removal keeps only the DID and
  its deletion timestamp. Treat those as private too.
* To look up a saved node, use `DID.forKey(key)` with its public key. Bind
  bookmarks and notes to separate private slots. Forgetting a bookmark or
  losing a route leaves the notes intact. Aliases and agents on that node
  have separate entries. A change of key does not transfer notes.
* No edit starts a connection, changes permissions or publishes a record.
  Use a transaction over the private parent if two edits must commit together.
  See [CAD045](https://docs.convex.world/docs/cad/lattice_apps) for publication boundaries.

### Merging private replicas

Only the embedding application knows which copies belong to the same owner
and who may supply one. After checking both, it can call
`book.mergeReplica(other.value())` with the complete private value, including
deletions. `entries()` omits the information needed for this. The component
does not subscribe, transmit, authenticate or accept ordinary network
delivery. Protect any transfer separately.

`AddressBook.lattice()` combines independent DIDs using the [CAD024](https://docs.convex.world/docs/cad/data_lattice)
union and [CAD045](https://docs.convex.world/docs/cad/lattice_apps) timestamp
rules. For one DID the entire record with the greater timestamp wins.
Received records keep their original timestamp. Invalid DID keys and
malformed records are ignored. Two different records at the same time each
stay on their own replica until a later edit. For reliable ordering use a
clock that advances between changes. Keep deletion records while older
replicas might return.

Two unreleased prototypes used earlier layouts. For the original bare maps,
copy the data for each DID into a fresh private book with `put`. For the
timestamped prototype, rename the outer `:metadata` field to `:data` on
live records before opening the book. Preserve timestamps, nested keys
and deletion records. Arbitrary data can resemble a wrapped record, so
the component does not guess the format.

## Discovering consensus peers

[CAD056 proposes consensus peer discovery](https://docs.convex.world/docs/cad/p2p_discovery#discovering-convex-consensus-peers).
There is no standard service collection or validated Java view for it yet.
`P2PRegion.nodes()` describes lattice nodes. A Convex peer can run separately,
use a different key, or have no inbound listener. Keep temporary networks and
loopback endpoints private. Starting a listener does not publish a service.

An embedding should be able to take one ordinary lattice snapshot and ask
these questions through domain operations.

* Which peers advertise a service for this full genesis State hash?
* What did this peer key sign for that network, when, and which client
  protocols and endpoints did it advertise?
* Which publishers separately listed the peer, and how recent is each
  observation?

One possible composition groups advertisements by network. Within each
network an `OwnedIndex` keyed by peer key could hold whole signed records
ordered by `TimestampOrder`. Validation must bind the signed purpose, genesis
hash and peer key to the requested entry before ordering versions. A separate
publisher-owned directory can follow the [composition below](#composing-a-publishers-directory).
Keeping these histories separate lets clients fetch one network's services
without fetching [consensus Orders](https://docs.convex.world/docs/cad/convex_region).
The path, wire fields and expiry policy are open for review.

| Situation | Expected result in the proposed view |
| --- | --- |
| K signs for G1 and G2, then withdraws on G1 | The G2 record remains active. A copy of the G2 advertisement filed under G1 fails validation. |
| D lists K after K withdraws | D's observation remains attributed to D. K's retained withdrawal suppresses older advertisements from K. |
| K explicitly lists no inbound endpoints | A reader can distinguish this from withdrawal. There is no address to dial. |
| H relays K's signed advertisement | K remains the issuer. A route to H establishes no connection to K. |
| H sends an old advertisement again | The signed publication time stays unchanged. Local receipt time cannot refresh it. |

Use only explicitly published public endpoints for the chosen client
protocol. Keep these out of lattice autodial. For a native Convex client
with a key pair or a challenge signer configured for the expected network,
`client.verifyPeer(expectedPeerKey, expectedGenesis)` challenges the remote
key. Require the future to complete successfully with that key. Choose the
genesis hash independently. Other protocols need their own authentication.
Reported finality and state progress are observations. Neither those reports
nor a successful challenge establish Protonet membership, stake or access.

## Composing a publisher's directory

In [P2PDiscoveryTest](../src/test/java/convex/p2p/P2PDiscoveryTest.java),
two publishers independently list the same node. The registry indexes
publishers. Each publisher signs a whole directory, including its labels
for the listed nodes. The example uses a test application at `[:app :example]`.
The keys and fields below illustrate the composition and have no assigned
P2P wire meaning.

```text
OwnedIndex
└── publisher DID → Signed(authorised key, {
        :timestamp 1
        :nodes     Index {node key → "example"}
    })
```

* `OwnedIndex` checks each signature and uses `DIDKeyAuthorizer` to check
  the signing key against the publisher DID. The test uses a fixed local
  authority snapshot for one `did:web` and direct verification for a
  `did:key`. Resolve external authority data outside merge as described in
  [CAD038](https://docs.convex.world/docs/cad/lattice_auth) and
  [CAD043](https://docs.convex.world/docs/cad/did).
* `ProjectedComponent` exposes the nested index through `IndexComponent`.
  Listing or withdrawing a node edits the private draft. Syncing the
  publisher's `timestampedDraft` stamps and signs the complete record.
  Removing the last listing leaves an empty index inside that record.
* The example's `directoryTimestamp` checks the index, node keys and labels.
  It returns the timestamp for a well-formed directory and nil otherwise.
  Core's `TimestampOrder` checks the timestamp and selects the newer valid
  record. A malformed listing cannot displace a valid withdrawal.

See [timestamped publication](../../convex-core/docs/LATTICE_APPLICATIONS.md#timestamped-publication)
and [CAD045](https://docs.convex.world/docs/cad/lattice_apps).

### Local interests and subscriptions

A node can keep a private directory of references. The example leaf records
one publisher DID in `[:local <leaf key> :example]` through `ALocalComponent`
before connecting. This is the leaf's choice. The publisher's signed directory
lives separately and can change without changing that choice. The standard
P2P application excludes `:local` from both publication and incoming merges,
even when an incoming slot bears the node's own signature. See
[local state](../README.md#local-state). A peer serving a pull can still see
the requested path.

An application can distinguish three decisions about the same reference.

| Decision | Effect |
| --- | --- |
| Save the publisher DID | Remember where to look, even with no replica or route. |
| Fetch the directory | Ask an available peer for the publisher's signed slot once. |
| Subscribe to the directory | Keep requesting updates as routes become available. Only the directory is in scope. |

The test exercises saving and explicit pulls. A general
[subscription mechanism](../../convex-core/docs/LATTICE_APPLICATIONS.md#intended-lifecycle-interests-and-observation)
is still proposed. A running application could derive active interests from
saved subscriptions and temporary requests. Multiple consumers could share
one acquisition. When the last consumer unsubscribes, refresh work can stop.
Saved references survive, and local retention policy decides which copies stay.

For example, a publisher lists nodes A and B. A reader can follow the
directory, keep A's advertisement current and save just B's key. Removing A
from the directory withdraws that publisher's listing. The reader's own
interest in A survives. A relay may cache either record on a best-effort
basis. No listing obliges the relay to keep a copy or the reader to dial a node.

### Fetching a publisher's data

The hub serves both publishers' records. A leaf using only the infrastructure
root can fetch one complete envelope into a separate local collection.
Supply the application's validating `TimestampOrder` as `order` and its
`DIDKeyAuthorizer` as `authority`.

```java
var local = new OwnedIndex<AString, AHashMap<Keyword, ACell>>(
    new Root<>(), order, authority::verifiesOwner);
var fetched = group.pullPath(remote, Keywords.APP, appName, publisher);
var accepted = fetched.thenApply(value -> local.mergeAt(value, publisher));
```

Here `remote` is the client returned by `connect`. The caller chooses the
publisher before the pull. The merge verifies the signature against that
publisher and preserves the winning envelope. Read the accepted slot from
`local`. A production application must also bound what it accepts.
Keep references out of `[:p2p :nodes]` to avoid feeding automatic discovery.

* A newer signed whole list can withdraw an entry. Retaining that version
  prevents an older list from restoring it. Equal timestamps favour the held
  value. Discarding the newer version loses that protection. A signature
  alone gives a new reader no guarantee of freshness.
* Keep each publisher's selections independent so dropping one source leaves
  others and private saves intact.
* A pull scopes one request. It neither subscribes to later updates nor
  limits ordinary gossip. The stock bootstrap pulls infrastructure and
  desired social owners. Adding an application to the root enables its merge
  but supplies no follow policy. The node registry's bound does not cover
  identities or added applications.
* A publication filter cannot revoke cached data. Keep private notes out of
  serving stores. For separate audiences see
  [propagation groups and serving stores](../../convex-peer/docs/LATTICE_NETWORKING.md)
  and [CAD036](https://docs.convex.world/docs/cad/lattice_node). The owner
  verification rules are in [CAD038](https://docs.convex.world/docs/cad/lattice_auth).

## Sending a message

For a conversation that survives a disconnect, see
[sharing a room](../../convex-social/docs/ROOMS.md#sharing-a-room).
[P2PRoomTest](../src/test/java/convex/p2p/P2PRoomTest.java) uses the same
Social component with a propagation group and with application-handled
point messages.

Relay selection uses the validated node records currently held by the
application, including changes from an explicit `NodeServer.pullPath` or
`mergeAt`. A caller can use updated routing hints without waiting for
another gossip exchange. Forwarding still requires an authenticated route
to the next hop.

The hub can enable `relayMessages()` before launch. Each leaf can optionally
advertise the hub with `pointsOfPresence(hubKey)`. In
[`discoverOffersAndExchangePrivateReplies`](../src/test/java/convex/p2p/PointOfPresenceTest.java)
both leaves leave their PoP lists empty and still exchange private messages
through the connected relay. A successful `sendMessage`
or `sendPrivateMessage` means a first hop accepted the message. Applications
needing delivery confirmation must arrange an acknowledgement. See
[Points of Presence](POINTS_OF_PRESENCE.md).
