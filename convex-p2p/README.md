# Convex P2P

[![Maven Central](https://img.shields.io/maven-central/v/world.convex/convex-p2p.svg?label=Maven%20Central)](https://search.maven.org/search?q=world.convex)
[![javadoc](https://javadoc.io/badge2/world.convex/convex-p2p/javadoc.svg)](https://javadoc.io/doc/world.convex/convex-p2p)

Rollup package for Convex P2P nodes. Builds on the lattice data structures in
`convex-core` and the node, propagator and transport components in
`convex-peer` to provide nodes that discover each other, exchange lattice values
and converge on shared state — and bundles the application regions those nodes
serve, so one dependency gives you a complete node.

> **Status: early implementation.** Authenticated bootstrap from configured seed
> nodes, signed NodeInfo discovery, bounded desired-peer state, follow-filtered social replication, public rooms,
> outbound-only NAT leaf nodes and opt-in public Point of Presence message relay work
> over TCP. On-chain bootstrap, direct hole punching, region-aware connection selection
> and additional transports remain to be built.

See [Discovery and interaction](docs/DISCOVERY.md) for reading peer data, observing
routes and fetching a publisher's signed application data through a hub.
For chat, [P2PRooms](../convex-social/docs/ROOMS.md#managed-delivery)
connects an application's private Social room collection to encrypted
point messages, authenticated pulls and propagation group access rules.

## Lattice structure

`P2PLattice.ROOT` declares only what the P2P system itself needs to know and merge —
none of the application regions from `Lattice.ROOT`:

```
P2PLattice.ROOT (KeyedLattice)
├── :p2p → KeyedLattice                        shared node registry
│     └── :nodes → OwnerLattice(LWWLattice)      node key → Signed(NodeInfo)
├── :id  → OwnerLattice(TimestampOrder)        principal key → Signed(IdentityInfo)
└── :kad → ReservedLattice                     reserved, nothing merges yet
```

**`:p2p`** — the shared node registry. Each node publishes a signed, LWW `NodeInfo`
(transports, PoPs, relay willingness, regions of interest, software version, timestamp)
under its node `AccountKey` at `[:p2p :nodes <nodeKey>]`. The record format belongs to
this module. `P2PRegion.nodes()` and the routing index use the same validation
rules. The propagation layer carries the records without interpreting them. Each
node keeps only the records it wants: its `NodeRegistry` component defines the
registry's merge, keeping the records of nodes it routes to or was told to connect to,
plus a bounded sample of others ([retention](../convex-peer/docs/P2P_DESIGN.md#retention)).
An omitted `:pops` means no declared Point of Presence. When supplied, the vector
holds up to 16 distinct remote node keys. Advertised regions exclude `:local`.

**`:id`** — each principal, such as a person, organisation or agent, can
publish a signed record about itself. A principal may name zero or more
nodes. Its identity can remain the same when it changes nodes or goes offline.
`P2PIdentities.publications()` returns validated publications keyed by principal.
See [reading and observing peers](docs/DISCOVERY.md#reading-and-observing-peers)
for a consistent snapshot of both regions.

**`:kad`** — reserved for Kademlia routing. Each node will keep its own signed routing
view under its node key, shareable with others (`P2P_DESIGN.md` §4.3). The view's
format and merge are still open, so the region is backed by core's
`convex.lattice.generic.ReservedLattice`, which discards anything sent there. Discarding
rather than throwing matters: an unimplemented lattice that throws would abort the whole
enclosing merge, costing a peer its valid sibling regions and counting against
the propagator group's per-connection circuit-breaker.

### Independent top-level regions

The three regions are siblings rather than nested, because a lattice node ignores any
top-level region it does not recognise — `AKeyedLattice` merge iterates its *registered*
keys, so an incoming key with no registered lattice is never visited and is dropped.

A node running `Lattice.ROOT` therefore merges `:p2p` normally and discards `:id` and
`:kad` without error; a P2P node discards `:data`/`:fs`/`:kv`/`:queue` the same way.
Regions can be added, adopted and retired independently. Both directions are covered by
tests.

### Nodes and identities

A [lattice node](https://docs.convex.world/docs/cad/lattice_node) stewards one
root. Its applications can serve many principals, and a principal may use
several nodes. The roles below can use the same key, but each has its own
authority check.

| Role | How the current implementation uses it |
| --- | --- |
| Transport identity | A propagation group answers challenges. A [DID](https://docs.convex.world/docs/cad/did) may name a node and help locate its endpoints. |
| Node record owner | A public key identifies a signed NodeInfo in the registry. Point messages also use node keys. |
| P2P identity owner | A public key identifies a signed `:id` record. Its list of node keys is the owner's claim. |
| Application owner | Each application chooses its owner rule. For example, `:social` checks the signing key against the owner's DID. |

`P2PNode.create` accepts a null node key. Such a node can host and sign for
application owners with their own signers. It publishes no NodeInfo and cannot
use the standard outbound bootstrap or send point messages. An outbound-only
node with a key can do both without advertising a listening endpoint.

Registering local social DIDs creates no P2P identity records. Publishing
social data can still reveal those DIDs. Omitting a node DID alone gives no
guarantee of anonymity. See [P2PNodeTest](src/test/java/convex/p2p/P2PNodeTest.java)
for two local authors and a third owner whose data the node retains without
authority to edit it.

### Owner binding

Both populated regions use `OwnerMapLattice` with direct-key verification bound
to the lattice instance. Both context-free and context-aware merge require the
signature's public key to equal the owner key. A permissive context cannot change
that rule. Identity and node records use whole-value LWW: a relay selects an
existing envelope, retaining its signature without needing any private key.

Local writes receive an explicit owner-aware signer, `(owner, value) -> signed`.
One signer may use a wallet or keystore to serve several identities. Returning
null means an owner is unavailable; a local write then fails without changing
state. Signer output must cover the requested value, have a valid signature and
pass the same owner rule as incoming delivery.

`P2PApplication.connect(root, host, ownKey, signer, clock, didAuthoriser)` supplies
the optional node key independently of signing capability. `NodeDirectory`
uses that key, the signer and the supplied clock to publish a node record.
`P2PApplication.p2p(owner, signer)` opens authoring views with an explicit signer,
and a null signer opens a read view. `P2PApplication.p2p(owner)` uses the
application's configured signer.

The application binds the same DID authoriser to social delivery and local social
views. Registering multiple local DIDs returns one shared `Social` component whose
signer looks up each DID's key. Key replacement is observed by existing views.
Each [profile, feed and following list](../convex-social/docs/SOCIAL_DESIGN.md)
is signed independently and binds the full owner DID, including any hosted
identity suffix. A relay can retain a subset. Relationship metadata never
grants signing authority.

P2P incoming merges use the supplied lattice's own rules. Timestamp admission
belongs to each application or component: for example, a DLFS lattice can bind
its clock and allowance with `DLFSLattice.withClock(clock, skew)`. Node configuration
does not impose a shared allowance. Social and P2P domain views do not inherit
authoring capabilities or mutation clocks from `LatticeContext`.

## A rollup package

convex-p2p is a **rollup**: one dependency that gives you a complete, runnable P2P node.
It aggregates three things that would otherwise have to be assembled by hand —

- the P2P infrastructure regions (`:p2p`, `:id`, `:kad`) it defines itself,
- the application regions bundled with a node (`:social`, and public rooms under `:app`),
- and the node server that serves them, `P2PNode`.

so that operators run *one* node rather than a P2P one and a social one. Which of the
rolled-up regions a node actually serves is a **per-node choice, not a per-build one**.

Rolling up is deliberately one-directional. convex-p2p depends on the applications it
bundles; they do not depend on it, and each stays usable on its own — convex-social works
standalone, with no P2P node in sight. Adding a region to the bundle is a convex-p2p
decision, and the only place that decision is recorded.

```
        ┌─────────────┬─────────────┬─────────────┐
        │   :social   │    :sql     │     ...     │   application regions (optional)
        ├─────────────┴─────────────┴─────────────┤
        │        :p2p    :id    :kad              │   infrastructure floor (always on)
        ├─────────────────────────────────────────┤
        │ NodeServer — replicates the host root   │   convex-peer
        │ Propagator — filtered view + routes      │
        ├─────────────────────────────────────────┤
        │   lattice types, cursors, CAD3, Etch    │   convex-core
        └─────────────────────────────────────────┘
```

Two region sets are provided — the whole rollup, or the infrastructure floor:

| | Regions | Use |
|---|---|---|
| `P2PLattice.NODE_ROOT` | infrastructure + bundled apps | default |
| `P2PLattice.ROOT` | infrastructure only | applications switched off |

```java
P2PNode node = P2PNode.create(store, config, keyPair);                      // social on
P2PNode relay = P2PNode.create(store, config, keyPair, P2PLattice.ROOT);    // social off
```

Both are the same class serving the same infrastructure regions, so a node with social
switched off is a **fully capable discovery node** — nothing about its P2P role is
diminished. That is why the split is a configuration knob rather than a second binary:
the overlap between "a P2P node" and "a social node" is nearly all of it.

Region sets can differ across a network. The application selects the configured
regions on both publication and merge, including individual entries under `:app`.
Reopening a store with a smaller selection preserves the other regions locally
and omits them from the announced root. Use a separate serving store to keep
local data outside the reach of requests by hash. See [Local state](#local-state).

Register application-specific state under `[:app <name>]` as specified by
[CAD045](https://docs.convex.world/docs/cad/lattice_apps). This example serves
one application alongside the default regions.

```java
KeyedLattice apps = P2PLattice.APPS.addLattice(MyApp.KEY, MyApp.LATTICE);
KeyedLattice root = P2PLattice.NODE_ROOT.addLattice(Keywords.APP, apps);
```

Put all applications served by this root in the same `apps` lattice. Starting from
`P2PLattice.APPS` keeps the bundled public rooms. The root
keys themselves are reserved for ecosystem regions allocated in
[CAD053](https://docs.convex.world/docs/cad/lattice_regions).

## Installation

### Maven

```xml
<dependency>
    <groupId>world.convex</groupId>
    <artifactId>convex-p2p</artifactId>
    <version>0.8.21</version>
</dependency>
```

### Gradle

```groovy
implementation 'world.convex:convex-p2p:0.8.21'
```

## Usage

```java
import convex.p2p.P2PNode;
import convex.core.data.Strings;
import convex.core.crypto.AKeyPair;
import convex.etch.EtchStore;
import convex.node.NodeConfig;

AKeyPair keyPair = AKeyPair.generate();
EtchStore store = EtchStore.createTemp("p2p");

P2PNode node = P2PNode.create(store, NodeConfig.port(18888), keyPair);
try (store; var host = node.getNodeServer().getHost(); node) {
    node.serveAllInbound();   // intentionally public single-view node
    node.launch();

    node.p2p().setIdentity(Strings.create("alice"), null, System.currentTimeMillis());
    host.sync();
}
```

For an isolated two-node network, use OS-assigned ports and tell only one node
about the other:

```java
P2PNode alice = P2PNode.create(aliceStore, NodeConfig.localNetwork(), aliceKey)
    .serveAllInbound();
P2PNode bob = P2PNode.create(bobStore, NodeConfig.localNetwork(), bobKey)
    .serveAllInbound();
alice.launch();
bob.launch();

// Bob proves his key; Alice pushes only her own signed NodeInfo entry, then
// pulls :p2p, :id and the rooms and social owners Alice currently wants.
alice.connect(bobKey.getAccountKey(), bob.getHostAddress()).join();

// Bob independently authenticates Alice on that same socket before upgrading it
// from an inbound connection to an outbound propagation route.
bob.whenInboundConnectionUpgraded(aliceKey.getAccountKey()).join();

// Publish subsequent application changes for gossip.
alice.getNodeServer().getHost().sync();
```

Before launch, `onInitialisationFailure((peer, failure) -> ...)` can replace default
bootstrap-failure logging with structured reporting. The callback receives the
unwrapped exception and must not throw; it may run on a connection worker.
Shutdown cancellation is ignored. Failed connection futures retain their causes
regardless of the reporting handler.

Also before launch, `didResolver(resolver)` replaces the resolver for peers named by a
DID, which by default resolves `did:key` and `did:web`. A name with another DID method
is given to `connect` as a `PeerName`; names in the configuration are limited to
`did:key` and `did:web`.

`connect` completes after the bootstrap endpoint is authenticated and has
acknowledged the path-scoped `[:p2p :nodes]` update, and after the connecting
node has pulled and merged the bootstrap node's infrastructure regions, joined rooms and
current desired social-owner slots. It never bootstraps from an unrestricted full root.
A node joining an established network therefore obtains its follow-filtered view
without waiting for another publication or periodic root announcement. A node that
later follows someone, pins an owner or joins a room requests that data from connected
peers in the background. This includes peers that already have authenticated inbound
routes and whose pushes the group accepts. The node uses the
existing connection, preferring a dialled route if it has both. Each peer asked sees
the requested room ID or owner DID and applies its own read policy.

#### Convex DID peers

An embedding can opt into [account and CNS resolution](../convex-core/docs/CNS.md#computed-did-records).
Here `state` supplies a locally available, authenticated CVM snapshot for the
chosen network on each lookup. The resolver is installed before launch.

```java
node.didResolver(DIDResolver.byMethod(Map.of(
    "key", DIDResolver.KEY,
    "web", new DIDWebResolver(),
    "convex", DIDConvex.resolver(state::get))));
node.launch();
var connection = node.connect(new PeerName(URI.create("did:convex:id.2"), null));
```

The peer proves one of the resolved authentication keys. Supply an expected
key in place of `null` to narrow the choice. Publish a `ConvexLatticeNode`
service in the registry document or supply a known transport for the key.
Refreshing state affects subsequent lookups. It does not close an existing
connection or erase previously accepted data.

Application ownership is a separate decision. Pass a
`DIDKeyAuthorizer.forState(snapshot, trustedNames)` policy to `P2PNode.create`
for social owners. In a long-running node, supply a forwarding authoriser
and replace its snapshot atomically outside merges when authority changes.
The [two-node test](src/test/java/convex/p2p/P2PConvexDIDTest.java) discovers
a node by a registry document, receives a post signed by a separate account
and checks that a new connection fails after the node DID is deactivated.

#### Outbound-only nodes

For a node behind NAT, give `P2PNode` a local-only transport configuration. Its
`NodeDirectory` signs and publishes NodeInfo with an empty `:transports` vector, so
other nodes know its identity without trying to dial it. The node's authenticated
outbound connection remains full-duplex:

```java
P2PNode dave = P2PNode.create(daveStore, NodeConfig.port(-1), daveKey);
dave.launch();
dave.connect(bobKey.getAccountKey(), bob.getHostAddress()).join();

// Bob may send lattice updates back through Dave's original outbound socket only
// after Dave has answered Bob's independent challenge.
bob.whenInboundConnectionUpgraded(daveKey.getAccountKey()).join();
```

This distinction is intentional. Assigning an inbound socket to a propagator permits
the operator-selected inbound lattice view, but leaves the connection untrusted. It
becomes an outbound gossip route only after challenge/response proves the key of the
valid signed NodeInfo that connection delivered. A NAT leaf does not need
`serveAllInbound()` merely to receive reverse traffic from a peer it connected to and
authenticated; arbitrary incoming sockets remain denied by default.

A node dials an address it was not given by its operator only where that address is
publicly routable. `dave` above reaches `bob` at the loopback address it was given,
but does not go on to dial other local nodes it discovers. For that on a development
network, set `allowPrivateURL`:

```java
NodeConfig local = NodeConfig.create(Maps.of(
    NodeConfig.PORT, CVMLong.create(-1),
    NodeConfig.ALLOW_PRIVATE_URL, CVMBool.TRUE));
```

In this example the leaf advertises the peer as an optional routing hint
and the public node independently opts into relay service.

```java
P2PNode dave = P2PNode.create(daveStore, NodeConfig.port(-1), daveKey)
    .pointsOfPresence(bobKey.getAccountKey());
P2PNode bob = P2PNode.create(bobStore, NodeConfig.localNetwork(), bobKey)
    .serveAllInbound()
    .relayMessages();

dave.setMessageHandler(message -> consume(message.sender(), message.value()));
alice.sendMessage(daveKey.getAccountKey(), Strings.create("hello"));
alice.sendPrivateMessage(daveKey.getAccountKey(), Strings.create("secret"));
```

Messages are end-to-end signed by the source node. Private bodies use the existing
ECIES wrapper; relays see only routing metadata and ciphertext. See
[Points of Presence](docs/POINTS_OF_PRESENCE.md) for the wire format, routing rules,
bounds and trust model.

`P2PNode` assembles the node up to the lattice root: the host opened from the store
and a `LatticeNode` with one propagator group. `P2PApplication`
is the application the host hands incoming values to. It owns the P2P policy that
reads the lattice and imports nothing from the node package, so it can also be
connected directly to a standalone `LatticeHost` for local use.

The owning service chooses durability through `node.getNodeServer().getHost()`:
call `checkpoint()` for a durable save, or publish with `sync()`, or on a schedule
with a scoped `autoSync(Duration)`, and use a scoped `autoFlush(Duration)` for
batched barriers. Shut down with
`try (store; host; node) { node.getApplication().sync(); host.checkpoint(); }`, so
the node sends the final checkpoint to peers as it closes; see
[shutdown](../convex-peer/docs/SHUTDOWN.md).

### The user area API

For a given public key, either or both records may exist. `P2PIdentity` represents
`[:id <userKey> :value]`; `P2PNodeRecord` represents
`[:p2p :nodes <userKey> :value]`. Both are path-specific components already through
the signing boundary. `P2PUser` groups records by matching owner key. It does
not follow the node keys listed in an identity record or enumerate the
principals a node serves.

```java
P2PUser me = node.p2p();              // own area, using the node's key pair
me.identity().setIdentity(identityMap); // signed on write
me.identity().sync();                 // merge this working path

me.node().setNodeInfo(nodeInfo);      // independent node-record component

P2PUser draft = me.fork();            // identity edits, isolated
draft.setIdentity(...);
draft.sync();                         // merged back; refused if the record changed too
node.getNodeServer().getHost().sync(); // publish the host root
```

Each component cursor is scoped to one user and one region; no other user's data is
reachable through it. `node.p2p(someoneElse)` is a readable facade over their
published components. Writes require an authorised signer for that owner
(see [Owner binding](#owner-binding) above). A facade fork isolates identity edits;
use `me.node().fork()` to stage the independent node-record component.

On a host shared with other applications, the P2P application merges `:id` and `:p2p`,
and the others normally use its `p2p(owner, signer)`. An application that needs a
user's P2P components inside its own forks or transactions views the two regions from
its region container, with the components the P2P application uses itself:

```java
P2PIdentities identities = view(P2PLattice.KEY_ID, P2PIdentities::new);
P2PRegion p2p = view(P2PLattice.KEY_P2P, P2PRegion::new);
P2PUser user = P2PUser.create(identities.identity(owner, signer), p2p.node(owner, signer));
```

Both reconcile a region changed on both sides user by user, so such an application's
edits never bring back a record the P2P application dropped.

## Running a node

A node joins a network through seed nodes: expected-good nodes that the operator
trusts to enable connectivity to the whole network. When it starts, it connects as
`connect` does to three seeds at random, and to up to three nodes it reached before,
once each. It then keeps its slots filled from every peer it learns about, and turns
to the seeds again only when no peer it believes good is left to dial. It releases the
seeds once its own ambient slots hold routes to other peers, so a seed carries a node
only while it joins or rejoins
([seed nodes](../convex-peer/docs/P2P_DESIGN.md#node-identity-and-convex-peers)). A restarted
node needs no seed: the records it retained become connection candidates at launch.

A node keeps its seeds in its own local record, so they survive a restart, and reads
that list whenever it seeds (at most 16). The node configuration adds to it: seeds
listed under `seeds`, each a peer name as `url` (`tcp://host:port`,
`tls://host:port`, `host:port`, a `did:web` or a `did:key`; a missing port is 18888)
with an optional expected `key`
([peer names](../convex-peer/docs/LATTICE_NETWORKING.md#connection-capabilities)). An
embedding application joins with `node.seed(P2PNode.seeds(config))` after launch,
changes the list with `node.addSeed(name)` and `node.removeSeed(name)`, and
`node.connect(name)` connects to and keeps one more peer by name. The same JSON5
file runs a public node from the command line; `store` and `keypair` (an Ed25519 seed
in hex) are for the launcher and stay out of the node's configuration. A store needs a
stable key, since the node keeps its own record and its contact records under it.

A node that listens for connections can carry [public rooms](../convex-social/docs/ROOMS.md#public-rooms-on-a-node)
for members who cannot reach each other. List their IDs under `rooms`, or pass `--room`.
They are joined at start and remembered like seeds, until the node leaves them.

A node that listens serves anyone by default. With `inbound: "allowed"` it serves only
the nodes it allows ([who may connect](#who-may-connect)). `bind` limits the listener to
one IP address, or with `"localhost"` to programs on the same computer.

An application can run the same service with `P2PService.open(settings)`, which takes the
contents of this file. Closing it saves everything and stops the node, as JVM shutdown does.

```json5
{
  port: 18888,
  url: "tcp://node.example.com:18888",
  seeds: [
    {key: "0x1234…", url: "tcp://seed.example.com:18888"},
    {url: "did:web:seed2.example.com"},
  ],
  rooms: ["0x0199…"],
  store: "~/.convex/p2p.etch",
  keypair: "0xabcd…",
}
```

```bash
java -cp convex.jar convex.p2p.P2PNode p2p.json5
```

The Convex CLI runs the same service with its key from the keystore, and options
that override the file:

```bash
convex p2p start --key 0xabcd --etch ~/.convex/p2p.etch --seed 0x1234…@tcp://seed.example.com:18888
```

## Live peer selection

Discovered nodes with a supported transport to dial form a candidate pool
(`maxDesiredPeers`, default 256), not a target number of concurrent connections.
Outbound-only nodes, which advertise no transport, are not candidates. Nodes named with `connect` are not
candidates and are always kept; seeds are kept the same way until they are released. Each propagator group normally keeps
16 ambient peers plus up to 16 recently active communicators. Configure the soft
targets with `LatticePropagatorConfig.AMBIENT_PEERS` (`ambientPeers`) and
`ACTIVE_PEERS` (`activePeers`); either may be zero.

Healthy ambient routes stay stable and vacant slots sample eligible candidates.
Directed point messages and application-requested pulls earn two minutes of active
retention; gossip, bootstrap and keepalives do not. Explicit `connect`/`addPeer`
requests remain preferred until removed and may exceed the targets. Outstanding
requests are protected from trimming. The targets count only connections this node
opens: a node that connects in and proves its key takes no slot, and is dialled only if
you `connect` to it, so nodes connecting in cannot displace the peers this node chose. Nor do the
targets cap NAT return paths.

Maintenance checks every second, but normal incoming propagation acts as the
heartbeat: healthy ambient peers have no scheduled rotation. Each end announces its
root every `rootAnnouncementInterval` (30 seconds by default), which also keeps NATs
and load balancers from dropping a quiet route. Only after
`LatticePropagatorConfig.KEEP_ALIVE` (`keepAlive`, 60 seconds by default) without
decoded incoming traffic does it send a correlated PING, allowing a
further 30 seconds of silence before retiring the route. Any incoming traffic cancels the
liveness check, even if the PING reply is late or the request itself times out early.
Known-closed routes release their slots immediately; their own retries back off while
other candidates fill the vacancies. Automatic socket opening and identity admission
together are limited to four concurrent attempts; new identity challenges retain a
separate five-second deadline. An authenticated inbound route that stays silent is
probed and then retired by its group, so an outbound-only node can reconnect.

## Local state

What a node learns about other nodes is local state at `[:local <node key> :p2p]`,
not meant to be shared externally. The P2P application leaves `:local` out of
everything it publishes and accepts; a group with a filter that keeps it can still
publish it for backup, diagnostics or failover replication. `ContactRecords` holds,
per node key, the last authenticated contact, the address this node last dialled and found the node's key at, the failures since that
contact and the last failure; a restarted node dials the recorded addresses. It is this module's example of an
`ALocalComponent`. The connection manager's reports edit a private copy and sign
nothing; the application syncs the copy into the node's signed slot, once, when it
publishes its own record and when the service shuts down as
[SHUTDOWN.md](../convex-peer/docs/SHUTDOWN.md) prescribes; the host persists it with its
root, so the records survive a restart. A node without a key keeps none. See
[Local Evidence](../convex-peer/docs/P2P_DESIGN.md#46-local-evidence-partial).

An application that runs a node can keep private state of its own beside it, on the same
terms. `addLocal` adds a record at `[:local <node key> <service>]`, and components bind
to its fields:

```java
var record = node.getApplication().addLocal(Keyword.intern("address-book"));
var book = AddressBook.bind(record.field(Keyword.intern("entries"), null));
```

The application syncs and persists every added record with its own. To keep an edit at
once, sync the record and then the node's host. The node service serves other nodes from a
separate, temporary store that holds only what the node publishes and receives, so they
cannot request a record from it. A node assembled with `P2PNode.create` serves from its own
store unless given a serving store. A record belongs to one service, so adding
it twice fails, as does adding one to a node without a key.

The `:p2p` record also holds the node's blocklist. `node.block(nodeKey)` refuses a node: its
record, its connections and its point messages. `node.block(address)` takes a
transport address such as `tcp://203.0.113.5:18888`, which the node then never dials,
or a host, which it never dials and, for an IP address, takes no connection from.
`unblock` and `isBlocked` take the same arguments. Each change syncs the host, so the
list survives a restart; a node without a key keeps it in memory.

## Who may connect

The `inbound` setting says which nodes a node serves over connections they open:

| `inbound` | Served |
| --- | --- |
| `"anyone"` (default) | Any node, as suits a public node |
| `"allowed"` | Nodes that prove a key this node allows, and nodes it has itself connected to |

A blocked node is never served, even if allowed. Any other node is refused every read,
push and point message until it is allowed. If it proves its key, it is listed in
`node.requests()`:

```java
var node = service.node();
node.setInbound(P2PNode.Inbound.ALLOWED);        // or `inbound: "allowed"` in the settings
var address = node.listen(NodeConfig.port(18888)); // a listener opened while running

node.requests().value();   // {<node key> {:first-tried t :last-tried t :address "192.0.2.7"}}
node.allow(nodeKey);       // the node connects again by itself, and is served
node.disallow(nodeKey);    // its connection closes
node.stopListening();
```

The node that was refused sees `connect` fail with a `PeerRefusedException`. Requests
are bounded, one for each IP address, and are kept in memory only. The allowed nodes are
kept in the `:p2p` record as the blocklist is. `setInbound` and `listen` last until the
node closes. `listen` advertises nothing: tell others the address yourself, or set `url`.

## Security

Inbound network lattice traffic is **denied by default**. A node serves queries and
accepts values only once the operator assigns inbound connections to a propagator —
via `serveAllInbound()` or `listen` for a node serving a single view, to the nodes
[`inbound`](#who-may-connect) names, or a custom policy set
on the application-owned listener returned by `getTransport()`. See
`convex-peer`'s `LatticeListener` and `NodeServer` for the full capability model.
Operator assignment is not authentication and does not add the connection to
outbound gossip. That separate upgrade requires live challenge/response for the
key of the NodeInfo the connection delivered. The challenge and response both
have verified Ed25519 signatures and bind a random nonce, the opposite party's node
key as audience, and the fixed `convex-lattice-peer-v1` context.

A node that serves anyone lets an unverified assigned connection submit complete
`LATTICE_VALUE` messages, because the P2P data is public, but it cannot stage unsolicited `DATA` or trigger missing-cell
acquisition. Complete values are handed to the P2P application, which takes the
identity region whole, the node registry by its own rule
([retention](../convex-peer/docs/P2P_DESIGN.md#retention)) and, from the social
region and the public rooms, only what it wants
([default replication policy](../convex-social/docs/SOCIAL_DESIGN.md#default-replication-policy)).
The same policy bounds what the node publishes. Every social declaration must have a valid signature
from a key authorised for its DID. The node's `maxConnections` bounds inbound
sockets, its `maxNodeRecords` the node records it keeps (default 1024), and the
group's `maxDesiredPeers` discovered candidates. Discovery
never makes a node a wanted peer: nodes named with `connect` are kept regardless.

## License

Copyright 2017-2025 The Convex Foundation and Contributors

Code in convex-p2p is provided under the [Convex Public License](../LICENSE.md).
