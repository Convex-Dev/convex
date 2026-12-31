# Experimental social events

[CAD057](https://docs.convex.world/docs/cad/social_events) is an early draft.
The fields, classification and ID layout below are provisional. Existing
`Feed` and `Room` values keep their current formats.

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
  requires nonblank text of at most 32 KiB in UTF-8. Use `put` to experiment
  with extra fields, such as a link containing another event's ID. Only the
  common fields are checked for other keyword types.
* [SignedSocialEvent](../src/main/java/convex/social/SignedSocialEvent.java)
  holds the complete `SignedData` around that map. The same signed value
  can appear in several indexes. Its key is derived separately, so the
  event carries no copy of its own ID or list of collections.

The key starts with six unsigned big-endian timestamp bytes, then the first
16 bytes of the **signed envelope's** hash. For this experiment the last two
bytes encode the signed map's optional `:classification` integer (0–65535,
default zero) in big-endian order. No type codes have been assigned.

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

Supply an authenticated `DIDKeyAuthorizer` snapshot. For repeated authors,
`DIDKeyAuthorizer.cached` can bound the number of cached bindings. Replace
the cache when the authority snapshot changes. See
[SocialEventTest](../src/test/java/convex/social/SocialEventTest.java) for
signing, key checks, concurrent edits and observation.
