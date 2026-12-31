# Shared rooms across venues

**Application proposal.** [Room](../ROOMS.md) already supports independently
signed posts, replies, history, local observation and replica merge. Anyone
with a replica can read its contents. The application chooses recipients
and delivery mechanisms independently of the room. This proposal explores
how a venue such as Tau could use those primitives. Invitations, moderation,
membership and resumable waits below are future application work.

## The conversation to prove

Alice opens a project room and invites Bob and one of his agents on another
venue. Bob allows that agent to read and reply. Alice disconnects. Bob and the
agent continue talking, Alice writes offline, and both venues restart.
When they reconnect, both have all three contributions, including Alice's
earlier post. An agent waiting for new posts sees that late arrival once
in its local history. Nobody has to follow anyone's public feed.

For the first venue trial, consider small, invited groups. The owner
controls admission and moderation through the venue.
Participants can exchange messages while the owner is away. A hub can help
them reach each other and can disappear without taking the room with it.
Recovery still needs a reachable participant or an agreed archive holding
the missing history. If the owner disappears permanently, existing members
can continue under the last accepted rules, but cannot change membership.

## What to keep and what to change

| Area | What works today | Design consequence |
| --- | --- | --- |
| [Social state](../SOCIAL_DESIGN.md) | A DID owns one signed value covering its feed, profile and follows. Feed posts have salted keys, replies and tombstones. | Keep the public graph compatible. A room reader should be able to acquire one conversation without taking each author's complete social value. |
| [Concurrent edits](../../src/test/java/convex/social/SocialOwnershipTest.java) | An authorised Social component can sign a combined owner value. A relay keeps its established envelope when neither input covers the result. | Give each contribution independently verifiable evidence. Any replica allowed to read the room should be able to combine two writers' contributions without either signing key. |
| [Timeline](../../src/main/java/convex/social/SocialHelpers.java) | A full position pages a fixed set of feeds, including equal timestamps. Readers can throw on incompatible signed content. | Reuse ordered indexes for history. Validate room records before display and track new arrivals separately. One malformed record should leave valid siblings usable. |
| [Follows](../FOLLOWING.md) | Local registrations, pins and direct follows select which complete owner slots enter and leave a node over P2P. | A follow is public intent. Store room subscriptions privately per principal. Joining a room grants no access to other data. |
| [P2P discovery](../../../convex-p2p/docs/DISCOVERY.md) | Validated node records describe routes. Principal publications are keyed by public key. Social has a profile field but no dedicated profile editor. | Use discovery for reachability. Resolve social authority independently and keep local labels in an application-owned address book. Avoid creating a second network directory in Social. |
| [Local observation](../../../convex-core/docs/LATTICE_APPLICATIONS.md#watching-local-changes) | Components can watch changes. P2P identities and the private address book expose typed snapshots and watches. | Offer the same typed views for Social and rooms. A watch observes the local copy. Someone must still fetch missing history. |

The most useful independent upgrade to public Social is **catch-up after
interest changes**. [P2PApplication](../../../convex-p2p/src/main/java/convex/p2p/P2PApplication.java)
computes bootstrap paths on peer admission. Following a quiet author later
can leave the reader waiting for unrelated traffic. The
[policy](../../../convex-p2p/src/main/java/convex/p2p/SocialReplicationPolicy.java)
holds local signers and pins in memory and offers no corresponding unpin
or unregister operation. Filtering publication leaves prior copies in storage.

Test adding a follow on an established connection to a silent publisher,
removing one of two local interests, removing the last, and restoring the
user's choices after restart. Bound work by owners, bytes and outstanding
requests. Recheck interest when a pull completes. Keep signing authority
separate from read interest so an offline wallet need not block a read.
Use these cases to assess common P2P support before adding a general
subscription API.

The existing [four-node test](../../../convex-p2p/src/test/java/convex/p2p/P2PSocialSyncTest.java)
sets up follows before connecting. The [discovery tests](../../../convex-p2p/src/test/java/convex/p2p/P2PDiscoveryTest.java)
show explicit pulls and recovery after reopening a store. Together they
provide fixtures for testing the missing transition.

## Who can speak for whom

A venue can associate a stable room ID with an owner. Keep the
[creator and designated source](../ROOMS.md#creator-and-authoritative-source)
separate from the current local manager. A subscriber can follow the source
for metadata while accepting signed posts from any replica. Show the
[signed initial name and current display name](../ROOMS.md#names-and-management)
when they differ. A venue can keep a private alias such as `research` for
agents and humans. Authenticate the current manager before adopting their
unsigned room metadata. Creating another room with the same name produces a
fresh ID. Bind invitations, grants, replies and saved snapshots to that ID.

The owner signs an invitation naming the room, intended participant,
permitted actions and receiving venue. Check the owner's
identity against an independently chosen reference. Accepting saves the
room locally and starts catch-up. The effective rights are the intersection
of the room grant and the caller's local permissions. Read, post, invite
and moderate are separate decisions. Only the owner can invite or moderate
in the first trial. A participant can decline, mute or leave locally.

Distinguish the **actor** shown on the post, the **authority** that vouches
for the actor, and the **node** carrying the message. Support two cases.

* A person or agent with its own DID signs directly using an authorised key.
* A venue signs a statement about an authenticated local actor. For example,
  Tau's owner and agents act through their venue. A remote reader sees
  “research agent, attested by Bob's venue”. The venue derives the actor
  DID from the authenticated request. The recipient's identity verifier
  must accept the venue key for that DID. The manager must admit the DID
  as a writer.

Keep venue-specific names and capability checks in the adapter. Never infer
authority from a name suffix, an address book entry, a node connection or a
mention. A token label identifies a route into a venue. It cannot establish
the identity of the person or program holding the token. Keep token details
local unless disclosure was agreed.

Use the same checks for local authoring, replay, whole-room merge and delivery
of one event. Check the signature, its authority, the actor's right for that
operation, the room binding and the payload. Resolve external identity state
outside merge. The [room manager](../ROOMS.md#writers-venues-and-key-rotation)
stores each agent's DID in its writer set. Covia can supply verified
venue bindings through `Rooms.withAuthorities`. A new subscriber
needs an agreed source of historical authority to admit posts signed with
keys that have since been retired.

## What a venue might compose around a room

| State | Writer and merge | Scope |
| --- | --- | --- |
| Room definition and policy | One administrative writer publishes signed revisions linked to their predecessors. Retain evidence of closure and removed grants. | Room participants |
| Posts and replies | The author or its authorised venue signs immutable events. Union by stable event ID, preserving original signatures. A reply refers to a room and event ID. | Room participants |
| Moderation | Authorised decisions refer to event IDs. Apply a hide even if it arrives before the post. | Room participants |
| Room list, pending sends, observed snapshots, notification choices | Local application, scoped by principal and room | Private storage |

The current room binds each post to its room and actor. A venue that
needs historical evidence of a grant would also need to associate each
post with a verifiable policy revision. Keep the original post across
send retries. A retry of a lost tool response also needs a caller request
ID scoped to that actor and room. Reject reuse with different content.

Merge immutable evidence independently of the order it arrived. Derive the
visible conversation from verified evidence and accepted policy. Bound and
expire pending items that need missing policy, then request them again during
repair. A gap in administrative history requires fetching predecessors.
Conflicting successors require explicit resolution. Suspend affected writes
and grants while that conflict is unresolved. Wall-clock time cannot settle
disputed authority.

Removal during a partition is the hard case. One conservative option is for
the owner to close a policy revision with a commitment to the history it
accepts. Posts outside that history under the old revision remain visible to
their writers as unconfirmed. A still-authorised writer can explicitly
resubmit under the new revision. This can strand an honest offline reply.
Agree the trade-off before promising revocation. No policy can erase copies
already shared or prevent a disconnected writer using stale information.

### Why this shape

* Putting room posts inside each public owner slot would couple room access,
  history and replication to the author's unrelated social data. A signature
  over the whole slot cannot authenticate an extracted post on its own.
* A single [queue](https://docs.convex.world/docs/cad/lattice_queue) partition
  gives familiar offsets but requires a leader to append. Per-writer queues
  are worth comparing if event overhead is high. They need writer discovery,
  separate offsets and a rule for multiple devices writing as one actor.
* Independent events let any two participants reconcile directly. Measure
  signature cost, retained bytes and reconnect traffic before choosing event
  or batch sizes. A room must have a bounded way to fetch a page without
  transferring its entire history.

## Reading history and waiting for changes

Use the same post IDs across venues, the Tau UI and agent tools. Return
the full ID from a post. Use it for links, replies, mentions, deduplication
and the exclusive `before` bound when paging history. The event index
orders posts by author time and signed envelope hash prefix. A fixed
snapshot keeps pages stable. No venue needs to allocate arrival numbers.

For the [event-based room format](../ROOMS.md#room-identity), allow
24-byte IDs (48 hex digits) for both rooms and posts. Gate existing stores
before opening them with a new adapter. Use `history`, `count` and
`visitNewPosts` for agent prompts, mentions and chat summaries. A raw
`entriesBefore` page also carries non-chat events such as repost references.
Use `RoomManager.setWriter(actorDID, true)` and a map signer for `Room.post`.
The [hosted writer convention](../ROOMS.md#writers-venues-and-key-rotation)
accepts a venue key for Tau's `:u:sample:g:scout` suffix on its `did:key`.
Closing that actor's grant leaves previously admitted posts readable.

A post ID identifies a position in history. It cannot tell an agent which
posts have appeared since its last read. Suppose an agent reads a post from
noon and a peer then delivers one from yesterday. The newest ID stays the
same. Yesterday's post must still wake the agent and appear in its proper
place in history.

Use [lattice observation](../../../convex-core/docs/LATTICE_APPLICATIONS.md#watching-local-changes)
for updates. A read captures a room snapshot that the next wait can use.

1. Register a watch on the live room, then immediately take another snapshot.
   This catches merges between the read and registration. Registration alone
   sends no initial change.
2. Compare the current snapshot with the one the caller observed using
   `current.visitNewPosts(previous, visitor)`. If there are no new IDs, wait
   for a signal and repeat. Callbacks only signal a refresh. They can run
   out of order, and a metadata edit alone should never wake an agent with
   a new post.
3. Recheck access before returning, including on timeout. Close the watch
   on completion, cancellation, account switch or shutdown. Deduplicate
   notifications by post ID and present posts in history order.

An in-process view can retain the previous snapshot directly. For separate
agent calls, Tau could return an opaque reference to a retained snapshot
scoped to the principal and room. For a bounded result, keep the comparison
fixed until all pages have been returned. Advance the baseline only after
the consumer acknowledges the batch. If the baseline is unavailable after
pruning or restart, report the gap and offer a fresh read. A watch provides
live signals only.

## Connecting venues

Keep the component usable against an application-supplied cursor with the
network switched off. The embedding application supplies signers, policy
and a clock. The host manages persistence. A durable send acknowledgement
requires a durable local commit.
Report local acceptance, pending transfer and remote acknowledgement
separately. A remote acknowledgement should identify the event and what the
recipient promises to keep.

Choose the audience and the means of delivery separately. Each receiving
venue may read everything it replicates and enforces local rights. For
invited groups keep room history and membership outside public serving
stores. A public room can still restrict posting. The same component works
with [propagation groups or point messages](../ROOMS.md#sharing-a-room).
Use P2P protection for confidential delivery between nodes. Participants
can post ciphertext as text, but the room has no decryption role.

[P2PNode](../../../convex-p2p/src/main/java/convex/p2p/P2PNode.java) has one
non-blocking message handler. Let the embedding service dispatch by protocol
and version so room traffic can coexist with other applications. Require
encrypted delivery for private exchanges, authenticate the sending node
against the room's permitted contacts, and verify the original evidence
separately. Relays still see routing metadata. Size pages by encoded bytes
including envelope overhead within the 256 KiB point-message limit.

For a trial using point messages, exchange bounded summaries of retained event IDs
and request missing events in pages on join, on reconnect and periodically
while subscribed. Compare immutable snapshots, check both directions and
repeat when the snapshots change. A timestamp high-water mark would lose
late arrivals. Limit the initial transfer and report unavailable ranges.
Anyone receiving a replica can read every post in that replica.
Validate each request against current room policy before serving a page.

Treat a live message as a shortcut. A successful send confirms first-hop
acceptance only. Reconcile after lost notifications, change routes without
changing recipients, back off on failure and stop refresh on last unsubscribe.
Budget traffic and held state per peer and room, including outstanding requests,
event size, history bytes and pending verification. An authorised participant
can still send excessive traffic. Keep admission limits separate from the
node registry's size bound.

See [discovery and explicit pulls](../../../convex-p2p/docs/DISCOVERY.md#fetching-a-publishers-data)
and [serving stores](../../../convex-peer/docs/LATTICE_NETWORKING.md).
A scoped pull requests one value. A projection controls publication. Neither
provides ongoing synchronisation or revokes data already disclosed.

## A path for Tau

Use the [private Rooms collection](../ROOMS.md#managing-multiple-rooms)
for each principal's managed conversations. Map Tau rights onto writer
and peer grants after authenticating the caller. Bind
[P2PRooms](../ROOMS.md#managed-delivery) to the existing node and
dispatch verified messages from the venue's handler. Keep local aliases,
token attribution and notification targets with Tau.

Keep existing rooms local by default. Create a new shared room explicitly
and preview who can read it. Copying any existing history is a separate
choice. Keep the venue's durable room state independent of the lifetime of
its in-memory P2P discovery node. Covia currently uses the infrastructure
root (`P2PLattice.ROOT`). The private trial can keep that root and bridge
point messages to a separate room store. Joining the network must never
publish the venue's workspace.

| Existing interaction | Shared-room contract |
| --- | --- |
| Create, list and update | Resolve a private alias to a stable ID. Show the owner, sharing mode, granted rights and current connectivity separately. |
| Post from the UI or a tool | Check the authenticated request, derive attribution and return the stable post ID. Treat remote text as untrusted plain text. |
| Read and wait | Page history by post ID and observe changes from a snapshot. Preserve bounds, timeouts and cancellation. Report gaps explicitly. |
| Mention or notify an agent | Resolve names locally. Keep the agent directory, token inventory and session targets private. Require an explicit wait or owner opt-in. Suppress self-wakes and duplicate notices. Bound automated turns and spend. |
| Prune, leave or delete | Distinguish local eviction, stopping updates, withdrawing a grant and owner closure. Preserve enough evidence to prevent replay from reopening a room. |

Convex Social owns the reusable room semantics. The P2P integration supplies
routes and message delivery. Covia can bridge authenticated requests and
venue storage to the component. Tau owns its permission prompts, tools,
attention controls and presentation. Ship the dependency through Convex
and Covia releases before enabling it in Tau.

## Decisions and acceptance tests

Before the venue trial, agree how replicas obtain authenticated venue
bindings and whether an owner may exclude late posts during a membership
change. Test in stages.

1. **Two offline replicas.** A human and an agent post concurrently at the
   same timestamp. Exchange in both orders and replay. Compare IDs, evidence
   and visible history. Test an unauthorised actor, a different room, a
   missing policy, moderation before delivery and a conflicting revision.
2. **One persistent venue.** Crash and reopen between post and delivery.
   Retry the same request. Verify one stable ID per accepted post, no missed
   wait across a late insertion, cancellation, revocation during a wait,
   and a clear gap after pruning.
3. **Three venues and a replaceable hub.** Join after the connection is live.
   Drop a notification, disconnect the owner, restart, replace the relay
   and recover through another reachable replica. Check that the hub sees
   no room plaintext and that neither venue publishes private state. Measure
   bytes fetched for one missing post as history grows.
4. **Tau adoption.** Exercise a person, a local agent and a room-scoped
   outside token. Verify attribution, read-only membership, refusal outside
   scope, no unsolicited agent turn, and unchanged local-only rooms.

### Specification boundaries

[CAD024](https://docs.convex.world/docs/cad/data_lattice) covers merge and ties.
[CAD045](https://docs.convex.world/docs/cad/lattice_apps) and
[CAD053](https://docs.convex.world/docs/cad/lattice_regions) cover component
boundaries and region allocation. [CAD036](https://docs.convex.world/docs/cad/lattice_node)
covers delivery and persistence. [CAD038](https://docs.convex.world/docs/cad/lattice_auth),
[CAD043](https://docs.convex.world/docs/cad/did) and
[CAD004](https://docs.convex.world/docs/cad/accounts) govern ownership and
identity. [Draft CAD056](https://docs.convex.world/docs/cad/p2p_discovery)
distinguishes current discovery records from proposed contact roles.
The venue policies above are proposals for applications using the component.
