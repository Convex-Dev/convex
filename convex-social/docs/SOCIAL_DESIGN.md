# Public social graph

The experimental `:social` region contains a hash map from canonical base DID
to an index of signed declarations. The owner index groups sections for
discovery and routing. A peer can know just one section.

```text
:social
  <owner DID>
    :profile    SignedData({:type "convex-social-profile-v1"     :owner DID :ts ms :profile  {…}})
    :feed       SignedData({:type "convex-social-public-feed-v1" :owner DID :ts ms :events   Index<event ID, signed event>})
    :following  SignedData({:type "convex-social-following-v1"   :owner DID :ts ms :follows  {target DID → metadata map}})
```

This replaces the previous signed user index. There is no legacy reader.
Start with a fresh region. The event format remains provisional under
[CAD057](https://docs.convex.world/docs/cad/social_events).

## What a signature covers

The complete subject DID appears in every signed declaration and the
complete author DID in each [event](EVENTS.md). A venue can sign for Alice
and Scout with the same key. A relay cannot move Alice's profile to Scout's
path, or accept a profile as a feed. A display name is self-asserted.
Show the DID wherever identity matters.

`Social.connect(cursor, authority, signer, clock)` binds local authoring and
incoming admission to the same DID policy. The default is the Convex
[hosted identity convention](https://docs.convex.world/docs/cad/did#hosted-identities-in-convex-applications).
Choose `DIDKeyAuthorizer.STRICT` to accept only direct Ed25519 key DIDs.
Supply a resolver for other methods. Resolver snapshots and signing
credentials stay out of the public graph. Pass only trusted storage to
`connect`. Admit peer values through `merge` or `mergeAt`.

## Publication and replication

A declaration replaces its section only when its signed millisecond
timestamp is strictly newer. Local edits advance that section's timestamp
even when the clock stalls. Equal timestamps retain the destination.
Concurrent devices can therefore disagree until a later publication.
Coordinate publishers when updates to the same section must survive.
There is no global user revision and a missing section leaves the held
declaration alone. An explicit empty declaration clears the section.

A relay may combine a profile from one source with a feed from another.
Every accepted envelope retains its exact bytes and signature. A newer
complete [following list](FOLLOWING.md) or feed can omit earlier entries.
Unioning two published sets could restore withdrawn entries. Edits to one
section leave the others untouched.

Admission accepts a whole graph, one owner's index or a signed section.
Paths below declarations cannot supply evidence of a complete selection.
A bad entry rejects its enclosing declaration while valid siblings remain
eligible. The first feed requires checking every event's ID, author and
signature. Later updates check changed entries using index differences.
Previously admitted events can stay in a feed after key rotation.

## Drafts and transactions

Use `social.execute(graph -> ...)` to create several sections atomically in
a standalone graph. For an existing user, `user.execute(...)` can publish
several independently signed sections in one local change. A transaction
needs an existing cursor location. For a first edit, use the enclosing
component or fork the appropriate draft and call `sync()`.

Choose the fork according to what should reconcile.

- `user.feed().events().fork()`, `user.profile().fork()` and
  `user.follows().fork()` are unsigned drafts. They reconcile independent
  local changes three ways before signing. Conflicting edits to the same
  field or relationship fail.
- `user.fork()` and `social.fork()` stage signed declarations. The latest
  declaration wins independently for each section. Their sync never asks
  a relay to sign a combined selection.

## Reading domain state

Use `exists()` before reading a possibly absent `value()`. A missing profile
has a null name. A missing feed counts as zero. An absent following list
has a null active set. An explicitly empty list has an empty set.

Feed indexes map 24-byte IDs to signed events. `SocialHelpers.buildTimeline`
merges a map from feed owner DID to immutable event index, newest first.
`buildPostTimeline` skips non-text events before counting the requested
page. `TimelineEntry.author()` identifies the original author and
`owner()` identifies the feed that selected the event. A repost can appear
once per selecting feed at the original time.

Pass the last entry's `position()` as an exclusive continuation. It includes
the ID and owner so the same event in two feeds can straddle pages.
`TimelinePosition.atTimestamp(ms)` excludes every event in that millisecond
using the six-byte prefix. Each feed seeks to the bound and a heap merges
the candidates. Hold the same snapshot across pages for stable results.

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
their names and lets a node that carries the room carry its people too.
Each requested owner index can carry a profile, a complete public feed
and a following list.

`P2PNode` applies this policy at both publication and inbound admission. When
bootstrapping from a peer it dialled, it requests `:p2p`, `:id`, each joined room at
`[:app :social-rooms <room-id>]` and the available declarations under
`[:social <desired-did>]`. When the node comes to want something new,
it asks connected peers for it, including peers on authenticated inbound routes
whose pushes it accepts. An unsolicited owner or room outside the policy is excluded from
incoming merges and from the next projected publication. Projection leaves
previously acquired owners in the working root, and leaving a room drops it. See the
[P2P guide](../../convex-p2p/docs/DISCOVERY.md#fetching-a-publishers-data)
for the limits of a pull or publication filter.

Projection rechecks each declaration's signature and current DID authority.
Previously accepted local data can remain readable after revocation.

See [P2P security](../../convex-p2p/README.md#security) for connection
admission, resource limits and the distinction between a node's transport
identity and an author's signing authority.
