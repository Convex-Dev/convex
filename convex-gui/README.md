# Convex Desktop

[![Maven Central](https://img.shields.io/maven-central/v/world.convex/convex-gui.svg?label=Maven%20Central)](https://search.maven.org/search?q=world.convex)

A full-featured desktop application for developers and power users working with the [Convex](https://convex.world) decentralised network.

![Screenshot](docs/images/convex-desktop.png)

## Features

- **Transaction Execution** - Submit transactions and queries to Convex networks
- **Wallet Management** - Secure key generation and account management
- **Local Network** - Run a local Convex peer cluster for development
- **Network Visualisation** - Real-time view of CPoS consensus and messaging
- **Social** - Experimental public rooms, posts and follows over a P2P node of your own
- **Testing Tools** - Simulations and stress testing capabilities

## Quick Start

### Download

Download `convex.jar` from the [releases page](https://github.com/Convex-Dev/convex/releases).

### Run

```bash
java -jar convex.jar desktop
```

Convex GUI applications install one process-level system tray icon where
supported. Double-clicking the icon or selecting **Open GUI** restores the main
window; **Close** exits through the normal GUI shutdown path. Child windows do
not create additional icons. Headless and unsupported systems simply run without
tray integration. Set `CONVEX_NO_TRAY=1` to disable it explicitly.

On Windows, you can also double-click `convex.jar` if Java is properly configured.

### First run on macOS / Windows

`convex.jar` is not code-signed, so the first time you **double-click** it macOS Gatekeeper
("unidentified developer") or Windows SmartScreen may block it. Launching from a terminal with
`java -jar convex.jar desktop` is not affected. To keep double-clicking:

- **macOS** — right-click `convex.jar` and choose **Open** once, or clear the quarantine flag:
  `xattr -dr com.apple.quarantine convex.jar`
- **Windows** — on the SmartScreen dialog, choose **More info → Run anyway**

This is expected for an unsigned build; signed/notarised installers are tracked as a future improvement.

## Social

**Social** opens a small public social network with no central server. It runs a P2P
node on your machine, and every room, post, profile and follow is lattice data that
nodes share with each other. It is experimental, and everything you do there is public.

- **Sign in** with a key from your key ring, or create one. Your DID is your identity.
  Names are not unique, so the end of the DID is always shown beside them.
- **Rooms** can be read and joined by anyone who has the room's ID. Create one, then
  copy its ID to the people you want there.
- **Timeline** shows text posts selected by your feed and the feeds you follow.
  Reposts keep their original author and time.
- **People** lists everyone your node knows of from your rooms and follows.
- **Network** shows your node and its connections. Connect to a node that others can
  reach and that carries your rooms, such as one run with `convex p2p start --room <id>`.
  There is no built-in one.

The node keeps its data in `~/.convex/social`. Its `node.json5` holds the node's own key
and takes the same settings as [`convex p2p start`](../convex-p2p/README.md#running-a-node).
The node only makes outbound connections unless you set a `port`.

The [new Social graph](../convex-social/docs/SOCIAL_DESIGN.md) replaces the
experimental signed user index. If you used the previous format, keep a
backup of the old store and start with a fresh Social store. There is no
automatic migration.

The same rooms and follows are available from Java, as
[Public rooms](../convex-social/docs/ROOMS.md#public-rooms) describes.

## Building from Source

**Requirements:** Java 21+ (Maven is provided by the checked-in wrapper, `./mvnw`)

```bash
git clone https://github.com/Convex-Dev/convex.git
cd convex
./mvnw -B -T1C install
java -jar convex-integration/target/convex.jar desktop
```

## Resource cleanup

`AbstractGUI` closes registered resources even when one reports an exception.
Subclasses may override `reportReleaseFailure(resource, failure)` to receive the
original exception instead of the default warning log. The handler must not
throw or assume it runs on the Swing event dispatch thread.

## Documentation

- [Lattice views](docs/LATTICE_VIEWS.md) — Swing views bound to domain components, with a runnable example
- [Convex Documentation](https://docs.convex.world)
- [CLI Reference](../convex-cli/README.md)
- [GitHub Repository](https://github.com/Convex-Dev/convex)

## License

Copyright 2019-2025 The Convex Foundation and Contributors

Code in convex-gui is provided under the [Convex Public License](../LICENSE.md).

### Third-Party Licenses

- [Feather Icons](https://github.com/feathericons/feather) - MIT License
- [Material UI Swing](https://github.com/vincenzopalazzo/material-ui-swing) - MIT License
