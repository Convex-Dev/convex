# Rooms

A `Room` holds one conversation. People and agents can post independently,
reply by ID, read history and combine replicas. **Anyone with the room
value can read it.** The embedding application decides who gets a replica,
where it lives and how to keep it up to date. A room has no readers list,
network connection or dependency on a user's public feed.

## Managing multiple rooms

Use [Rooms](../src/main/java/convex/social/Rooms.java) as the private
collection for one application or principal. Bind it to a local cursor
holding an `Index<Blob,ACell>`, keyed by the 24-byte opening event ID. Each
[RoomManager](../src/main/java/convex/social/RoomManager.java) manages one
room and its local grants. Keep this index and its store out of served roots.
Only send the selected room data.

```java
var rooms = new Rooms(new Root<>());
var alice = AKeyPair.generate();
var project = rooms.create(alice, "Research");
var id = project.roomID();
var first = project.room().post(alice, "Ready?");

var subscribers = new Rooms(new Root<>());
var copy = subscribers.join(project.genesis());
copy.setWriter(alice.getAccountKey(), true);
project.setShare(subscriberKey, true);
copy.setSource(publisherKey, true);
// The transport authenticates publisherKey before delivery.
copy.receive(publisherKey, project.postFor(subscriberKey, first));
assert copy.room().get(first).equals(project.room().get(first));
```

* `create` grants the local creating key its own writer identity. `join`
  verifies and pins a genesis, initially granting nobody access. Rejoining
  an existing room preserves its posts and grants. Use the constructor
  accepting a creator authoriser for indirect DIDs.
* `get(id)` returns a live manager or null. Use `rooms.entries()` for a
  consistent listing of active rooms. Names can repeat. `leave(id)` removes
  the local room and grants. It cannot retract a participant's copy.
* Inspect `writers()`, `sources()`, `shares()` and `metadataSource()` as
  canonical base DIDs. Passing an `AccountKey` to a setter pins its
  `did:key`. Pass false to remove a grant. Peers may relay other writers'
  posts. A relay needs a separate writer grant to post as itself.
* Metadata stays local by default. Use `setMetadataSource(did)` to choose
  one trusted sender or `followSource()` to follow the genesis source DID.
  To pin a single key after verifying it against that source, use
  `followSource(peer, authorizer)`. Pass null to `setMetadataSource` to
  stop trusting remote metadata.
* The local `room()` view is for trusted application code. Pass remote
  records and pages to `receive(authenticatedPeer, record)`. A true return
  means the peer and room matched. An invalid, unauthorised or replayed
  post adds nothing. Use `adoptMetadata` separately after checking freshness.

### Writers, venues and key rotation

Use `setWriter(actorDID, true)` for every writer, including an agent
whose venue signs for it. The manager checks whether the actor DID may
write. The application's `DIDKeyAuthorizer` decides whether the signing
key can represent that DID. The signed post binds the actor DID to the
room and content. Every receiving replica checks the signature and applies
its own admission and identity checks.

A venue can sign with one key for several hosted DIDs. Each needs its own
writer grant. Granting a venue permission to relay posts grants no writing
rights. If a venue issues a separate attestation, the application's identity
layer must verify it before using the resulting key binding.

