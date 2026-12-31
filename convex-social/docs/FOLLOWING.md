# Public following lists

A user's `:following` declaration signs the full owner DID, publication
timestamp, declaration type and a `:follows` map. Each key is the canonical
DID of an active target. The value is a public relationship metadata map,
initially empty. A target's presence means the owner follows that target.
It gives neither party permission to sign for the other.

`follow(did)` preserves metadata on an existing edge. Use
`follows.put(did, metadata)` to set it explicitly. Only publish fields
that everyone receiving the graph may see. `unfollow(did)` removes the
entry. `clear()` publishes an empty map. Replaying a previous declaration
cannot restore the edge.

Use a fork of `user.follows()` for local edits to different edges and
`sync()` to reconcile them before signing. An existing list also supports
`execute(...)` for a batch with one signature. Replicas select the latest
complete [declaration](SOCIAL_DESIGN.md#publication-and-replication).
Two devices publishing independently can replace each other's changes.

## Local resolution caching

Incoming signed values must pass signature verification and the current
`DIDKeyAuthorizer` policy. Receiving a value does not edit or re-sign any local
user's follow records.

Key resolution is local bookkeeping. `DIDKeyAuthorizer.cached(...)` provides a
bounded in-memory cache for an immutable authenticated resolver snapshot. Replace
it when that snapshot changes. A persistent materialised cache may instead use
local-only, non-replicated storage. Neither cache belongs in the social follow
graph or advances its timestamps. A key placed in relationship metadata grants no authority.

## Replication meaning

Only active follows belonging to locally registered social users affect the default
P2P desired set. The node adds their direct active follows to the other owners in its
[default replication policy](SOCIAL_DESIGN.md#default-replication-policy).

The node follows one hop. Local users share the replica and choose their own
timeline inputs. When the last interest goes away, the next publication
omits the owner and further incoming updates are excluded. The existing local
copy can remain. Local registrations and pins must be restored on restart.

## API example

```java
AString aliceDid = DID.forKey(aliceKey.getAccountKey());
AString bobDid = DID.forKey(bobKey.getAccountKey());

Social alice = node.social(aliceDid, aliceKey);
alice.user(aliceDid).follows().follow(bobDid);
node.getNodeServer().getHost().sync();
```

This publishes Alice's change. The node requests Bob's public state from the peers
it has connected to, and from each peer it connects to later.

Use `P2PNode.social(did, keyPair)` for a rotating DID with an authorizer configured
for the relevant authenticated state or DID document.
