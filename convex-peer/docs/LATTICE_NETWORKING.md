# Lattice networking responsibilities

This document maps the implementation in `convex.node` to CAD036. CAD015
defines the underlying messages and transport, while each application lattice
defines its own merge and authorisation rules.

The central boundary is simple:

- `NodeServer` replicates one assembled `LatticeHost`; the host's applications
  own the root's merge semantics.
- The service ([anatomy](../../convex-core/docs/LATTICE_APPLICATIONS.md#service-anatomy))
  constructs propagator groups.
- The service composes inbound transports independently.
- Each `LatticePropagator` owns its routes, serving view and protocol work, and
  merges nothing.
- Attaching a propagator connects it to the node for publication and inbound
  delivery; it does not configure the propagator.

A node with no propagators is a valid local, store-backed node.

For TCP networking with dynamically managed groups,
`LatticeNode` supplies an optional application assembly:

```java
try (var network = new LatticeNode<>(host, config)) {
    network.setIdentity(nodeDID, nodeKey, didAuthorizer);
    var group = network.createPropagator();
    network.serveAllInbound(group);
    network.launch();
    // Applications publish to the existing host; host.sync() publishes to the network.
}
```

`createPropagator()` creates and registers a group using the host store and starts
it when the network is running. No separate add or activation call is needed.
New groups have no peers or assigned inbound sockets. A group reads its limits from
its own configuration, never the node's: `createPropagator(groupConfig)` supplies
one, and the no-argument form uses defaults. Both publish the host's value
unfiltered; `createPropagator(groupConfig, filter)` gives the group its publication
filter from the start and refuses a null one. `removePropagator(group)` revokes the
group's inbound assignments on every listener and closes it without stopping other
groups.

When groups serve different audiences, use a separate serving store for each.
`createPropagator(servingStore, groupConfig, filter, policy)` installs the
projection and access rules before a running node can serve the first request.
The caller keeps the store open for the lifetime of the group and closes it
afterwards. A filter controls publication. A reader can also request **any cell
in the serving store by hash**, including older and acquired cells. Use the
shared host store only when that disclosure is acceptable.

`LatticeNode` is the standard TCP assembly: the DLFS server, `convex dlfs start` and
`P2PNode` use it. A host replicated without a listener, such as a Convex DB managed
instance, uses `NodeServer` directly.

The node may configure a default transport identity with `setIdentity`.
Its primary DID names the node for this configuration. Applications on the
same host can act for [multiple owners](../../convex-core/docs/LATTICE_APPLICATIONS.md#ownership-and-authoring)
under their own signing policies, even with no transport identity configured.
The two-argument overload validates `did:key`; other methods require an explicit
`DIDKeyAuthorizer` backed by authenticated resolver data. The binding is checked
when configured. New groups prove that key by default; without a configured identity
they have none. No transient keys are generated. Group-specific overrides remain
possible, and existing groups keep their identities when the node default changes.
The primary DID is local configuration: remote peers still verify possession of
the expected public key, resolving any DID binding through their own trust policy.

A group holds a `ChallengeSigner` for its key, never the key pair: the group, its
connection manager and the clients it dials can sign challenges and answers in the
lattice challenge context and nothing else, and a dialled client refuses a challenge
in any other context. `setTransportKeyPair(keyPair)` wraps a key pair in one;
`setTransportSigner(signer)` takes one directly, and
`setIdentity(did, signer, authorizer)` configures the node with a signer alone, so
the node never holds the key pair either. Lattice data is signed by the
applications' own signers.

`serveAllInbound(group)` is an explicit public serving choice on the node's own
listener. Otherwise a listener denies inbound access unless the caller installs a
selector or connection handler. The selector can change while running; existing
sockets keep their assigned group until closed or revoked.
`addListener(listenerConfig)` adds a listener on another
port, with its own connection and message limits, for groups reached separately, such
as a trusted or replication port. Any group can be assigned through any listener, and
a new listener denies every connection until given a selector or handler. It opens
with the node, or at once if the node is running, and `removeListener` closes it and
the connections it accepted while the node runs on. A listener accepts connections on
every network interface unless its configuration sets `bind` to an IP address, or to
`localhost` for this computer only. The wrapper starts the server before its
listeners and cleans up a failed launch. At shutdown it stops accepting connections,
drains the server and then closes the listeners. Closing a listener is final.
Neither the node nor its listeners take a lock.
The node's identity, serving policy and peer methods never wait, and network
callbacks such as a selector may call them. Launch, close, and adding or removing a
listener or a group wait for sockets, groups or the host, so the
application calls them from management code, one after another. The host store
remains caller-owned.
`NodeServer` detaches its publisher on close or failed launch, restoring local host
publication and permitting a replacement server. Only one publisher may attach at
a time. The wrapper creates no implicit propagator group and changes no group policy.

Group identity, message handlers, observers and publication filters can change
while running. A filter change reprojects the latest processed source before
returning; failed projection retains the previous filter and view. Already sent
data and cached cells cannot be revoked by changing the filter. Identity changes
apply to subsequent handshakes; established routes are not reauthenticated.

## Ownership

| Component | Owns | Does not own |
|---|---|---|
| `LatticeHost` and its applications | The published root, which applications receive incoming values, and the lattices that merge them | Replication, transport, persistence scheduling |
| `NodeServer` | Node store root, persistence barriers, attached-group lifecycle and update fan-out for one assembled host | Lattice, merge policy, sockets, peer sets, transport identity, trust, protocol decoding, acquisition, filters, discovery or application messages |
| `LatticeListener` | Application-owned TCP acceptance, physical limits and one handler per connection; standard routing selects a group | Propagator lifecycle, serving stores, trust or lattice merge |
| `LatticePropagator` | One propagator group: publication projection, serving store, connection manager, protocol endpoint, novelty tracking and broadcast worker | Authoritative node root or application composition |
| `LatticeProtocolEndpoint` | The group's bounded ingress queue, complete-message decoding, acquisition, challenge state, statistics and extension handler | Node persistence, peer discovery, application schemas or which values are wanted |
| `LatticeConnectionManager` | Bounded desired-peer intent, dialing, retry, possession verification, admitted outbound routes and serving `DATA_REQUEST` on them from the group's store | Discovery records, listener assignment, lattice merge or application-owner validation |
| `ALattice` / `LatticeContext` | Value validation, merge semantics and application signing authority | Transport identity and routing |
| Service | Construction, lifecycle order, transport composition and connection assignment; today also connecting its applications' network decisions, such as discovery and message handling, to the node ([anatomy](../../convex-core/docs/LATTICE_APPLICATIONS.md#network-decisions-and-mechanics)) | Generic protocol internals |

`LatticeListener` is the public standard TCP transport.
`LatticeProtocolEndpoint` remains package-private behind the transport-facing
methods on `LatticePropagator`, so alternate transports need not access protocol
internals.

## Incoming connection handlers

### Keeping the defaults

Given an assembled `LatticeHost` named `host`, an embedder can use the standard
lattice handling without implementing an incoming handler:

```java
try (var network = new LatticeNode<>(host, NodeConfig.port(18888))) {
    var group = network.createPropagator();
    network.serveAllInbound(group);
    network.launch();
    // Run the application here, keeping network open for its lifetime.
}
```

This explicitly serves the group's view to incoming connections. It does not
authenticate them or configure outbound peers. The node starts the group before
opening the listener and closes them in the reverse order. Without a serving
policy, the listener denies incoming access.

To select the same standard handler at connection acceptance, replace
`network.serveAllInbound(group)` with:

```java
network.getListener().setConnectionHandler(group::accept);
```

The selector used by `serveAllInbound` assigns a group on the first message;
the handler factory assigns it when the connection is accepted. Both use the
group's standard decoding, acquisition and delivery to the hosted applications.
The listener owns the returned handler and closes it on disconnect.

### Custom handling

`LatticeListener.setConnectionHandler(Function<AConnection, IncomingHandler>)`
selects a handler once when each connection is accepted, before receiving its
first message. A handler can serve an application directly, route messages to
another bounded destination, or wrap the standard lattice handler. No node or
propagator is required for a custom handler. `NettyServer` exposes the same
factory for services using the transport directly.

For a wrapper, with an existing `listener`, an attached and running `group`, and
the embedder's non-blocking `maySend(AConnection)` policy:

```java
listener.setConnectionHandler(connection -> {
    IncomingHandler standard = group.accept(connection);
    return new IncomingHandler() {
        public Predicate<Message> handle(Message message) {
            if (!maySend(connection)) {
                message.closeConnection();
                return null;
            }
            return standard.handle(message);
        }
        public void close() {
            standard.close();
        }
    };
});
```

Here `maySend` is the embedder's policy and can inspect the connection's current
authenticated identity. Connection acceptance itself does not prove that identity.
`group.accept(connection)` attaches the socket and supplies the standard
acquisition, merge and reply handling. The caller must start the group first.
It must assign a connection's lattice traffic to at most one group, preserving
the serving boundary in [CAD036](https://docs.convex.world/docs/cad/lattice_node).

The factory and the initial `handle` call run on the network event loop and must
not block. Return null from the factory to refuse the connection. Return null
from `handle` when the message has been handled, rejected explicitly, or accepted
for processing. To apply backpressure, return a `Predicate<Message>` without
having processed the message: reads pause while the transport invokes that
predicate once on a virtual thread. It may wait for capacity; true means accepted,
and false reports overload. A retry failure closes the connection. A factory or
initial handler failure also closes that connection without stopping the listener.
Delivery and retry failures are passed to `IncomingHandler.onFailure(Throwable)`
before the transport closes the connection. Its default logs the original
throwable; an override can report it to the application's supervisor instead.
The callback must not throw or block and can run on the retry thread. Wrappers
that need their delegate's reporting policy should forward this callback too.

Accepting work is not an acknowledgement of merge completion or durability;
those guarantees belong to the application's response protocol.

Messages carry their source connection but arrive **undecoded**. The handler
chooses whether and where to decode; routing alone performs no missing-cell
acquisition. `getType()` can return `UNKNOWN` before decoding a vector envelope,
and `getRequestID()` is unavailable until decoded. A custom protocol handler must
decode its envelope before inspecting the request ID or calling `returnResult`.
For example, a complete embedded request can use `message.getPayload(null)`.
Delegating the untouched message to the standard handler lets it decode in its
serving store and acquire missing cells under the existing trust rules.

Framing and size limits remain in the transport. Replies matching outstanding
requests on the same connection complete those requests before invoking the
handler. Handlers must not synchronously wait for a reply on their event loop or
inside a backpressure retry while that connection's reading is paused.

The transport calls the returned handler's `close()` once on disconnect, including
listener shutdown and connections that sent no messages. The default is a no-op;
wrappers must close their delegates. Cleanup must not block the event loop and
must be safe alongside an outstanding retry on another thread. Retries must be
bounded and tolerate disconnect; already accepted work may finish after close.

Changing the factory affects new connections only. Setting it to null restores
the existing selector. `setSelector` also restores standard routing for new
connections; its existing selection on the first message is retained. The
selector admits only registered groups. A custom factory chooses its destinations
explicitly, without that registry restriction. Unregistering a registered group
also closes this listener's connections attached through wrapped group handlers.

The factory runs once per connection; message delivery reuses that handler and
adds no per-message handler allocation, future, queue or thread handoff. The
standard handler retains its existing bounded queue and acquisition behaviour.

## Application composition

For custom serving stores or transports, the application can assemble groups directly:

```java
NodeConfig nodeConfig = NodeConfig.port(0);
// The host and its applications own merge policy; the node replicates what the host publishes.
NodeServer<MyValue> node = new NodeServer<>(
    RelayHost.open(lattice, nodeStore, nodeContext), nodeConfig);

LatticePropagatorConfig groupConfig = LatticePropagatorConfig.create();
LatticePropagator publicGroup = new LatticePropagator(servingStore, groupConfig);
publicGroup.setPublicationFilter(publicProjection);
publicGroup.setTransportKeyPair(transportKey);
publicGroup.setApplicationMessageHandler(extensionHandler);

node.addPropagator(publicGroup);
LatticeListener transport = new LatticeListener(nodeConfig);
transport.registerPropagator(publicGroup);
transport.setSelector(connection -> publicGroup);
node.launch();
transport.launch();

// Shutdown (see SHUTDOWN.md): saves, stops accepting, then closes the node, transport, host and store
try (nodeStore; var host = node.getHost(); transport; node) {
    host.checkpoint();
    transport.stopAccepting();
}
```

`NodeConfig` contains authoritative persistence, standard-listener and application
advertisement settings. Passing it to `NodeServer` does not create a listener;
the application supplies it independently to `LatticeListener`.
`LatticePropagatorConfig` contains one group's route,
queue, acquisition and publication limits. `NodeServer.addPropagator` copies
neither object and does not copy keys, filters or handlers into the group. An
application with several groups retains their references and selects the
intended group explicitly for pulls and connection assignment.

Both configurations are CVM maps; the Java classes are typed views of them.
`LatticePropagatorConfig.from(NodeConfig)` reads the node's map as a group's, which
is how the DLFS server and `P2PNode` let one config section carry both. A key is then
read by every component that reads that name: `maxConnections` caps the listener's
sockets and also sets when each group sweeps its per-connection statistics. New
composition gives the node and each group a map of its own.

## Connection capabilities

Connection handling has four steps.

1. A physical socket exists.
2. The application assigns an inbound socket to one publication group.
3. A valid challenge response establishes the remote transport key.
4. The group may use the verified connection as an outbound route.

Even a compromised node can answer a challenge correctly. Route admission
never substitutes for [validation on receipt](../../convex-core/docs/LATTICE_APPLICATIONS.md#validation-on-receipt).

Inbound assignment does not authenticate the remote. It only selects which
bounded endpoint may handle public protocol messages. By default an unverified connection
may submit a complete lattice value; it cannot trigger missing-cell acquisition.

An assigned connection can later be upgraded:

```text
physical inbound socket
        |
        +-- application selector --> one propagator group
        |
        +-- valid challenge response for the expected key and audience
                    |
                    v
          authenticated connection
                    |
                    +-- updates allowed or explicit upgrade --> outbound route
```

A group holds one upgraded route per key. When another connection proves a key whose
route is live, the group pings that route: if it answers within the five-second
admission deadline it is kept and the new connection is closed; otherwise the new
connection replaces it. A route that still works is not taken over, and a node that
reconnects over a socket that has silently died regains its route within that deadline.

Manager-owned outbound connections follow their own admission path:

```text
bounded desired-peer intent
        -> dialed socket in limbo
        -> valid challenge response for the expected key
        -> admitted manager-owned route
```

A node known only by its endpoint, named with `connectPeer(URI)`, is challenged for
no particular key, then again naming the key it proved. The key becomes explicit
intent at that endpoint, so reconnections challenge for that key. The caller still
needs an independent reason to associate the key with the intended node. Over
`tls://` the certificate vouches for the host name first.
A node that cannot be reached or proves no key gets three attempts,
with the usual retry backoff, then the caller's future fails, so a service that needs
its peers in order to start fails promptly rather than waiting on one that is not
there.

Operators name peers the same way wherever a peer is named: `tcp://host:port`,
`tls://host:port`, `host:port` (a missing port is the default peer port), `did:web` or
`did:key`, optionally beside an expected
key (`<key>@<peer>`, or `{key, url}` in configuration). `PeerResolver.parse` checks a
name without network access, and `PeerResolver.resolve` turns it into a target. A
transport name is dialled as written. A DID is resolved through the shared
`DIDResolver`, which fetches a `did:web` document over HTTPS: the peer must prove a key
the document lists under `authentication`, and is dialled at the endpoints of its
`ConvexLatticeNode` services ([CAD043](https://docs.convex.world/docs/cad/did)). A
`did:key`, or a document without those services, is located by key in the node's
records, which a node that keeps them supplies to its resolver; without a record the
name fails as having no known address. An expected key narrows the target to that key.

What an operator relies on depends on how the peer is named. A `tcp://` address proves
nothing about who answers: the peer is admitted under whatever key it proves. Over
`tls://` the JVM trust store vouches for the host name first. An expected key is the
operator's own copy, and the address only locates it. A `did:web` rests on whoever
controls the domain's web server and certificate, who can name any key; an expected key
beside it guards against a compromised domain. A `did:key` names the key itself, and
its address comes from a node record the key holder signed. The resolver resolves
whichever DIDs it is asked for, bounding each fetch in size and time, so a caller that
resolves DIDs arriving from the network sets its own limits on how many and how often.

A peer resolved from its name is a `PeerTarget`: the keys it may prove, none meaning
any, and the endpoints to dial it at. `connectPeer(PeerTarget)` makes one bounded
attempt, dialling the endpoints in turn, each at least once and three times in all at
least, with the usual backoff. It challenges for the target's key when it names one;
otherwise it learns the node's key as above and admits it only if the target names no
keys or lists it. The admitted route is held: kept, safe from trimming, but never
redialled nor given an address from discovery. When it closes the peer is forgotten
and `whenDisconnected(key)` completes, and what happens next is the caller's; a caller
wanting the manager to reconnect by itself declares desired intent instead, and a peer
that already has it keeps it. Cancelling the attempt abandons it.

`LatticeNode.connectPeer(group, name)` resolves a peer name with the node's
`PeerResolver` and makes that one attempt. `LatticeNode.keepPeer` keeps a peer an
operator named: when it cannot be reached or its route goes, the name is resolved
again before the next attempt, after the usual backoff, so a moved endpoint or a
changed DID document is picked up and a key the document no longer lists is not
admitted again. A peer named by a transport URI without a key is held to the key it
first proved. A peer unreachable for a whole period, ten minutes by default, is given
up and reported; each lost route starts a new period.

A connection future reports an expected failure as a checked exception: a
`PeerConnectionException` when the name cannot be resolved or the peer reached, with
the network error as its cause, or its subtype `PeerRefusedException` when the peer is
reached but not admitted, because it fails the challenge (with the invalid reply's
exception in its cause chain, where it sent one), proves a key other than
the one expected, turns out to be this node, or the application refuses it. A wait or
attempt that is abandoned, because the manager closes or the peer is released,
removed or replaced, is cancelled. Misuse, such as an invalid argument or identifying
a peer without a key of one's own, fails with an unchecked exception, as a fault does,
so a caller can retry or report the checked failures and warn of anything else. A
kept peer is retried only on a `PeerConnectionException`, and stops with a warning on
a fault.

A group can challenge a node back when its signed challenge names the group's
transport key. A challenge naming no key or a different node's key grants
nothing. Until the remote proves its key, access decisions see an unverified
connection. A dialling node sends its first requests once its challenge is
answered, so a group whose policy refuses an unverified connection a read or a push
answers only when its challenge back has ended: proved, failed, or unanswered after
five seconds. The dialling node's requests are then judged by the key it proved. Any
other group answers at once, and the two directions complete independently.
The application can also explicitly request an authenticated return route with
`authenticateInboundRoute`, for example for direct messages.

Zero-trust connectivity is still useful. Public complete values can be checked
by the application lattice regardless of route authentication. Trust controls
route capability and partial-data acquisition; it never replaces signed lattice
authorisation.

## Group access policy

Each group has one `LatticeGroupPolicy`. It can decide to authenticate a reader
without automatically sending it every update.

| Decision | When it applies |
| --- | --- |
| `shouldAuthenticate(claimedKey)` | Whether to challenge an inbound claimant back. The key is still unproved. |
| `allowsRead(key)` | Each path query and hash request, including requests on connections this node opened. |
| `allowsUpdates(key)` | Automatic return-route creation after proof and each outgoing root announcement or delta sequence, including its data chunks. |
| `allowsPush(key)` | Before acquiring or persisting an incoming push, including data sent ahead of it, and again before merge. |

The last three decisions receive the proved transport key, or `null` for an
unverified connection. Route eligibility still applies. Permitting updates
does not grant reads. A replica that needs to fetch missing cells needs read
access too. Denying reads alone still permits data in allowed broadcasts.

| Starting policy | Challenge back | Read | Send updates to eligible routes | Accept pushes |
| --- | --- | --- | --- | --- |
| `DEFAULT` | No | Yes | Yes | Yes |
| `PUBLIC` | Yes | Yes | Yes | Yes |
| `READ_ONLY` | No | Yes | Yes | No |
| `CLOSED` | No | No | No | No |
| `members(predicate)` | Matching claimants | Proven members | Proven members | Proven members |

Each `with…` method replaces one decision and returns a new policy. For example,
to let selected nodes read a projected view on demand, configure a transport
identity and supply a dedicated store and a current set of reader keys.

```java
var policy = LatticeGroupPolicy.members(readers::contains)
    .withUpdates(key -> false)
    .withPush(key -> false);
var group = network.createPropagator(viewStore, config, projection, policy);
network.serveAllInbound(group);
```

The group consults the current rules on existing connections. Callbacks can run
concurrently and must be quick and non-blocking. A failure denies that operation
and reports a group failure. A refused read returns `:TRUST`. Replacing the
policy does not recall queued messages, cancel work already admitted or create
new routes. To start automatic updates to a previously unupgraded reader,
reconnect or explicitly upgrade its authenticated connection.

`setInboundAuthenticationListener` reports each inbound connection whose node has
proved its key, before it becomes a route and before the node is answered. It lets an
application see who asks to connect, including nodes its policy then refuses.

The deprecated `setChallengerAdmission` replaces just the authentication rule.
`setPolicy` replaces all rules. These decisions govern the standard lattice
protocol. Application messages and explicit point sends remain the service's
responsibility. Transport encryption is separate from access policy.

### Who may push

Push admission applies to connections opened by either side. The default allows
any sender subject to the usual protocol checks and application merge rules.

```java
// Serve a published view and refuse all pushes.
publicGroup.setPolicy(LatticeGroupPolicy.READ_ONLY);

// Accept pushes from keys currently authorised for a particular node DID.
replicaGroup.setPolicy(LatticeGroupPolicy.DEFAULT.withPush(
    key -> authorizer.safeAuthorises(nodeDID, key)));
```

A service can supply its own push predicate directly with other rules at their defaults,
for example `group.setPolicy(expectedKey::equals)`. Use a current authenticated
`DIDKeyAuthorizer` snapshot for DID checks. Refresh it outside the dispatcher
when bindings change. The callback must be fast and may run more than once.
See [CAD043](https://docs.convex.world/docs/cad/did) for node identities.

A policy change applies to existing connections. A refused confirmed push
returns `:TRUST` and counts towards the group's consecutive rejection limit.
An optimistic push gets no reply. A callback failure refuses the push, reports
a local failure through `nextFailure()` and leaves the sender's rejection count
unchanged. Restore the default with `group.setPolicy(LatticeGroupPolicy.DEFAULT)`.

`READ_ONLY` describes incoming pushes only. Queries, hash requests, outgoing
updates, explicit pulls and trusted `DATA` staging retain their usual behaviour.
The policy grants no confidentiality. A group can retain cells already staged
or acquired when permission changes. Applications still decide which data to
merge and verify its owners independently of the sender.

## Inbound pipeline

Once the listener assigns a socket, all work belongs to that group:

1. The Netty event loop offers the message to the group's bounded queue. A
   connection stops reading when it reaches its share or the group limit.
   The dispatcher rotates between connections, preserving each one's order.
   A reply to one of this node's own requests completes as it arrives and
   never enters the queue.
2. The endpoint decodes the message against the group's serving store only when
   the connection is trusted; unverified values must already be complete.
3. Protocol handlers deal with queries, values, DATA, challenges and application
   extensions.
4. The group checks push admission before acquiring missing cells or persisting
   a pushed value in its serving store.
5. The endpoint checks the current policy again before giving only
   `(path, completeValue)` to `NodeServer`.
6. `NodeServer` hands the value to its host, whose applications take what they
   want from it under their own lattices, then publishes the host root to the
   node store. The applications decide which values they want.
7. The node schedules a non-blocking update for every attached group.

After a normal disconnect, already admitted frames still count against the
group limits until dispatched. The group finishes complete lattice pushes
and their trusted DATA frames in order, discards queued requests and starts
no new acquisitions on that socket. The group evicts queued work when it
closes a faulting connection. See [shutdown](SHUTDOWN.md) for delivery limits.

`DATA` only materialises independently addressable cells in the selected serving
store. It never merges a lattice root. `DATA_REQUEST` is scoped to the same
store. Groups sharing a store also share its hash-addressable contents.
A peer may also send `DATA_REQUEST` over a route this node opened to it. The
connection manager serves at most `maxDataRequests` of those at once, 16 by
default, off the network thread. One route may hold a quarter of them, and at
least one, so a single peer cannot crowd out the rest. A request beyond either
limit makes its route stop reading until a permit frees, and is answered with
`:LOAD` only if none frees within 8 seconds. Values and other messages a peer
sends over such a route enter the group's queue as they do on an inbound
connection, and wait for room in the same way, but are offered by a worker of the
client ingress rather than the event loop ([BACKPRESSURE.md](BACKPRESSURE.md#connections-a-node-opens)).

The correlated response to `LATTICE_VALUE` confirms delivery to the host and
logical root publication. It does not wait for every propagator group to
materialise or broadcast its view.

## Replicating a root or a path

[CAD036](https://docs.convex.world/docs/cad/lattice_node) uses the same
path convention for pulls and pushes. The empty path `[]` addresses the
root. A path such as `[:mail did]` addresses one subtree. Queries read the
propagation group's announced view. The receiving application controls what
it accepts at either scope.

| Operation | How to use it |
| --- | --- |
| Pull once | `LatticeTransfer.pullPath(peer, store, path)` acquires the value into a caller-supplied store. `group.pullPath(peer, path)` uses the group's store. `node.pullPath(group, peer, path)` also delivers it to the host, syncs and reads the local result. |
| Pull from a peer that connected to you | `node.pullInboundPath(group, peerKey, path)` uses the group's upgraded inbound connection for the query and any missing data. The group must accept pushes from that key and the peer must allow reads. The result goes through the same host merge and sync as `node.pullPath`. |
| Push once | `group.pushPath(peer, path)` or `node.pushPath(group, peer, path)` sends the announced value at the same path. `LatticeTransfer.pushPath(peer, value, path)` sends a caller-supplied value that fits in one message. |
| Keep a group view current | The propagator broadcasts changes to its projected root and can periodically reannounce it. |
| Keep one path current | An application can send successive path updates and pull the current value after a gap. A single query does not register a remote subscription or narrow the group's broadcasts. |

For example, a `NodeServer` can pull one mailbox or send its published
version of that mailbox. Each call stands alone. Use
`node.pull(group, peer)` and `node.push(group, peer)` for the whole view.

```java
var local = node.pullPath(group, peer, Mail.KEY_MAIL, did);
var result = node.pushPath(group, peer, Mail.KEY_MAIL, did);
```

A push takes one snapshot of the group's latest announced view. Publication is
asynchronous, so use `group.whenAnnounced(predicate)` if a particular change
must be visible first. An absent or nil value returns a local `:MISSING` and
sends nothing. Replicate a deletion using the application's tombstone.

The caller chooses the recipient of an explicit push. It works with automatic
updates disabled. The receiver still checks `allowsPush` and applies its usual
merge rules. For a value larger than one message, use a group-managed peer.
The receiver must have authenticated the sender on that connection and needs
read access to fetch any missing cells over it. The future completes with the
result of the confirmed request.

With a plain client and no local node, an application can acquire the complete
value with `LatticeTransfer.pullPath(peer, store, Mail.KEY_MAIL, did)` and
choose what to do with it. The future returns null for an absent value and
fails on refusal. A path selects what to transfer. Use separate group views
and stores to control what a reader may retrieve.

In [NodeServerTest](../src/test/java/convex/node/NodeServerTest.java),
`testRepeatedPathPushAndCatchUpPull` sends two updates to one nested path.
After the connection closes, the source advances again. The receiver pulls
that path on a new connection and catches up while retaining its own sibling
value. The application selects the updates explicitly. See also
[UpgradedInboundRouteBroadcastTest](../src/test/java/convex/node/UpgradedInboundRouteBroadcastTest.java)
for automatic group broadcasts back to the peer that dialled in.

This replicates current state. Intermediate updates may coalesce. A consumer
that needs every event requires a data structure that retains them. For
signed state, replicate the complete signed slot even when the application
only observes one field. See the proposed
[interest and observation model](../../convex-core/docs/LATTICE_APPLICATIONS.md#intended-lifecycle-interests-and-observation).

## Publication pipeline

Each group receives the host's published snapshots independently and merges
nothing. Its worker:

1. applies the publication projection;
2. announces the result into the group's serving store;
3. updates the group's queryable announced cursor; and
4. sends a bounded delta to its routes; its periodic root announcement covers any
   that is lost.

The update queue may coalesce consecutive monotonic snapshots. The latest value
must converge; there is no requirement for one network frame per application
action. `whenAnnounced(condition)` is the deterministic signal for callers that
need to wait until a group serves a state: it completes once an announced value
satisfies the condition and that value's broadcast is queued. See
[persistence](PERSISTENCE.md#waiting-in-tests-and-applications).

A propagator never writes a store root. Its store is a serving and novelty
boundary; launch seeds each one from the host's current root.

## Lifecycle and failure isolation

`NodeServer.launch()` performs these phases:

1. install and freeze the node's publication policy on the host;
2. publish the host's current root (restore, if any, happened when the host was
   assembled);
3. offer that value to each attached group independently;
4. start every group independently;
5. start node persistence maintenance.

The application opens its transport only after `NodeServer.launch()` has made
the attached endpoints ready. A transport failure does not change host state;
the application decides whether to retry, replace the transport or close the
complete composition.

There is no implicit/default group. A group that fails to materialise, start or
receive a notification is logged and isolated; it cannot fail node publication
or prevent another group from progressing.

Applications can inspect `propagator.getStatus()` for lifecycle, failure count
and the most recent contained failure. `propagator.nextFailure()` returns a
one-shot future for the next failure, allowing supervision without polling or
coupling recovery policy to `NodeServer`. A running group may report prior or
intermittent failures; `Status.isOperational()` describes lifecycle, while
`Status.hasFailures()` describes observed degradation.

Shutdown runs in the opposite order; [shutdown](SHUTDOWN.md) gives the full
sequence. Each group's cleanup is independent, and endpoint cleanup continues
after a timed-out acquisition, so one stuck resource does not suppress the
remaining steps.

Store failures while the node runs are surfaced by `NodeServer` and host sync;
saving failures by the host's `checkpoint()` or `flush()`. Listener failures are
surfaced independently to the application that owns the transport.

A received value that fails to merge, or a message whose handling fails with an
`Error`, is logged as a peer logs a failed request
([failure containment](../../convex-core/docs/CONSENSUS.md#failure-containment)): at
debug, except that the first out-of-memory failure and the first probable defect
of each node, and of each group's message handling, warn.

### Removing a group while the node runs

Remove a group from every application-owned listener, then remove it from the
node:

```java
transport.unregisterPropagator(group); // repeat for each listener serving it
node.removePropagator(group);
```

`unregisterPropagator` revokes future assignment to that group and closes its
already assigned sockets on this listener. The listener, its other connections
and the group itself remain live. A selector that still returns the unregistered
group is rejected; update the application's routing policy to select remaining
groups or deny new connections. Existing sockets are never reassigned.

`removePropagator` removes the group from node notifications and explicit pull
APIs, drains accepted protocol and publication work, and closes inbound sockets
and outbound routes. Accepted work may still reach the host during the drain. The node and other groups keep running, and a later node launch does not
restart the removed group. Outstanding pulls that finish after removal are
rejected before merge. Both removal methods return `false` when the group
is already absent. Node removal also works before first launch or after shutdown.

Removal is a blocking lifecycle operation: call it from application management
code, outside the group's message handlers and publication callbacks. Shutdown
failures remain isolated and observable through the group's `getStatus()` and
`nextFailure()` APIs. Caller-owned stores remain open and retain their contents;
removal does not erase local data or revoke copies already held by remote peers.

Calling `group.close()` directly stops its resources but leaves it attached to
the node; use `node.removePropagator(group)` for permanent removal from that
node's lifecycle. Adding groups, registering them with listeners and configuring
filters still precede first launch/attachment as described above; these removal
operations do not introduce runtime group creation or subscription negotiation.

## Naming

- **desired**: retained bounded candidate or explicit intent for a route to an identity.
- **held**: an explicit route admitted from a resolved peer target, kept while it
  lasts and never redialled.
- **pending**: a manager-owned socket exists but admission is incomplete.
- **assigned**: application policy selected one group for an inbound socket.
- **trusted**: the route passed a live challenge for the expected transport key
  or the key presented by a node known only by its endpoint. This term describes
  [connection capabilities](#connection-capabilities) only.
- **upgraded**: an assigned inbound socket is also installed as an authenticated
  outbound route.
- **owner-authorised**: signed application data passed lattice validation; this
  is independent of every transport term above.

## Watching authenticated routes

Each propagation group can expose its authenticated routes as an experimental
read-only lattice component. It lives in memory for the connection manager's
lifetime, outside the application root. Nothing in the view is persisted,
replicated or used to decide which peers to dial.

```java
var manager = group.getConnectionManager();
var routes = manager.routes();
var dirty = new AtomicBoolean(true);
var watch = routes.watch((before, after) -> dirty.set(true));
```

Register before the first read. On the consumer thread, clear the flag with
`dirty.getAndSet(false)` before reading `routes.value()`. Use `routes.snapshot()`
to keep a fixed view. Close the watch when the consumer stops. Callbacks run
on the updating thread, so keep them short.

Each key is a node public key. Both flags describe who opened the connection.

```clojure
{<node-key> {:inbound true :outbound false}}
```

Here the remote node opened a connection that the group authenticated and
upgraded. The local node can send over it. Both flags can be true. Keys with
no authenticated route are absent, even if configured, pending verification
or listed in discovery.

The first binding samples current routes. While running, the manager updates
the view on maintenance passes and clears it on shutdown. Changes between
passes can coalesce. Replacing a socket with the same direction and key
leaves the view unchanged. Use `getAuthenticatedRouteKeys()` for a fresh
check and `trySendAuthenticated` for an actual send. A route can disappear
after any read. Its presence grants no application permissions.

## Live peer selection

A discovered node is a candidate only while it advertises a supported transport
to dial; `maxDesiredPeers` bounds candidates (default 256). Explicit
`connectPeer`/`addPeer` intent is not counted and is never refused for capacity,
and inbound route upgrades do not depend on it. The independent soft targets
`ambientPeers` and `activePeers` default to 16 each. Maintenance retains healthy
ambient incumbents, samples replacements, and prioritises the most recently used
active peers for two minutes. Explicit `connectPeer`/`addPeer` intent survives
discovery metadata updates and may exceed these targets until `removePeer`, or until
`releasePeer` withdraws it. A peer named with an address is dialled only there:
discovery supplies the address only of a peer named by key alone. `releasePeer`
closes the route this node opened, keeps any route
the peer opened, and leaves the peer a candidate only if discovery lists it.
`releasePeer(key, true)` instead keeps a route this node holds to the peer, which
becomes an ordinary candidate filling an ambient slot like any other route; a peer
with nothing to dial, such as one held from its target or known only by an
operator-supplied address, is redialled only once discovery lists it.
`whenAmbientTargetMet` completes once routes to peers that are not explicit fill the
ambient target, and number at least one, which is when an application can release
peers it used as seeds. `whenStarved` completes once the ambient target is unmet and no
believed-good candidate is left to dial: no attempt is in flight, and every candidate
without a route has failed since it was last reached. Failing candidates are still
retried; this is when an application can turn to a source of last resort, such as its
seeds. `whenIsolated` completes once a maintenance pass finds no authenticated route in
either direction, or at once when there is none.
Pending socket opens and identity challenges reserve slots, with at most four
automatic attempts outstanding, attempts to reach a node known only by its endpoint
among them. Each attempt runs independently of maintenance.

`markActive` records useful directed traffic. `withPeer` protects an asynchronous
operation from trimming and can optionally record activity. Application pulls and
authenticated point-message routes use these hooks; background bootstrap, broadcast
gossip and PING traffic do not earn priority.

The targets count only routes this node opens. A peer reached only through an
authenticated inbound route takes no ambient or active slot and is not dialled unless
the application connects to it by name, so
peers that connect in cannot displace the ones this node chose. Inbound physical
sockets remain owned by their listener/endpoint, so soft targets are not an
aggregate socket limit.

Maintenance runs every second, but normal propagation supplies the heartbeat and
healthy ambient peers are not periodically rotated. Each end also announces its
root to every route every `rootAnnouncementInterval` (30 seconds by default, set
per group), changed or not. A peer whose copy differs fetches the cells it lacks,
which recovers missed deltas, and the traffic keeps NATs and load balancers from
dropping a quiet route. A live route is probed only after `keepAlive` (by default
two of the group's announcement intervals, 60 seconds) without decoded incoming
traffic, with a further 30-second grace period, so a healthy route is never probed
and a silent one is retired within 90 seconds by default. Keep `keepAlive` above
the interval the group's peers announce at, or probes race their announcements.
Nodes without a route are never probed. An interval of zero turns announcements
off: a peer that missed a delta, or connected after the last change, then receives
the group's state only with its next change unless it pulls, and quiet routes stay
open only through the peers' own announcements. A service can announce whenever
it chooses with `announceRoot()`, which is what the timer calls; an announcement
made that way restarts the interval.
Any incoming traffic cancels the liveness check; a late or failed probe request
cannot evict a peer that has resumed propagation or shorten that grace period.
New identity challenges use a separate five-second admission deadline.
Known-closed sockets immediately free a slot for another candidate, independently
of the failed peer's jittered retry backoff. A probe result is tied to its exact
route and cannot retire a replacement. Failed inbound routes are retired through
the owning endpoint, allowing NAT leaves to reconnect. Trimming healthy excess
routes never closes listener-owned sockets.

## Extension rule

Application protocols belong in application wrappers. Use the group policy,
publication filter, post-merge listener, extension-message handler and authenticated
route APIs. Do not add application paths, record parsers, discovery side effects
or connection policy to `NodeServer`.
