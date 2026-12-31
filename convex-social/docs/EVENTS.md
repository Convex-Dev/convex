# Experimental social events

[CAD057](https://docs.convex.world/docs/cad/social_events) is an early draft.
The fields, classification and ID layout below are provisional.
[Rooms](ROOMS.md#which-events-belong-in-a-room) and public feeds can index
the same signed event. `SocialUser.feed()` now exposes the signed public feed.

## Try a post

```java
import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.Index;
import convex.social.SocialEvent;

var alice = AKeyPair.generate();
var draft = SocialEvent.draft(DID.forKey(alice.getAccountKey()), 42, "Draft");
draft.execute(event -> {
    event.setText("Ready for review");
    event.setTimestamp(43);
});
var signed = draft.sign(alice);
var key = signed.indexKey();
var posts = Index.create(key, signed.value());
assert posts.get(key).equals(signed.value());
```

## Lattice values

* [SocialEvent](../src/main/java/convex/social/SocialEvent.java) edits one
  unsigned `AHashMap`. The example signs `:type :post`, the author's DID in
  `:author`, epoch milliseconds in `:ts` and the string in `:text`. A post
  requires nonblank text of at most 32 KiB in UTF-8. A `:repost` requires
  an event ID in `:target`. Use `put` to experiment with extra fields,
  such as a link containing another event's ID. Individual collections
  check their own additional requirements.
* [SignedSocialEvent](../src/main/java/convex/social/SignedSocialEvent.java)
  holds the complete `SignedData` around that map. The same signed value
  can appear in several indexes. Its key is derived separately, so the
  event carries no copy of its own ID or list of collections.

The key starts with six unsigned big-endian timestamp bytes, then the first
16 bytes of the **signed envelope's** hash. The last two bytes are zero
until a rule for deriving them from event content is defined.
Recompute any experimental keys that previously had a nonzero suffix.
Use `SignedSocialEvent.validID(id)` to check the shape of a reference.
`SignedSocialEvent.shortID(id)` displays 12 hex digits from the hash
portion. For lookup and confirmation always use the full ID.

## A complete public feed

[PublicFeed](../src/main/java/convex/social/PublicFeed.java) lets an owner
declare their entire public selection at a particular time. The owner signs
one map containing `:type "convex-social-public-feed-v1"`, their DID in
`:owner`, publication time in `:ts` and the complete index in `:events`.
Each index entry maps a 24-byte event ID to the original signed event.
Reposting preserves the author's signature, ID and chronological position.
Including the same event twice gives one entry.

```java
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.social.PublicFeed;
import convex.social.SignedSocialEvent;

var alice = AKeyPair.generate();
var bob = AKeyPair.generate();
var feed = PublicFeed.create(alice);
var mine = SignedSocialEvent.post(alice, 42, "Alice's post");
var repost = SignedSocialEvent.post(bob, 21, "Bob's post");
feed.events().execute(selection -> {
    selection.include(mine.value());
    selection.include(repost.value());
});
var published = feed.value();
var reader = PublicFeed.replica(feed.ownerDID(), DIDKeyAuthorizer.CONVEX);
reader.merge(published);
assert reader.events().get(repost.indexKey()).equals(repost.value());
feed.events().remove(repost.indexKey());
reader.merge(feed.value());
reader.merge(published);
assert reader.events().count() == 1;
```

Before publication, `feed.value()` is null. Use `feed.events().clear()`
to sign an explicitly empty selection. A withdrawal only changes this
feed. Other collections can retain the event.

* **Editing.** Batch changes with `events().execute(...)` to sign once on
  commit. A fork of `events()` reconciles independent local changes three
  ways before signing. Publication time advances by at least one millisecond
  per change, even if the clock stalls or moves backwards.
* **Replication.** Send the full declaration via `value()` and admit it
  through `merge(...)`. The replica checks the owner's signature and
  verifies each new or changed entry against its ID and author DID. It
  reuses previously verified entries. One invalid entry rejects the whole
  update. A replica can relay the declaration unchanged without a signing key.
* **Ordering.** Only a strictly newer signed declaration replaces the
  current one. Two devices signing different selections at the same
  timestamp can leave replicas disagreeing until a later publication.
  A signature alone cannot establish that a reader has the latest selection
  or that the owner included every event they ever authored.
* **Reading.** `events().entriesBefore(null, 20)` gives the latest 20
  entries in ascending event order. Pass the first key as the exclusive
  bound for the previous page. Use a snapshot for stable paging. An
  individual page carries no proof of completeness.

The [public graph](SOCIAL_DESIGN.md) carries this declaration at
`[:social owner-did :feed]`. See [PublicFeedTest](../src/test/java/convex/social/PublicFeedTest.java)
for examples with a custom DID authority and concurrent edits.

## Editing and publication

Use `execute`, `transact`, `exclusive()`, snapshots and forks on the draft.
Three-way reconciliation combines edits to different fields. Incompatible
changes to one field cause a conflict. Finish the transaction before signing.
For a separate signing service, `SocialEvent.draft(destination, author,
authority, signer)` returns a lattice `SignedWrapper`. Edit its `component()`
privately. Calling `signedValue()` signs a snapshot on demand. Calling
`sync()` publishes to the signed staging slot. Keep this slot separate from
any published index entry.

`signed.event()` gives read-only access to the unsigned fields. Fork that
view and sign the edited fork to create a new event. An existing entry can
receive a complete signed event at its expected key once. Replays leave
it unchanged. The 24-byte ID is a compact lookup key. Compare complete
signed values before treating two events with the same ID as identical.

## Working with many events

Keep signed cells in the index. Bind components only where you need editing,
transactions or observation. The static methods on `SignedSocialEvent` work
directly on cells.

* `verifiedKey(signed, authority)` checks the fields, signature and author
  binding and returns a key or null.
* `accepts(key, signed, authority)` performs those checks against an existing
  key without allocating a second key. Apply collection policy separately.
* `indexKey(signed)` skips verification. Use it only for trusted, previously
  admitted values. Reuse the existing key when traversing an index.

The default `SocialEvent.sign(key)`, `PublicFeed.create(key)` and
`PublicFeed.replica(owner)` use `DIDKeyAuthorizer.CONVEX`. They accept direct
keys and [hosted authors](ROOMS.md#writers-venues-and-key-rotation) signed by
the controlling venue key. The complete actor identity remains in `:author`.
Use `DIDKeyAuthorizer.STRICT` for direct keys alone.

For other bindings, supply an authenticated `DIDKeyAuthorizer` snapshot. For repeated authors,
`DIDKeyAuthorizer.cached` can bound the number of cached bindings. Replace
the cache when the authority snapshot changes. See
[SocialEventTest](../src/test/java/convex/social/SocialEventTest.java) for
signing, key checks, concurrent edits and observation.