The default collection recognises direct keys and the
[Convex hosted identity convention](https://docs.convex.world/docs/cad/did#hosted-identities-in-convex-applications)
for writers and creators. A venue can use one Ed25519 key for distinct
subjects offline. Each user and agent needs a separate writer grant.

```java
var venue = AKeyPair.generate();
var user = DID.forKey(venue.getAccountKey()).append(":u:sample");
var agent = user.append(":g:scout");
var hosted = new Rooms(new Root<>()).create(venue, "Research");
hosted.setWriter(user, true);
hosted.setWriter(agent, true);
var request = hosted.room().post(user, venue::signData, "Ready?", null);
var response = hosted.room().post(agent, venue::signData, "Yes", request);
assert hosted.room().get(response).actor().equals(agent);
assert hosted.room().get(response).signer().equals(venue.getAccountKey());
```

The root key can speak for every hosted identity. The full author DID is
signed, and the receiving manager requires an exact writer grant. A grant
to the venue or the user gives the agent no rights. The venue authenticates
the caller before signing. Changing the root key changes these identifiers.

The extension uses non-empty colon-separated segments after a direct
`did:key`. Standard resolvers may reject it. `DIDKeyAuthorizer.CONVEX`
accepts these bindings by default. Use `new Rooms(cursor, DIDKeyAuthorizer.STRICT)`
to require direct keys for creators and writers. A custom `withAuthorities`
view must also approve hosted writers and cannot substitute another key.
Direct key grants stay pinned. Sources, shares and metadata permissions
continue to require ordinary peer identities.

For other indirect DIDs, supply
authenticated [CAD038](https://docs.convex.world/docs/cad/lattice_auth)
key bindings. For example, an application with authenticated CVM state can
keep a current view separately from the one used to verify the genesis.

```java
var current = new AtomicReference<>(DIDKeyAuthorizer.forState(state));
var rooms = new Rooms(new Root<>(), creators).withAuthorities(current::get);
var manager = rooms.join(genesis);
var agent = Strings.create("did:convex:13");
manager.setWriter(agent, true);
manager.setSource(Strings.create("did:convex:42"), true);
current.set(DIDKeyAuthorizer.forState(newState));
```

Resolve identities outside merge and publish immutable snapshots. The
supplier must be safe to call without I/O. Without `withAuthorities`, the
constructor's authoriser also checks current grants. A live manager uses
the current bindings for new decisions, including all posts in a received
page under one snapshot. A `rooms.snapshot()` fixes the bindings as well
as the data. Rotation leaves manager timestamps and admitted history
intact. A new subscriber still needs authority for each historical signer
whose posts it accepts. The transport authenticates the actual peer key
and uses keys for routing.

### Private replication and backup

The collection is an index keyed by room ID. Each private manager record
wraps the room it manages. A typical entry looks like this.

```clojure
{:ts            1730000000000
 :writers       #{"did:convex:13"}
 :sources       #{"did:convex:42"}
 :shares        #{"did:convex:57"}
 :metadata-from "did:convex:42"
 :room          {:genesis ... :metadata {...} :events ...}}
```

`:sources` identifies peers allowed to supply posts. `:shares` identifies
recipients. The optional `:metadata-from` names a trusted sender. These
settings are independent of the creator's signed `:source` DID.

The manager's `:ts` orders its private settings as a unit. Creating, joining,
leaving and changing a grant or metadata source stamp that entry. Posts,
room metadata, ordinary deliveries and unchanged settings leave the stamp
alone. The default clock orders rapid edits through one collection using
epoch milliseconds, advancing by one on repeated or backwards readings.
The constructor also accepts an application clock whose values are used
as supplied. Provide increasing times for ordered edits across instances.

Persist the complete collection through the host. To combine a trusted
backup with another instance of the **same principal's private state**, use

```java
var backup = rooms.snapshot().value();  // Retain this value in the backup store
var restored = new Rooms(new Root<>());
restored.mergeReplica(backup);
```

* Each room keeps the newer management settings and the local settings on
  equal timestamps. A restore preserves incoming stamps. Independent edits
  to the same manager can supersede one another, including changes to
  different grants. Unrelated rooms merge independently.
* The enclosed room combines signed posts by ID. The backup is trusted
  for prior admission decisions, including history from former writers.
  The receiver checks signatures and the genesis binding. An existing
  replica keeps its own metadata. An initial restore imports the saved map.
* Leaving keeps a `{:ts ...}` removal marker. This prevents older backups
  from bringing back the room or its grants. Include markers in a backup
  by saving `value()`. A later explicit join with a newer stamp can restore
  membership. Earlier unstamped managers with `:receive` and `:share` are
  read at time zero and upgraded on a management edit. Older direct key
  grants read as `did:key` grants. Legacy `:delegates` and actor/key pairs
  for a different actor confer no rights. To resume those writers, verify
  their DID bindings and explicitly add each actor DID to `:writers`.
  Previously admitted posts remain readable.

Only call `mergeReplica` after authenticating and authorising the private
backup. It can install grants and rooms. Ordinary room peers use `receive`,
which has no such authority.

The collection supports watches, forks and transactions. Use the collection
as the transaction boundary when changing permissions and content together.
Three-way reconciliation combines room edits and resolves competing grant
sets by stamp. If writers or sources change while a draft edits posts, retry
admission against the new grants. See [RoomsTest](../src/test/java/convex/social/RoomsTest.java)
for restore, conflicts and reopening with Etch.

## Public rooms

Use [PublicRooms](../src/main/java/convex/social/PublicRooms.java) for rooms
that anyone can read, copy and post to. Unlike the private collection it can
be served as it is: an `Index` from room ID to room record, holding no grants
or other local policy.

```java
var rooms = new PublicRooms(cursor, DIDKeyAuthorizer.CONVEX, Utils::getCurrentTimestampCell);
var room = rooms.create(alice, "Gardening");
room.post(alice, "Which roses?");
var same = rooms.room(room.roomID());   // null if not held
```

* **The ID is enough to join.** It is derived from the signed opening event,
  so a record is accepted only under the ID its own opening event proves.
  Share the ID and fetch the room from any peer.
* **Posting is open.** A post needs only a key authorised for its author's
  DID. The creator has no special rights, and there is no moderation.
* **Merge takes whole records**, for the collection or one room. Part of a
  record names no opening event to judge it by, so it is ignored.
* **Selection is the application's.** Merging accepts every valid room, so
  choose which to accept, keep and publish. `drop(id)` removes a local copy
  only, and a later delivery restores it.

### Public rooms on a node

[P2PNode](../../convex-p2p/src/main/java/convex/p2p/P2PNode.java) serves public
rooms by default, at `[:app :social-rooms]`, and exchanges only the ones it has
joined.

```java
var room = node.createRoom(aliceKey, "Gardening");   // creates, joins and shares
room.post(aliceKey, "Which roses?");
node.getNodeServer().getHost().sync();               // shares the post
```

`createRoom(did, key, name)` opens the room as another identity that the key signs for,
such as a hosted agent.

To join an existing public room, call `node.joinRoom(id)`. A return value of
`true` means the node newly joined. It requests history asynchronously from
connected peers, including those with an authenticated inbound route. Watch the
node's cursor and check `node.rooms().room(id)` for the local copy. It can remain
`null` if no peer supplies the room.

Joined rooms are kept in the node's private `:local` record. Joining a room also
replicates the public social state of its recent authors, as the
[default replication policy](SOCIAL_DESIGN.md#default-replication-policy) describes.

Members who cannot connect to each other, such as two people behind home routers,
need a node they can both reach that has joined the room. Run one with
`convex p2p start --room <id>`. The desktop app's
[Social](../../convex-gui/README.md#social) window works with the same rooms.

Neither the size of a room nor who posts in it is limited, so treat this as
experimental on an open network.

## Start offline

Create the signed genesis once. Save it with the application's room
configuration and share it with replicas along with the agreed writer rule.
Opening a view writes nothing. Call `initialise()` to store an empty room,
or let the first post create the record.

```java
var alice = AKeyPair.generate();
var agent = AKeyPair.generate();
var allowed = Set.of(alice.getAccountKey(), agent.getAccountKey());
var genesis = RoomLattice.createGenesis(alice, "Research");
var rule = new RoomLattice(genesis, (actor, key) ->
    allowed.contains(key) && DIDKeyAuthorizer.CONVEX.safeAuthorises(actor, key));

var left = new Room(new Root<>(), rule);
var right = new Room(new Root<>(), rule);
Blob question = left.post(alice, "Ready?");
right.merge(left.value());
Blob answer = right.post(DID.forKey(agent.getAccountKey()),
    agent::signData, "Ready.", question);
left.mergeAt(right.envelope(answer), RoomLattice.EVENTS, answer);
assert left.value().equals(right.value());
```

## Room identity

A room indexes independently signed [social events](EVENTS.md). The
creator signs an opening event once. Its 24-byte event ID is the room ID.
The opening stays under `:genesis`, outside the index, so a replica can
verify the identity before it has received any history.

```clojure
{:genesis  <signed {:type :room
                    :author "did:convex:13"
                    :ts 1730000000000
                    :nonce <16 random bytes>
                    :name "Research"
                    :text "What should we investigate?"
                    :source "did:convex:42"}>
 :metadata {:name "Research group" :description "Weekly planning"}
 :events   <Index from event ID to signed event>}
```

The name, opening text and suggested metadata source are optional.
Use `rooms.create(alice, "Research", "What should we investigate?")`
to supply opening text. The nonce distinguishes identical openings made
in the same millisecond. A subscriber pins the exact signed genesis.
Reject a different genesis claiming an ID already in use. Creating a
genesis confers no rights to post or manage a replica.

**Format change.** This experiment replaces earlier room records outright.
Use a fresh collection. Previous 16-byte room IDs, 40-byte post IDs and
signed vectors cannot be reinterpreted as events. Existing applications
must check their store format before opening it with this API.

## Which events belong in a room?

Every entry must name this opening event in its signed `:room` field.
The author signs a map. A reply might look like this.

```clojure
{:type :post
 :author "did:convex:57"
 :ts 1730000000123
 :room <opening event ID>
 :reply-to <previous event ID>
 :text "Let's investigate offline delivery."
 :nonce <16 random bytes>}
```

The room checks the link, event ID, signature, author and local writer
permission. A reply can arrive before its parent. An ordinary top-level
post omits `:reply-to`. Curators choose which eligible entries to keep
and share. Unlike a signed public feed, a room has no single owner
declaring the complete set. Replicas union valid events independently.

A feed can include an existing room post unchanged. Publishing it there
reveals its text and room link to feed readers. To share a reference in
another room, sign a new `:repost` with the destination `:room` and the
original ID in `:target`. The reference reveals the ID, including its
timestamp. It does not copy the source text, fetch the target or grant
access to the source room. Verify the original separately if available.

```java
var feed = PublicFeed.create(alice);
assert feed.events().include(left.envelope(question)).equals(question);
var discussion = new Rooms(new Root<>()).create(alice, "Discussion").room();
var reference = discussion.repost(alice, question);
assert discussion.envelope(reference) != null;
assert discussion.envelope(question) == null;
assert discussion.count() == 0;
```

For an externally signed event, use `room.include(signed)`. A feed entry
without the correct signed room link is rejected. An application can
prepare an event with `SocialEvent.draft(...)`, set `RoomLattice.ROOM`
to `room.roomID()` before signing and then include the result in both
collections. The application decides what to publish.

## Creator and authoritative source

The opening event carries the creator DID in `:author`. By default
`createGenesis` writes the signer's `did:key`. An explicit creator
must authorise the signing key. The default constructor checks direct
and hosted `did:key` identities.
For an indirect DID, pass an authenticated `DIDKeyAuthorizer` for the
creation as a separate argument from the post writer rule. Retain that
authority snapshot if the creator later rotates keys.

```java
var creator = Strings.create("did:convex:13");
var source = Strings.create("did:convex:42");
var signed = RoomLattice.createGenesis(alice, "Research", creator, source);
// In this example account 13 authorises Alice at creation.
var creators = DIDKeyAuthorizer.forState(stateAtCreation);
var named = new RoomLattice(signed, creators, DIDKeyAuthorizer.CONVEX::safeAuthorises);
```

`room.sourceDID()` returns the creator's designated source for authoritative
metadata, or null when no source was designated. Both IDs use canonical
base DIDs under [CAD043](https://docs.convex.world/docs/cad/did). Neither
field changes when an application edits its metadata.

A subscriber can keep its own metadata, explicitly adopt a trusted peer's
copy, or follow the designated source. To follow the source, authenticate
the sender for that DID and check freshness before calling `adoptMetadata`.
The creator's signature records the designation. It does not authenticate
the sender of a later copy. The room opens no connections and assigns no
posting rights to the source.

## Names and management

`initialName()` returns the name the creator signed. `name()` returns
the current `:metadata` name when present and otherwise the initial name.
Both names must be nonblank strings when supplied. The original
`createGenesis(creator)` form omits the name. An unnamed room without
an override returns null. Names need not be unique.

The application decides who currently manages a room and authorises
local edits. Management can change without the creator's key. The
metadata map starts empty and can hold application fields. Anyone with
the record can read them, so keep private aliases and secrets elsewhere.

```java
left.updateMetadata(m -> m.assoc(Keywords.NAME, Strings.create("Research group"))
    .assoc(Keywords.DESCRIPTION, Strings.create("Weekly planning")));
assert left.initialName().equals(Strings.create("Research"));
assert left.name().equals(Strings.create("Research group"));
right.merge(left.value());  // Keeps right's own metadata
assert right.name().equals(right.initialName());

// Here the application trusts left as the current manager.
right.adoptMetadata(left.value());
assert right.metadata().equals(left.metadata());
left.updateMetadata(m -> m.dissoc(Keywords.NAME));  // Restore the signed name
```

Ordinary replication accepts signed posts and leaves metadata under local
control, including on first delivery. Two replicas can agree on every post
and display different names. `adoptMetadata` replaces the complete local map,
including deletions, and imports no posts. It requires the exact genesis
and an explicit metadata map. The application must authenticate the manager
and check freshness before adoption. A signed post gives no authority over
the accompanying metadata.

The `updateMetadata` function may run more than once. In a fork or transaction,
edits to different fields combine with each other and with concurrent posts.
Incompatible changes to the same field raise `MergeConflictException`.

## Writers

The writer rule checks **who may sign for the stated actor**. The example
uses two self-certifying DIDs. A venue can also supply an authenticated
actor DID and sign for it. In that case each replica must check the
pair against its agreed authority view. Show both `Post.actor()` and
`Post.signer()` when the distinction matters. Anyone who can call a venue's
signer must still pass its local permission checks.

The rule runs during admission and must be deterministic, thread-safe and
free of I/O. Resolve indirect DIDs beforehand. A different rule can give a
different history. Changing a rule does not remove previously accepted posts.
The component has no membership or revocation protocol.

## Reading and merging

The `:events` index uses the [draft event ID](EVENTS.md#lattice-values).
Author time comes first, followed by a signed envelope hash prefix and two
reserved zero bytes. This order can put a reply before its parent.

* **Chat.** `get(id)`, `count()`, `history(before, limit)` and
  `visitNewPosts` project only `:post` entries. The opening, reposts and
  other event types never appear as chat text. History is newest first.
  Pass null for the latest page, then the last returned ID as the exclusive
  bound. Use a snapshot for stable paging. Counting text posts requires an
  initial scan. Repeated lookups through one `Rooms` collection share a
  cached count and can apply differences while the earlier index is available.
* **All contributions.** `events()` returns the immutable index at read
  time. Use `events().count()` for its size, `envelope(id)` for a signed
  value and `visitNewEvents` to observe new entries of every type.
  `entriesBefore(before, limit)` returns a mergeable page in ascending
  key order. Continue with its lowest key. Use `genesis()` to retrieve
  the opening separately.
* `merge` accepts a complete room record. Use `mergeAt(page, RoomLattice.EVENTS)`
  for a page and `mergeAt(envelope, RoomLattice.EVENTS, id)` for one entry.
  All three check the original signature, room, actor, content and ID.
  Replaying an envelope is harmless. Calling `post` again creates another
  message, even for identical text at the same instant. Retry delivery with
  the original envelope.
* `getWatcher().watch((before, after) -> ...)` observes local commits.
  `after.visitNewPosts(before, visitor)` includes posts that sort before the
  previous newest post. Even the newest post ID can stay unchanged.
  To wait after a read, register the watch and immediately compare a fresh
  snapshot with the one used for the read. Repeat on each refresh signal.
  Keep callbacks short, close the watch when done and follow the
  [watch semantics](../../convex-core/docs/LATTICE_APPLICATIONS.md#watching-local-changes).

Each entry carries one signed statement scoped to the room and format.
Text must be nonblank and at most 32 KiB in UTF-8. Actor identifiers must
be nonblank and at most 1,024 bytes. The local posting and reposting helpers add a
fresh 16-byte nonce. The union of valid entries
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

### Managed delivery

[P2PRooms](../../convex-p2p/src/main/java/convex/p2p/P2PRooms.java) connects
the local collection to a P2P node without replacing its message handler.

```java
var delivery = new P2PRooms(node, rooms);
delivery.sendPost(id, subscriberKey, first);
delivery.sendPage(id, subscriberKey, null, 20);
```

These sends check the sharing grant, use encrypted point messages and
exclude local policy and metadata. A successful send means the first hop
accepted the message. Dispatch verified node messages to `delivery.receive`
on an application worker. It checks the destination, encryption, message
type, room, incoming peer and post permissions. Use `sendMetadata` and
`adoptMetadata` explicitly for a fresh metadata snapshot. Keep pages
within the [point-message limit](../../convex-p2p/docs/POINTS_OF_PRESENCE.md#bounds-and-trust).

For a peer serving a room record, `delivery.pull(id, peer, path)` checks the
authenticated peer before fetching and again on delivery. It does not merge
the peer's root into the local application. A dedicated propagation group can
use `P2PRooms.groupPolicy(manager)` to check pushes against `sources`
and reads and broadcasts against `shares`. These rules apply to the
**whole group**. Give each audience a separate serving store, project only
the intended room and retain writer validation on incoming merges. A group
policy alone does not select or publish content.

The application chooses recipients, when to send, how to catch up on
reconnect and when to retry. A watch can use `visitNewEvents` to signal entries for `sendPost`
by ID. Suppress repeat deliveries and bound pending work.

### Direct composition

The [P2P examples](../../convex-p2p/src/test/java/convex/p2p/P2PRoomTest.java)
exercise two arrangements over TCP. Both use the same `RoomLattice`.

**Propagation group.** For a publicly readable example, register a room in
an application's own section. This one admits only the writers its rule names.

```java
var app = Keyword.intern("room-example");
var root = P2PLattice.ROOT.addLattice(Keywords.APP, KeyedLattice.create(app, rule));
var node = P2PNode.create(store, config, nodeKey, root);
var apps = new Regions(node.getCursor()).<Index<Keyword,ACell>,Regions>view(Keywords.APP, Regions::new);
var room = apps.<AHashMap<Keyword,ACell>,Room>view(app, cursor -> new Room(cursor, rule));
```

The application chooses its inbound policy and peers. For initial history,
explicitly pull the application path after connecting. Publish live edits
with `node.getNodeServer().getHost().sync()`. Use separate
[serving stores](../../convex-peer/docs/LATTICE_NETWORKING.md) for separate
audiences. Every peer allowed to replicate the value can read its contents.

**Point messages.** Keep the room on a separate cursor. The application can
send a page of signed entries with `node.sendPrivateMessage(destination, page)`. Check
the sender, destination, encryption status and intended room before passing
the page to `room.mergeAt(page, RoomLattice.EVENTS)`. Protecting delivery
to a node still lets that node read the whole page. Only a forwarding relay is excluded from the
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
