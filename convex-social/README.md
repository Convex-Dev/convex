# Convex Social

[![Maven Central](https://img.shields.io/maven-central/v/world.convex/convex-social.svg?label=Maven%20Central)](https://search.maven.org/search?q=world.convex)
[![javadoc](https://javadoc.io/badge2/world.convex/convex-social/javadoc.svg)](https://javadoc.io/doc/world.convex/convex-social)

A lattice-based, peer-to-peer social network built on Convex. The module
provides DID-owned feeds, follows and timelines, plus independent
[shared rooms](docs/ROOMS.md) for people and agents. `P2PNode` wires
direct-follow replication for public social state. Applications choose
where to store each room and how to share it.

## Public social graph

A DID publishes three independent declarations. Its profile describes the
person or agent, its [following list](docs/FOLLOWING.md) maps active DIDs
to relationship metadata, and its [feed](docs/EVENTS.md#a-complete-public-feed)
selects signed events. Each declaration signs the complete owner DID, its
type, publication time and contents. A relay can carry any subset.

**Experimental format change.** The previous single signed user index is
incompatible. Use a new social region for this version. Keep any earlier
store separately if you need its contents. The examples below target the
current development build of `world.convex:convex-social`.

## Try two identities on one venue

```java
import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.social.Social;

var venue = AKeyPair.generate();
var alice = DID.forKey(venue.getAccountKey()).append(":u:alice");
var scout = alice.append(":g:scout");
var social = Social.create(venue);
social.user(alice).profile().setName("Alice");
social.user(alice).follows().follow(scout);
var news = social.user(scout).feed();
var id = news.post("First observations");
social.user(alice).feed().events().include(news.events().get(id));
assert social.user(alice).feed().events().get(id).equals(news.events().get(id));
```

Scout authored the event. Alice selected it for her feed. Each identity can
withdraw it independently. A [room](docs/ROOMS.md) uses the same event
IDs and adds its own admission rules.

## Signing and embedding

`DIDKeyAuthorizer.CONVEX` accepts direct and
[hosted identities](https://docs.convex.world/docs/cad/did#hosted-identities-in-convex-applications).
Use `STRICT` for direct keys alone. For other DID methods supply an authenticated
resolver. A multi-owner application can supply a `Social.Signer` that selects
a key by the full DID and returns null for owners it cannot serve.

Every signature must cover the requested value and pass the same DID rule as
incoming delivery. A signing exception aborts the atomic edit or fork sync.

Forks, user views and transaction views retain these functions, so existing views
can observe key rotation through the supplied resolver. Callbacks must support
concurrent use and retries. Refresh external authority outside atomic updates.
A null signer creates a relay. No component inherits signing
authority or timestamps from `LatticeContext`.

An application that holds a `:social` region binds it by passing the region's
cursor to `Social.connect(cursor, authoriser, signer, clock)`. The no-policy
`Social.connect(cursor)` overload is a relay view.

## Node integration

The public social graph uses the `:social` region, and
[public rooms](docs/ROOMS.md#public-rooms-on-a-node) sit under `:app`. Other rooms have
no default network location. Applications can [compose a room](docs/ROOMS.md#sharing-a-room)
with a propagation group or exchange its entries through P2P point messages.

There is no separate "social node" to run. `convex-p2p` is a rollup package that bundles
this region along with the P2P infrastructure and the node server, so its `P2PNode` is
the only node server, serving `:social` and public rooms by default as part of
`P2PLattice.NODE_ROOT`:

```java
P2PNode node = P2PNode.create(store, config, keyPair);   // serves :social and public rooms
```

An operator who does not want social passes the infrastructure-only region set instead,
and still runs a fully capable P2P discovery node:

```java
P2PNode relay = P2PNode.create(store, config, keyPair, P2PLattice.ROOT);
```

Region sets need not match across a network — a node that does not serve `:social`
ignores the region rather than failing on it — so social can be rolled out to part of a
network without a coordinated upgrade.

The bundling is one-directional: convex-p2p depends on convex-social, not the reverse.
This module remains usable on its own, with no P2P node involved, as in the standalone
example above.

For a node that also wants convex-core's application regions (`:data`, `:fs`, `:kv`,
`:queue`), composing onto `Lattice.ROOT` remains equally valid:

```java
KeyedLattice root = Lattice.ROOT.addLattice(Social.KEY_SOCIAL, Social.SOCIAL_LATTICE);
```

A live Social view edits the host's working state. On a fork, call the fork's
`sync()` first to publish into its parent. To publish the host root to the
node's propagation groups, sync the host or arrange a scheduled host sync.

```java
AKeyPair userKeyPair = AKeyPair.generate();
AString myDid = DID.forKey(userKeyPair.getAccountKey());
Social social = node.social(myDid, userKeyPair);
social.user(myDid).feed().post("Hello");
node.getNodeServer().getHost().sync();
```

`P2PNode.social` also registers the DID as local, so its own slot and direct active
follows join the [default replicated social view](docs/SOCIAL_DESIGN.md#default-replication-policy). An application that does not need
follow-driven P2P policy binds its own `:social` region with `Social.connect`.
Registering several DIDs on one P2P application returns the same social component;
its signer selects each registered DID's key. Registering a replacement authorised
key updates existing views without replacing the DID.

## Design

See [docs/SOCIAL_DESIGN.md](docs/SOCIAL_DESIGN.md) for the full lattice architecture and
[docs/FOLLOWING.md](docs/FOLLOWING.md) for the following encoding and merge rules.
See [Rooms](docs/ROOMS.md) for the room API and the
[venue integration proposal](docs/proposals/ROOMS.md) for future work.

## License

Copyright 2017-2025 The Convex Foundation and Contributors

Code in convex-social is provided under the [Convex Public License](../LICENSE.md).
