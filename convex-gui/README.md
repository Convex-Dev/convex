# Convex Desktop

[![Maven Central](https://img.shields.io/maven-central/v/world.convex/convex-gui.svg?label=Maven%20Central)](https://search.maven.org/search?q=world.convex)

A full-featured desktop application for developers and power users working with the [Convex](https://convex.world) decentralised network.

![Screenshot](docs/images/convex-desktop.png)

## Features

- **Transaction Execution** - Submit transactions and queries to Convex networks
- **Wallet Management** - Secure key generation and account management
- **Local Network** - Run a local Convex peer cluster for development
- **Network Visualisation** - Real-time view of CPoS consensus and messaging
- **P2P Node** - A node of your own that runs while Convex Desktop is open, and connects to others you choose
- **Social** - Experimental public rooms, posts and follows over that node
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

## P2P node

Convex Desktop runs one P2P node, which its windows share. It starts and stops with the
application, and the line at the bottom of the launcher shows whether it is running, how
many nodes it is connected to and how many ask to connect. It contacts no one until you
connect it to a node.

**Network** opens a view of the node, which is also a tab in **Social**:

- **Connect...** connects your node to another by its address.
- **Let nodes connect...** listens for connections from other nodes, on a port you choose.
  It is off until you turn it on. Choose whether the nodes are run by programs on this
  computer, or by any computer that can reach this one. **Copy address** then copies what
  the other side enters to connect to you, and **Stop** closes the port and the
  connections made through it.
- **Who may connect** is decided by you, one node at a time, unless you tick **Let any node
  connect**. A node you have not allowed is refused, and appears at the top of the list
  asking to connect once it has proved its key. **Allow** lets it in, and it comes back by
  itself within a few seconds. **Block** refuses it for good, whatever else you choose.
- The list shows each node you are connected to and which side opened the connection. Your
  node also dials nodes it learns of from others, and serves those on the same connection.
  Connected nodes share the public data they carry, such as rooms and posts. Your address
  book and your [drives](#lattice-filesystem) stay private: your node neither sends them
  nor lets other nodes request them.

The node keeps its data in `~/.convex/p2p`. Its `node.json5` holds the node's own key,
separate from the keys in your key ring, and takes the same settings as
[`convex p2p start`](../convex-p2p/README.md#running-a-node), except that `inbound` is
`"allowed"` unless set. **Network** keeps what you choose there under `port`, `bind` and
`inbound`. That rewrites the file, which keeps your other settings but not comments.

Only one copy of Convex Desktop can use the folder at a time. A second copy runs without a
node, and so without your address book and drives, and opening a window that needs the node
tries to start it again.

The Peer Manager window runs peers of its own.

## Social

**Social** opens a small public social network with no central server. Every room, post,
profile and follow is lattice data that your [P2P node](#p2p-node) shares with others. It
is experimental, and everything you do there is public, except the names you give others.

- **Sign in** as any key in your key ring, or create one. Your DID is your identity. An
  identity that one of your keys hosts, such as an agent's `did:key:…:g:scout`, is offered
  too once you add it with **Add identity...**.
- **Names** are not unique. One that someone claims for themselves is shown in italics
  beside the start of their key. You can give anyone a name of your own instead, which
  only you see. It is kept in the private address book on your node.
- **Rooms** can be read and joined by anyone who has the room's ID. Create one, then
  copy its ID to the people you want there.
- **Timeline** shows text posts selected by your feed and the feeds you follow.
  Reposts keep their original author and time.
- **People** lists everyone your node knows of from your rooms and follows.
- **Network** shows your [P2P node](#p2p-node) and its connections. Connect it to a node
  that others can reach and that carries your rooms, such as one run with
  `convex p2p start --room <id>`, or let the other node connect to yours. There is no
  built-in one.

Closing the window signs you out. Your node goes on carrying your rooms and the people you
follow until Convex Desktop closes.

The [new Social graph](../convex-social/docs/SOCIAL_DESIGN.md) replaces the
experimental signed user index. If you used the previous format, keep a
backup of the old store and start with a fresh Social store. There is no
automatic migration.

The same rooms and follows are available from Java, as
[Public rooms](../convex-social/docs/ROOMS.md#public-rooms) describes.

## Lattice Filesystem

**Lattice Filesystem** opens your drives, which your [P2P node](#p2p-node) keeps. They are
private to you: other nodes cannot see them. It is experimental.

- **Owner:** each drive belongs to one of your keys. Pick the key to see its drives and
  change them, or use **New Key** to create one. If the key is locked, you can look at its
  drives, and **Unlock...** lets you change them.
- With no owner picked, you see every drive in the store, read-only.
- **WebDAV:** the address at the foot of the window opens the same drives in other programs
  on your computer. It asks for no password, so any program there can read them, but none can
  change them.
- **Changes by other programs:** tick **Let other programs on this computer change these
  drives** to allow them. Any program on your computer can then change the owner's drives,
  signed with their key, until you untick it, pick another owner or store, or close the window.

- **Store files:** **File > Open Store File...** shows the drives in a store file instead,
  such as `~/.convex/dlfs/dlfs.db`, where the desktop kept drives before. **File > Your
  Drives** goes back.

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
