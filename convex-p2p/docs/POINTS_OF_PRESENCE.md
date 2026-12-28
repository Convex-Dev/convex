# Points of Presence

A [point of presence](https://docs.convex.world/docs/cad/p2p_discovery#points-of-presence)
(PoP) is an optional hint that can help a sender find a route quickly.
An outbound-only node can advertise a hub it connects to. The hub decides
independently whether to offer relay service. A sender can use a direct
route or another relay even when the destination lists a PoP.

Treat intermediaries as untrusted. Verify the signed message independently
of the route it took. Naming a hub gives it no authority to speak for the
destination and makes no promise of delivery.

Destinations, PoP declarations and envelope signers are node `AccountKey`
values. A sending node may serve many users or agents. If a message requests
an action on behalf of one of them, the receiving application must verify
that authority separately. See [nodes and identities](../README.md#nodes-and-identities).

## NodeInfo

Two fields extend the existing signed, LWW `NodeInfo` map:

- `:pops` is a vector of up to 16 unique PoP node keys. It declares an expected
  return path but does not itself open or authenticate a connection.
- `:relay` is a Boolean. Only `true` advertises willingness to forward point
  messages; absence means `false` for compatibility with older records.

An outbound-only node normally publishes an empty `:transports` vector.
To advertise a return path through a hub, include its key in `:pops` and
establish the connection in the normal way. Challenge/response upgrades
each connection independently of the advertisement.

```java
P2PNode leaf = P2PNode.create(leafStore, NodeConfig.port(-1), leafKey)
    .pointsOfPresence(relayKey.getAccountKey());

P2PNode relay = P2PNode.create(relayStore, NodeConfig.localNetwork(), relayKey)
    .serveAllInbound()
    .relayMessages();

relay.launch();
leaf.launch();
leaf.connect(relayKey.getAccountKey(), relay.getHostAddress()).join();
```

`serveAllInbound()` is shown because this relay intentionally accepts public
lattice bootstrap traffic, including the leaf's signed NodeInfo. A deployment
may instead install a narrower inbound propagator policy. `relayMessages()` is a
separate opt-in capability.

## Message format

A wire message is a complete CAD3 vector:

```text
[:POP SignedData<Envelope> [origin-node ... previous-hop]]
```

The signed envelope is:

```text
["convex-pop-message-v1" version destination nonce issued-at expires-at
 max-hops encrypted? body]
```

The signer embedded in `SignedData` identifies the originating node key.
Relays forward the signed envelope intact. The destination validates the
same signature regardless of the path used.

The path is deliberately outside the signature because each honest relay adds
itself. It is useful for loop avoidance and checking an authenticated previous
hop, but is not treated as an authority claim. Replay detection uses the hash of
the signed envelope, so rewriting the path cannot create a fresh message.

## Routing

For each valid message, a node:

1. Delivers immediately when the signed destination is its own node key.
2. Otherwise drops the message unless relay service is enabled.
3. Uses a direct authenticated route to the destination when available.
4. Otherwise selects up to three connected nodes advertising `:relay true`,
   preferring paths visible through the bounded `:pops` graph.

Only connections that have proved the expected remote node key are eligible as
outbound relay routes. An operator-assigned but untrusted inbound connection is
not enough. A valid signed message may arrive over an untrusted public
connection, because the envelope supplies end-to-end authentication, but any
forwarding still leaves on an authenticated route.

`sendMessage` and `sendPrivateMessage` return `true` when at least one first-hop
queue accepted the message. They are fire-and-forget and do not currently
provide an end-to-end receipt.

```java
destination.setMessageHandler(message -> {
    AccountKey authenticatedSender = message.sender();
    ACell value = message.value();
});

source.sendMessage(destinationKey, Strings.create("public"));
source.sendPrivateMessage(destinationKey, Strings.create("private"));
```

## Request and reply through one hub

Two outbound-only nodes can each start with just the same hub key and address.
The hub must accept their lattice traffic and opt in to relaying. With only
one connected relay, both leaves can use it even if neither declares `:pops`.
Each leaf needs the hub's signed `:relay true` advertisement. The hub needs an
authenticated return route to each leaf. In a local test the hub can await
`whenInboundConnectionUpgraded(leafKey)` for each connection.

[PointOfPresenceTest](../src/test/java/convex/p2p/PointOfPresenceTest.java)
shows both directions. Each leaf [publishes](DISCOVERY.md#reading-and-observing-peers)
a public offer in its own signed identity metadata. The example uses the
signing key as the destination after checking that the offer names that node.
The offer and request fields belong to the example. A private service can
instead answer an encrypted query sent to a discovered node key.

Install a non-blocking handler before sending. Check `encrypted()`, the
application payload and the caller's authority before acting. Send a private
reply to `message.sender()` carrying the application's request ID. Match both
that ID and the expected node key at the caller. A timeout leaves the outcome
unknown, so account for duplicate requests before retrying.

## Private bodies

`sendPrivateMessage` completely CAD3-encodes the value and encrypts it to the
destination node key with the existing ECIES wrapper (HPKE Base mode over the
Ed25519-to-X25519 conversion). The outer envelope, including sender,
destination, expiry and ciphertext, is then signed. Relays can route the
message but cannot read or alter the body.

The [CAD052 envelope](https://docs.convex.world/docs/cad/encryption) adds
48 bytes to the encoded value. Ciphertexts over 4 KiB travel as
[CAD3 blob trees](https://docs.convex.world/docs/cad/encoding). Every relay
and the destination must support these trees. Convex 0.8.20 drops private
messages with ciphertexts over 4 KiB. The size limit below includes the
signed envelope and the path, which grows at each relay.

This protects a message to a node key. Application protocols that need
user-level encryption should encrypt to a user-controlled key before handing
the ciphertext to this layer.

## Bounds and trust

The initial protocol applies the following hard bounds:

| Limit | Value |
|---|---:|
| Complete encoded message | 256 KiB |
| Lifetime created by the API | 60 seconds |
| Maximum accepted lifetime | 5 minutes |
| Clock lead | 30 seconds |
| Hops | 8 |
| Relay fan-out | 3 |
| Replay cache | 4,096 signed envelopes |
| Inbound rate per connection | 64 messages/second |
| Inbound rate per node | 1,024 messages/second |
| PoPs per NodeInfo | 16 |

Malformed formats, invalid signatures, duplicate paths, expiry violations and
recent replays are rejected on the node's bounded inbound dispatcher. Repeated
rejections contribute to the existing per-connection circuit-breaker. No point
message is persisted in the lattice or grants authority to update a feed,
follow list or other lattice value; those merges retain their own owner and
signature checks.

## Direct hole punching

Direct hole punching is intentionally not part of this first layer. It can be
added later as a route optimisation: PoPs may introduce two authenticated nodes
and exchange observed endpoint candidates, after which the nodes attempt a
direct transport. Failure must leave the relayed route usable, and a successful
direct connection must still pass the normal node-key challenge before it is
trusted.
