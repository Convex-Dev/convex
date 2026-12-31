# Social Lattice Design

Convex Social is a public, lattice-native application region hosted by
`convex-p2p`. Social identities are canonical base DIDs. The Ed25519 key in a
`SignedData` value is an authentication method for that DID, not the user's
durable identifier, and it is independent of the node's P2P transport key.

[CAD024](https://docs.convex.world/docs/cad/data_lattice) governs lattice composition.
[CAD043](https://docs.convex.world/docs/cad/did),
[CAD038](https://docs.convex.world/docs/cad/lattice_auth) and
[CAD004](https://docs.convex.world/docs/cad/accounts) govern DID resolution,
owner authorisation and key rotation.

## Root shape

```text
:social
  <owner-did> -> SignedData<SocialValue>

SocialValue
  :feed      -> IndexLattice<post-key, LWW post>
  :profile   -> LWW profile
  :following -> stamped LWP following section
```

Only canonical base DIDs are accepted as social owners. The signed
`:social` aggregate omits its owner DID, so this region requires a direct
key for `did:key` owners. Use [signed events](EVENTS.md) for hosted agents.
Indirect DIDs such as `did:convex` and `did:web` require an
explicit, fail-closed `DIDKeyAuthorizer`; they are never admitted through the
generic compatibility fallback.

`DIDKeyAuthorizer` is the shared key-validation infrastructure. It supports:

- direct and hosted `did:key` identities by default, or direct keys alone
  with `DIDKeyAuthorizer.STRICT`
- numeric `did:convex` against a pinned Convex state and selected names with
  `DIDKeyAuthorizer.forState(state, names)`;
- application-supplied bindings for `did:web` and other indirect DIDs;
- bounded caching of resolved snapshot bindings.

For a DID document, resolve and authenticate it outside merge, check the
subject and use `DIDDocuments.authenticationKeys` to obtain the keys for
the authority snapshot. An `alsoKnownAs` alias alone grants no signing
authority. For a mutable name, check continuity of the underlying subject
when refreshing the snapshot.

A `did:key` identity cannot rotate: losing the private key means creating a new
social user. Use `did:convex` or `did:web` when key rotation is required.

## Signed structural merge

Each owner has one signed social value, but that value is not a whole-value LWW
register. Feed, profile and following merge independently. Concurrent edits from
separate authorised devices therefore merge structurally. User drafts and
collection forks use the same per-user reconciliation function. An explicit
owner-aware signer signs a combined value when neither input envelope covers
it. During incoming delivery a relay without that authority keeps the established envelope.
During fork publication an unavailable signature raises `MergeConflictException`
and leaves both the fork and its destination unchanged.

The following encoding and merge rules are specified in
[FOLLOWING.md](FOLLOWING.md).

New post keys contain an eight-byte big-endian timestamp followed by eight random
bytes. Distinct devices can post at the same millisecond without allocating the
same key. Identity and record time are selected once per post operation, before
the atomic update, and retained on retries. Existing eight-byte timestamp-only
keys remain readable, including reply references and timelines. Explicit salted
keys can be constructed with `SocialPost.createKey(timestamp, salt)`.

Merge guards the container shapes of sections it examines. Unfamiliar sections
are retained as opaque values; unknown fields are carried without interpretation.
An incompatible incoming section does not replace an established section, and
other compatible sections can still advance. Signature and DID authorisation
checks remain mandatory. Domain readers throw when a value they examine has an
incompatible type; accepting an envelope does not guarantee every domain reader
can interpret its contents.

## Reading domain state

Data accessors return the stored value, or `null` when it is absent. A stored empty
collection remains an empty collection. Readers do not manufacture defaults,
coerce incompatible fields, or change storage. `feed.count()` returns zero for an
absent feed, and `follows.isFollowing(did)` returns false for an absent record.
An existing follow record must contain a boolean `:active` flag.

Timeline construction excludes explicit tombstones but throws on incompatible
keys or post values that it examines. Follow-set construction similarly rejects
incompatible records and target DIDs. Applications using untrusted or unfamiliar
state must handle these exceptions at their own boundary; the helpers do not
silently return partial results. Absent individual feeds and follow sections
contribute no entries to an explicitly requested aggregation.

Writes can initialise missing containers, but incompatible containers or records
are not replaced with empty ones. Failed edits leave the signed state unchanged.
These domain checks do not change the relay merge's treatment of opaque sections.

## Timeline ordering

Timestamp ties for revisions of the same record still prefer the established
value. Salting distinguishes post identities; it does not change revision ordering.

Timelines use descending `(postKey, author DID)` order, comparing key bytes in the
same order as the feed index. Continue a page with its last entry's `position()`:

```java
var first = SocialHelpers.buildTimeline(feeds, null, 20);
if (!first.isEmpty()) {
    var next = SocialHelpers.buildTimeline(feeds, first.getLast().position(), 20);
}
```

The exclusive bound includes the full key and author, so simultaneous posts and
identical keys belonging to different authors are not skipped or repeated.
`new TimelinePosition(keyOrPrefix)` omits the author and excludes the whole key
or prefix group. `TimelinePosition.atTimestamp(time)` supplies the eight-byte
timestamp prefix; the existing timestamp overload keeps this coarse behaviour
(zero means unbounded). A bound need not identify an existing entry. Reusing the
same immutable feeds gives stable pagination; changing feeds between requests
does not imply snapshot isolation.

Each feed uses `Index.seek` to locate the bound directly, then the timeline heap
merges entries below it. Continuing a deep page does not scan all newer posts.

## Default replication policy

A node wants the [public rooms](ROOMS.md#public-rooms-on-a-node) `R` it has joined.
For local social DIDs `L`, operator pins `P`, each local user's direct active
follows `F(u)`, and the authors `A(r)` of the latest 100 posts in each joined room,
the desired owner set is:

```text
desired = L union P union (union F(u) for u in L) union (union A(r) for r in R)
```

The expansion is deliberately one hop. The follows of a followed user or a room's
author do not recursively expand the set. Wanting a room's authors gives members
their names and lets a node that carries the room carry its people too. An owner
slot is one signed value, so it brings that author's whole public feed.

`P2PNode` applies this policy at both publication and inbound admission. On
peer admission it requests `:p2p`, `:id`, each joined room at
`[:app :social-rooms <room-id>]` and complete signed `[:social <desired-did>]`
owner slots. When the node comes to want something new, it requests that from every
peer it has connected to. An unsolicited owner or room outside the policy is excluded from
incoming merges and from the next projected publication. Projection leaves
previously acquired owners in the working root, and leaving a room drops it. See the
[P2P guide](../../convex-p2p/docs/DISCOVERY.md#fetching-a-publishers-data)
for the limits of a pull or publication filter.

Every admitted owner slot must:

1. be a complete value;
2. contain a signed social index, without requiring known schemas for every field;
3. have a valid Ed25519 signature;
4. use a signer authorised for the path DID.

The policy checks the current `DIDKeyAuthorizer` authority view and rejects the
value on failure. A remembered key cannot override rotation or revocation.
An authoriser may cache bindings for an immutable authenticated snapshot, refreshed
outside merge callbacks. Unfamiliar fields remain covered by the original signature.

## Network trust boundary

P2P data is public, so an operator may assign public inbound connections to a
served lattice view. Assignment is not authentication and does not make the socket
an outbound gossip route.

Unverified connections may submit only complete `LATTICE_VALUE` messages. They
cannot stage unsolicited `DATA` or trigger missing-cell acquisition. The complete
value is checked by path-aware admission before it is persisted or merged.
`DATA_REQUEST` responses remain correlated to the requesting connection and ID.

An inbound connection is upgraded to an authenticated outbound route only after:

- a valid signed NodeInfo establishes the claimed node key and the bounded desired
  peer policy admits it; and
- live challenge/response proves possession of that key.

The challenge has a cryptographically random nonce, the responder key as audience,
and the `convex-lattice-peer-v1` context. The response signs the same nonce, the
challenger key as audience, and the same context. Both signatures are verified.

`NodeConfig.maxConnections` bounds sockets accepted by the shared listener, while
`LatticePropagatorConfig.maxDesiredPeers` bounds configured plus discovery-driven
peer intent for each propagator group (both default to 256). Group message,
queue, acquisition and rejection limits provide the remaining generic resource
bounds.

## Current correctness coverage

Tests cover:

- `did:key`, pinned `did:convex`, and authenticated `did:web` authorisation;
- DID/key separation and rejection of a wrong social signer;
- disjoint follow edits, same-target LWW and follow-intent encoding;
- receiving and replaying remote owners leaves local signed intent unchanged;
- Alice, Bob and Carol with different direct-follow sets;
- Dave joining late through one rendezvous node without an inbound listener;
- authenticated reverse-route upgrade on the original full-duplex socket;
- rejection of forged complete social data from a public unverified connection;
- rejection of unsolicited `DATA` and incomplete unverified values;
- the desired-peer bound.

Network tests bind port `0` and wait on lifecycle or publication signals, never on
elapsed-time sleeps.
