# Convex Peer

[![Maven Central](https://img.shields.io/maven-central/v/world.convex/convex-peer.svg?label=Maven%20Central)](https://search.maven.org/search?q=world.convex)
[![javadoc](https://javadoc.io/badge2/world.convex/convex-peer/javadoc.svg)](https://javadoc.io/doc/world.convex/convex-peer)

Peer server implementation and networking layer for the [Convex](https://convex.world) decentralised network.

## Features

- **Peer Server** - Full peer node implementation for participating in Convex consensus
- **Binary Protocol** - Efficient binary messaging protocol for peer-to-peer communication
- **Netty Networking** - High-performance async I/O for network operations
- **State Synchronisation** - Automatic state sync and belief propagation
- **Lattice Node** - Lightweight `NodeServer` for syncing lattice data regions

## Installation

### Maven

```xml
<dependency>
    <groupId>world.convex</groupId>
    <artifactId>convex-peer</artifactId>
    <version>0.8.20</version>
</dependency>
```

### Gradle

```groovy
implementation 'world.convex:convex-peer:0.8.20'
```

## Usage

### Running a Peer Programmatically

```java
import java.util.HashMap;
import java.util.Map;

import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.Keyword;
import convex.peer.API;
import convex.peer.Server;

// Generate or load peer key pair
AKeyPair keyPair = AKeyPair.generate();

// Configure and launch peer
Map<Keyword, Object> config = new HashMap<>();
config.put(Keywords.KEYPAIR, keyPair);
Server server = API.launchPeer(config);

// Server is now participating in consensus
```

With no `:state` or `:source` configured the peer starts from a fresh genesis
state, i.e. its own independent network. Further config keys (`:port`,
`:store`, `:url` etc.) are documented on `convex.peer.API.launchPeer`. For a
throwaway local test network, `API.launchPeer()` with no arguments generates a
key pair and genesis state automatically.

### Embedding a peer without a listener

An embedding can run consensus, submit transactions and issue queries in
the same JVM without opening a TCP or TLS listener. This example starts a
temporary single-peer network with a fresh key and no automatic outbound
connections. Closing it discards the ledger.

```java
import java.util.Map;
import convex.api.Convex;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.store.MemoryStore;
import convex.peer.API;
import convex.peer.Config;
import convex.peer.Server;

try (var store = new MemoryStore();
     Server peer = API.launchPeer(Map.of(
         Keywords.KEYPAIR, AKeyPair.generate(),
         Keywords.STORE, store,
         Keywords.PORT, Config.NO_LISTENER,
         Keywords.OUTGOING_CONNECTIONS, 0,
         Keywords.AUTO_MANAGE, false));
     var client = Convex.connect(peer)) {
    System.out.println(client.querySync("(+ 1 2)").getValue());
}
```

`Convex.connect(peer)` opens an in-process client without an account or
signing key. Supply a separate address and key pair for signed transactions.
The embedding owns the peer's lifetime and any store it supplies.

With `Config.NO_LISTENER` (`-1`), `getPort()`, `getTLSPort()` and
`getHostAddress()` return null. Configuring a TLS port at the same time
fails launch. Listener configuration leaves outbound networking independent.
An explicit bootstrap source or outbound connection can still contact a peer.

For local TCP clients, replace the port setting with `Keywords.PORT, 0`
and add `Keywords.BIND_ADDRESS, "127.0.0.1"`. Read the assigned port with
`peer.getPort()`. An explicit IP literal applies to both TCP and optional
TLS listeners. Omitting the address binds to all interfaces. Port zero
requests an ephemeral listener. Omitting the port tries the default peer
port first.

These options require a build with `Config.NO_LISTENER`. The stock 0.8.20
peer ignores `:bind-address`. Embedders supporting multiple runtime versions
should check for the marker before launching either configuration.

### Restoring a peer

Use the desktop **Restore Backup** tab or `Server.fromBackupFile(keyPair, path)`.
The backup must name the matching peer key. A CAD3 backup uses a temporary
store by default. An Etch snapshot opens in place, so subsequent edits change
that file. To keep the snapshot separate, supply a different target Etch file.
Restore preserves other root entries and refuses an occupied peer slot, even
one containing nil. Add a bootstrap address only if you want to dial that peer.

### Connecting to a Peer

```java
import convex.api.Convex;
import convex.core.Result;

// Connect to remote peer (anonymous connection, suitable for queries)
Convex convex = Convex.connect("peer.convex.live:18888");

// Submit query
Result result = convex.querySync("(balance #11)");
```

`convex.api.Convex` also supports asynchronous queries (`query(...)` returning
a future) and signed transactions once an address and key pair are set.

Ordinary queries work with zero-balance accounts and use a balance-independent
Juice allowance within the peer's execution limit. This is also the behaviour of
the GUI's Query mode. Query results report execution Juice without charging coins
or committing state.

Use `simulate(transaction)` or `simulateSync(transaction)` for transaction
accounting, including balance and memory checks and estimated costs. Supply the
transaction's intended origin and sequence; simulation does not advance the client
sequence or require a key. It does not validate signatures or sequence numbers,
and the estimate reflects the peer snapshot and execution limit at that time.
The existing transaction-payload query protocol remains supported for compatibility.

### Optional TLS Transport

Unqualified addresses and `tcp://` use native TCP, the default transport.
`tls://` carries the same binary messages and framing over TLS:

```java
Convex convex = Convex.connect("tls://peer.example:18889");
```

When the expected peer key is known, it is the TLS trust anchor:

```java
ConvexRemote convex = ConvexRemote.connect(
    URI.create("tls://203.0.113.10:18889"), expectedPeerKey);
```

The server certificate must be signed directly by that Ed25519 peer key.
Hostname and IP matching are unnecessary in this mode; expiry, certificate
usage and cryptographic checks still apply. The TLS handshake proves possession
of the certificate's private key, which can be separate from the peer signing
key. Consensus and lattice connection managers select this policy automatically
when dialling a known peer. A failed key check never falls back to public-CA or
hostname authentication.

The CLI accepts the same endpoint with `--host tls://peer.example:18889`,
including as a peer's initial sync source. An explicit `--port` overrides the
endpoint's port. Advertised peer URLs retain their transport scheme when dialled.

To add a TLS listener alongside a peer's TCP listener, set `peer.tlsPort` in
the JSON5 configuration:

```json5
{ peer: { port: 18888, tlsPort: 18889 } }
```

The programmatic equivalent is `config.put(Config.TLS_PORT, 18889)` before
`API.launchPeer(config)`. Port `0` requests an available port; retrieve it with
`server.getTLSPort()`. Omitting `tlsPort` leaves TLS disabled.

The listener uses the JVM's default `SSLContext`. Configure its certificate and
private key using the `javax.net.ssl.keyStore`, `javax.net.ssl.keyStoreType`
(e.g. `PKCS12`) and `javax.net.ssl.keyStorePassword` system properties before
starting the JVM's TLS services. For known-peer connections, this keystore must
contain a peer-signed certificate and its matching TLS private key. Applications
can issue the certificate with
`CertUtils.signPeerCertificate(peerKey, tlsPublicKey, notBefore, notAfter)`;
the validity bounds are `Instant` values. Issuance and renewal are operator-owned.

Clients without an expected peer key use the JVM's trusted certificate
authorities, or a private trust store configured with `javax.net.ssl.trustStore`,
`javax.net.ssl.trustStoreType` and `javax.net.ssl.trustStorePassword`. In this mode
the certificate must also match the endpoint's hostname or IP address. This
includes CLI connections specified only with `--host`. TLS failures never fall
back to TCP.

Applications can instead supply an `SSLContext` with `Config.TLS_CONTEXT` on
the server or `ConvexRemote.connect(uri, Transports.tls(context))` on the client.
`Transports.tls(expectedPeerKey)` explicitly selects peer-key authentication.
TLS does not bypass protocol admission: signed messages and CAD15
challenge/response verification retain their existing roles.

The small [transport extension point](docs/MESSAGING.md#36-transport-selection-and-tls)
allows other message transports later. HTTPS is not yet a built-in transport.

## Architecture

| Component | Description |
|-----------|-------------|
| `Server` | Main peer server managing consensus and client connections |
| `Convex` | Client API (`convex.api`) for queries and transactions against a peer |
| `ConnectionManager` | Manages peer-to-peer network connections |
| `BeliefPropagator` | Handles CPoS belief propagation protocol |
| `NodeServer` | Lattice node (`convex.node`): replicates an assembled `LatticeHost` and notifies propagator groups |
| `LatticeNode` | Optional TCP networking for a host: owns the server, listener and dynamic propagator groups |
| `LatticeListener` | Application-owned inbound TCP transport with pluggable connection handlers and standard group routing |
| `LatticePropagator` | Owns one filtered serving view, protocol endpoint and external route set |
| `LatticeConnectionManager` | Maintains explicit peers, bounded discovered candidates and authenticated routes for one propagator; discovery schemas live in application modules |

## Lattice Node

Alongside the consensus peer, this module provides a lightweight node server
for lattice data regions — values that merge like CRDTs rather than passing
through CPoS consensus. `NodeServer` (in `convex.node`) replicates an assembled
`LatticeHost`, which owns persistence and durability, while its applications own
merge semantics; `LatticePropagator` handles CAD036 messages and routes; and the
application-owned `LatticeListener` provides the standard inbound TCP transport.
None interprets application paths or records; the `convex-p2p` module layers
node discovery, social selection and PoP routing on them.

For ordinary TCP networking, wrap an assembled host in `LatticeNode`:

```java
host.addApplication(app);
try (var network = new LatticeNode<>(host, NodeConfig.localNetwork())) {
    network.setIdentity(nodeDID, nodeKey); // configured did:key and its signing key
    var group = network.createPropagator();
    network.serveAllInbound(group); // explicitly make this view available to inbound connections
    network.launch();

    // Use the application, connect peers, or add/remove groups while running.
    app.sync();
    host.sync();
}
```

New groups prove the configured node key with a challenge signer, which signs
only lattice challenges, so they never hold the key pair; without an identity
they have no transport key. For an indirect DID, supply the authoriser as the
third argument to `setIdentity`, which also takes a `ChallengeSigner` in place of
the key pair. A group can override its own identity. Changing the node default
affects future groups only.

The default incoming handler needs no custom code. Embedders can optionally
install one handler per connection to reject messages, wrap the standard lattice
handler, or serve application traffic directly without a propagator. See
[incoming connection handlers](docs/LATTICE_NETWORKING.md#incoming-connection-handlers)
for the defaults, examples and lifecycle contract.

The node closes its listeners, groups and server, leaving the host and its
caller-owned store usable. A service shuts down with
`try (store; host; network) { app.sync(); host.checkpoint(); }`, so the network
sends the final checkpoint to peers as it closes; see [shutdown](docs/SHUTDOWN.md).
A host sync persists and schedules propagation;
group announcement completes asynchronously. See the
[reading-list example](src/test/java/convex/node/app/ReadingListApplicationTest.java)
for a complete exchange with authenticated peer admission and staged publication,
and the [mail example](src/test/java/convex/node/app/MailDeliveryTest.java) for
path-specific pulls with separate node and user identities.

The underlying components remain available for custom transport assembly:

- **Construction** - Assemble a `LatticeHost` with its applications
  (`RelayHost.open` covers the relay case: one live application over a whole
  lattice), construct the `NodeServer` from it with an optional `NodeConfig`,
  then call `launch()`.
- **Transport composition** - Create `LatticeListener` separately, register the
  eligible propagators, install a selector, and close it before `NodeServer`.
- **Configuration** - `NodeConfig` contains standard
  listener and application advertisement settings, but each component consumes
  only its own fields. Each independently
  constructed `LatticePropagatorConfig` controls one group's routes, protocol
  queue, acquisition and publication limits.
- **Bounded inbound path** - Inbound messages are admitted to a bounded queue
  sized by the selected group's `LatticePropagatorConfig`; decode and merge run
  on a dispatcher thread off the network I/O thread, and a full queue applies
  backpressure to the connection.
- **Propagators** - Each `LatticePropagator` owns a store and a
  `LatticeFilter` which projects values before they are announced or broadcast,
  restricting the published view. Inbound acquisition can still populate that
  store with cells outside the publication filter. Contained failures are
  available through `getStatus()` and `nextFailure()`.
- **Inbound policy** - `LatticeListener.setSelector` assigns each inbound
  connection to exactly one propagator, which determines both the query view
  and the store used for acquisition. No default policy is installed: inbound
  lattice traffic is denied until the operator sets one.
- **Group removal** - Unregister a group from each listener with
  `unregisterPropagator`, then call `NodeServer.removePropagator` to drain and
  close it while the node and other groups remain live. Stores stay caller-owned.
  See [group removal](docs/LATTICE_NETWORKING.md#removing-a-group-while-the-node-runs).

## Documentation

- [Lattice Networking Responsibilities and Trust Boundaries](docs/LATTICE_NETWORKING.md)
- [Delta Propagation, Backpressure and Memory Bounds](docs/PROPAGATION.md)
- [Lattice Persistence and Node Configuration](docs/PERSISTENCE.md)
- [Lattice Service Shutdown](docs/SHUTDOWN.md)
- [Javadoc API Reference](https://javadoc.io/doc/world.convex/convex-peer)
- [Convex Documentation](https://docs.convex.world)
- [Running a Peer](https://docs.convex.world/docs/convex-peer)

## Building from Source

```bash
git clone https://github.com/Convex-Dev/convex.git
cd convex
./mvnw -B -T1C install -pl convex-peer -am
```

## License

Copyright 2019-2025 The Convex Foundation and Contributors

Code in convex-peer is provided under the [Convex Public License](../LICENSE.md).
