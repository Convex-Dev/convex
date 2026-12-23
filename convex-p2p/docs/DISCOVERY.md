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
| Save privately | An application can retain a key, label and notes offline in its own private storage. Seeds and contact history affect dialing. |
| Recommend | A publisher can sign a reference to a node. Preserve the publisher's identity separately from the referenced key and the relay that supplied it. |
| Grant access | The service decides which operations and data the caller may use. It must enforce that decision on each request. |

## Reading and observing peers

The **node registry** holds first-party signed descriptions of nodes. A
**directory** would express a publisher's selections. Keep both separate
from private contacts and from currently usable routes. A discovery hub
can pass on records without recommending their subjects or offering to
relay point messages.

For a known key, `node.p2p(key).node().getNodeInfo()` and
`node.p2p(key).getIdentity()` read independent records. Either may be absent.
The identity is a user's claim. A user may operate several nodes, and names
and aliases can collide. Matching display names or advertised aliases do not
establish a binding to another identity.

An application that serves many agents may expose a single node record.
Discovering that node reveals no authoritative list of the agents it serves.
An agent's signed statement that it uses the node is evidence of the agent's
claim. The node still needs independent authority to act for that agent.
See [nodes and identities](../README.md#nodes-and-identities).

On a live view, `setIdentity` writes signed data into the host's working state.
On a draft, call `draft.sync()` to reconcile with its parent first. To publish
after a change, call `node.getNodeServer().getHost().sync()` or let the service's
scheduled host sync do so. Otherwise a later unrelated publication can be the
first time peers see the edit.

`P2PRegion` and `P2PIdentities` support component views and forks. The validated
NodeInfo index is internal. The public per-key getters expose maps, with no
public enumeration of parsed records or subscription covering both records and
routes. Owner verification covers the signed payload. Check application fields
before using them, especially identity metadata.

For the single propagation group assembled by `P2PNode`, an embedding can use
the following operations.

```java
var group = node.getNodeServer().getPropagators().get(0);
var next = group.nextAnnounce(); // take before reading to avoid missing a change
var links = group.getConnectionManager();
var connected = links.getAuthenticatedRouteKeys();
```

Refresh on announcement and periodically recheck routes. A route can close
without a lattice change. Announcements can coalesce. Include route keys
even when their node record is missing, and show learned nodes without routes.
For a particular condition, `group.whenAnnounced(predicate)` also checks the
latest announcement. Keep the predicate short and non-blocking.

## Fetching a publisher's data

The second experiment in `P2PDiscoveryTest` uses a test application at
`[:app <name>]` with a signed slot per publisher. It leaves the directory
format, audience and publication policy open. The hub serves two publishers'
records. A leaf using only the infrastructure root can fetch one complete
envelope into a separate local collection.

```java
var slots = OwnerMapLattice.create(LWWLattice.INSTANCE, (owner, key) -> key.equals(owner));
var local = new OwnedMap<>(slots, new Root<>());
var fetched = group.pullPath(remote, Keywords.APP, appName, publisher);
var accepted = fetched.thenApply(value -> local.mergeAt(value, publisher));
```

Here `remote` is the client returned by `connect`. The caller chooses the
publisher before the pull. The merge verifies the signature against that
publisher and preserves the winning envelope. Read the accepted slot from
`local`. An application must also validate its payload and bound what it accepts.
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

For two leaves to exchange point messages through the hub, they can declare
it with `pointsOfPresence(hubKey)` and the hub can enable `relayMessages()`
before launch. A declaration gives a routing hint. A successful `sendMessage`
or `sendPrivateMessage` means a first hop accepted the message. Applications
needing delivery confirmation must arrange an acknowledgement. See
[Points of Presence](POINTS_OF_PRESENCE.md).
