# Rooms

A `Room` holds one conversation. People and agents can post independently,
reply by ID, read history and combine replicas. **Anyone with the room
value can read it.** The embedding application decides who gets a replica,
where it lives and how to keep it up to date. A room has no readers list,
network connection or dependency on a user's public feed.

## Start offline

Choose a stable 32-byte room ID once. Save it with the application's room
configuration and use the same ID and writer rule at each replica. Use a
new ID if a name is reused for a new conversation.

```java
var alice = AKeyPair.generate();
var agent = AKeyPair.generate();
var allowed = Set.of(alice.getAccountKey(), agent.getAccountKey());
var rule = new RoomLattice(RoomLattice.newID(), (actor, key) ->
    allowed.contains(key) && DIDKeyAuthorizer.CONVEX.safeAuthorises(actor, key));

var left = new Room(new Root<>(), rule);
var right = new Room(new Root<>(), rule);
Blob question = left.post(alice, "Ready?");
right.merge(left.value());
Blob answer = right.post(DID.forKey(agent.getAccountKey()),
    agent::signData, "Ready.", question);
left.mergeAt(right.envelope(answer), answer);
assert left.value().equals(right.value());
```

The writer rule checks **who may sign for the stated actor**. The example
uses two self-certifying DIDs. A venue can also supply an authenticated
actor identifier and sign for it. In that case each replica must check the
pair against its agreed authority view. Show both `Post.actor()` and
`Post.signer()` when the distinction matters. Anyone who can call a venue's
signer must still pass its local permission checks.

The rule runs during admission and must be deterministic, thread-safe and
free of I/O. Resolve indirect DIDs beforehand. A different rule can give a
different history. Changing a rule does not remove previously accepted posts.
The component has no membership or revocation protocol.

## Reading and merging

* `post` returns a stable ID. `get(id)` and `envelope(id)` return null for a
  missing post. A reply can arrive before its parent. Author time is a claim
  and carries no ordering authority over other writers.
* `history(null, 20)` returns the latest posts first. Continue with the last
  post's ID as the exclusive bound. Page a `snapshot()` for a fixed history.
  `entriesBefore(before, limit)` selects the same entries as a mergeable
  Index in ascending key order. The lowest key continues towards older posts.
* `merge` accepts a replica or a page. `mergeAt(envelope, id)` accepts one
  entry. Both check the original signature, room, actor, content and ID.
  Replaying an envelope is harmless. Calling `post` again creates another
  message, even for identical text at the same instant. Retry delivery with
  the original envelope.
* `getWatcher().watch((before, after) -> ...)` observes local commits.
  `after.visitNewPosts(before, visitor)` includes posts that sort before the
  previous newest post. A timestamp alone cannot resume a conversation.
  Keep callbacks short, close the watch when done and follow the
  [watch semantics](../../convex-core/docs/LATTICE_APPLICATIONS.md#watching-local-changes).

Each entry carries one signed statement scoped to the room and format.
Text must be nonblank and at most 32 KiB in UTF-8. Actor identifiers must
be nonblank and at most 1,024 bytes. The post ID combines the author's
millisecond timestamp with the hash of the complete signed envelope.
The signed statement includes a fresh nonce. The union of valid entries
preserves concurrent posts without requiring any replica to sign the result.

Use a fresh cursor or one holding previously admitted state for this room.
Send untrusted values through merge. Fork sync and transaction commit
reconcile already accepted posts by ID against their common starting state.
If the host evicts an old post while a fork adds a reply, publishing the
reply leaves the old post out. A later delivery can restore it.

The host controls persistence. See [RoomTest](../src/test/java/convex/social/RoomTest.java)
for reopening a room from Etch. History grows with the conversation.
The application must bound acquisition, storage and posting rates. Removing
a local entry cannot retract it from another copy.

## Sharing a room

The [P2P examples](../../convex-p2p/src/test/java/convex/p2p/P2PRoomTest.java)
exercise two arrangements over TCP. Both use the same `RoomLattice`.

**Propagation group.** For a publicly readable example, register a room in
an application's own section. Neither default P2P root includes rooms.

```java
var app = Keyword.intern("room-example");
var root = P2PLattice.ROOT.addLattice(Keywords.APP, KeyedLattice.create(app, rule));
var node = P2PNode.create(store, config, nodeKey, root);
var apps = new Regions(node.getCursor()).<Index<Keyword,ACell>,Regions>view(Keywords.APP, Regions::new);
var room = apps.<Index<Blob,ACell>,Room>view(app, cursor -> new Room(cursor, rule));
```

The application chooses its inbound policy and peers. For initial history,
explicitly pull the application path after connecting. Publish live edits
with `node.getNodeServer().getHost().sync()`. Use separate
[serving stores](../../convex-peer/docs/LATTICE_NETWORKING.md) for separate
audiences. Every peer allowed to replicate the value can read its contents.

**Point messages.** Keep the room on a separate cursor. The application can
send a signed page with `node.sendPrivateMessage(destination, page)`. Check
the sender, destination, encryption status and intended room before passing
the page to `room.merge`. Protecting delivery to a node still lets that
node read the whole page. Only a forwarding relay is excluded from the
plaintext. Size pages for the [encoded message limit](../../convex-p2p/docs/POINTS_OF_PRESENCE.md#bounds-and-trust).
The application handles catch-up, retries and acknowledgements.

If a participant posts encrypted text, the room treats it as ordinary text.
Any keys and interpretation belong to the participants.

The design follows [CAD024](https://docs.convex.world/docs/cad/data_lattice),
[CAD035](https://docs.convex.world/docs/cad/cursors),
[CAD038](https://docs.convex.world/docs/cad/lattice_auth) and
[CAD045](https://docs.convex.world/docs/cad/lattice_apps).
[CAD036](https://docs.convex.world/docs/cad/lattice_node) covers replication
and [CAD053](https://docs.convex.world/docs/cad/lattice_regions) covers
where applications can register their state.
