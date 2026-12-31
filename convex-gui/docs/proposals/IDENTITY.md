# Identity in Convex Desktop

A proposal for how Convex Desktop shows and uses identities. Today the desktop
treats "who you are" as a key pair. This design makes the identity the unit, a
[DID](https://docs.convex.world/docs/cad/did), with a key as the simplest case, so
that a person who only uses keys sees nothing new.

Scope: every identity is still proved with an Ed25519 key in the key ring. Signers
that are not local keys (a signing service, a delegation) and other key types are
outside this design, which keeps room for the first.

## Vocabulary

| Term | Meaning | Source |
|------|---------|--------|
| Identity | A canonical base DID: `did:key`, a hosted `did:key:…:u:alice`, `did:convex`, `did:web` | [CAD043](https://docs.convex.world/docs/cad/did) |
| Key | An Ed25519 key pair held in the key ring | `KeyRing` |
| Binding | Whether a key may sign for an identity | `DIDKeyAuthorizer` |
| Resolution | An identity's DID document, as last fetched | `DIDResolver`, `DIDResolution` |
| Local name | The name the desktop's user gives an identity. Private | `AddressBook` |
| Claimed name | A name an identity publishes about itself | `:id` record, social `Profile` |
| Context | The node or connection a view acts through | `P2PNode`, `Convex` |
| Desktop node | The lattice node the desktop shares between its windows, with its node key and `:local` slot | `AppNode` |

## Principles

These apply the [lattice design principles](../../../convex-core/docs/LATTICE_APPLICATIONS.md#design-principles)
to the desktop.

1. **A key is an identity.** Each key in the key ring is the identity of its
   `did:key`, with nothing to set up. A person who uses only keys never has to
   read or type a DID.
2. **Who, proof and binding stay separate.** An identity says who; a key proves
   it; a binding joins them at the moment of use. None is stored with another.
3. **The desktop answers "can I sign?" as the verifier would.** The binding is
   the same `DIDKeyAuthorizer` predicate that nodes apply to a signature. A view
   that acts through a node or connection asks that context's authoriser. Outside
   any context the desktop uses the Convex default, plus the keys a resolved
   document lists for authentication.
4. **Control is derived, never recorded.** An identity is "yours" while a
   binding accepts a key you hold. Nothing stores that fact, so it cannot go
   stale when a key leaves the key ring or a document changes.
5. **Every name has an owner.** A local name is the user's and is shown as
   given. A claimed name is the subject's claim: it is shown as a claim, always
   beside part of the identifier, and never replaces a local name. A name
   belongs to one exact DID, so a hosted identity never takes the name of the
   key that hosts it. Local names are never published.
6. **Showing is offline.** Displaying or saving an identity starts no network
   request. Resolving one that needs the network is something the user asks for,
   and the result says when and in which context it was read.
7. **Each act is separate.** Saving an identity, following it, connecting to it
   and granting it access are different decisions, and none implies another. A
   name is kept with the identity it names, so naming an identity saves it;
   clearing the name does not remove it.
8. **Context is explicit.** A `did:convex` identifier carries no network
   ([CAD043](https://docs.convex.world/docs/cad/did)), so the desktop keeps the
   network beside it: it is shown with the network it was read from, and what
   the user records about it applies on that network only.
9. **One display, one picker, one field.** No window formats, chooses or parses
   an identity itself.
10. **Using a key never changes the key ring.** A view takes a key for one use
    and gets no more of the secret than the use needs. The use lasts until the
    user picks someone else in that view or closes it, and the view shows
    whether it can sign. Locking the key in the key ring afterwards does not
    end it. A view that signs for anything other than the user's own actions in
    it does so only when the user has turned that on.

## Anatomy

| Part | Responsibility | Lifetime | Owner | Class |
|------|----------------|----------|-------|-------|
| Key ring | Holds the user's keys and their lock state | Process, saved in the key store | Desktop user | `KeyRing` |
| Key access | Hands out a key for one use | One call | Caller | `KeyAccess` |
| Identity | A DID as a value, with the resolution last seen | Value | Whoever holds it | `Identity` |
| Binding | Decides which keys sign for an identity | The context's, or the desktop default | Context | `DIDKeyAuthorizer` |
| Resolver | Reads an identity's document | The context's, or the desktop default | Context | `DIDResolver`: `KEY`, `DIDWebResolver`, `DIDConvex.resolver` |
| Address book | The user's private data about any identity: local name, notes | Persistent | Desktop user | `UserAddressBook`: an `AddressBook` as its own record in the desktop node's `:local` slot, beside the node's `:p2p` record |
| Claimed names | What subjects publish about themselves | Replicated | Each subject | `P2PIdentities`, social `Profile` |
| Desktop node | Hosts the desktop's private and shared lattice state | Process, saved in its store | Desktop user | `AppNode` |
| Names | The local and claimed name known for one identity, cleaned for display | Value | The view's snapshot | `Names` |
| Identity chip | Shows one identity | Component | View | `IdentityChip` |
| Identity picker | Chooses whom to act as in a context | Component | View | `IdentityPicker`, used by Social and the DLFS browser |
| Identity field | Reads an identity the user enters | Component | View | `IdentityField`, used to follow someone and by `AddIdentity` |
| Identities view | Lists the user's identities and contacts | View | Window | To add, as a `LatticePanel` over the address book |

An identity is saved when the address book has an entry for it, which may hold
nothing else. The user's identities are the `did:key` of each key in the key
ring, and every saved identity a binding accepts one of those keys for. Every
other saved identity is a contact. The same list serves both; there is no
separate store of "my identities".

### Contexts

A view acts through one context, which decides whom the user can act as there.
The picker, the chip's status and the signer all ask the same binding.

| Context | The user acts as | Binding | Claimed names |
|---------|------------------|---------|---------------|
| P2P node: the desktop node, or one a window launched | Any identity the node accepts a key for | `P2PNode.getDIDAuthorizer` | Social `Profile`, `:id` record |
| Convex connection | An account on that network | The key the account holds there | None |
| Drives: the desktop node's, or a store file the user opens | A key | Direct keys only, the standard owner rule of `DLFSRegion` | None |
| None | Any identity | `Identity.binding` | None |

A context that accepts direct keys only shows no hosted identity in its picker.
Nothing else is needed to keep an identity out of a place that would refuse its
signature.

### The desktop node

Convex Desktop is a platform for public networks, and a test partner for other
implementations of the shared social and P2P facilities. Its windows share one
node: one node key, one store, one `:local` slot. The node starts and connects
quickly, and what it holds is mainly public and shared. A window may still
launch a node of its own for a purpose such as testing. That node is then the
window's context for binding and resolution, while local names still come from
the user's address book.

Keys are the only thing the desktop keeps confidential, and they are never in
the node's store. What the user keeps for themselves on the node lives in its
`:local` slot, which the node does not publish. That is the whole of the
protection, so `:local` is for convenience data such as names, not for
secrets.

Where a thing sits decides whether it is shared. A component is the same
wherever its cursor sits
([data and merge boundaries](../../../convex-core/docs/LATTICE_APPLICATIONS.md#data-and-merge-boundaries)):
in a published region the node replicates it, and in the node's `:local`
record the same store keeps it and the node neither publishes nor replicates
it. So the desktop needs one store, and no second node or copy for what stays
local.

| What | Where it sits | Shared with other nodes | Today |
|------|---------------|-------------------------|-------|
| Keys | Key ring files; the node key in the node's settings file | Never | In place |
| Node records and identities | `:p2p`, `:id` | Yes | In place |
| Profiles, feeds, follows | `:social` | Yes: those the node wants, from who the user follows | In place |
| Public rooms | `:app`, public rooms | Yes: the rooms the user joined | In place |
| Region drives | `:fs`, each owner's signed drives | Only if the node replicates that region, which it does not unless told to | The region and its components exist; the desktop's node does not have the region yet |
| Local drives | `:local`, under `:drives` | No | In place, the same `DLFSRegion` component |
| Address book | `:local`, under `:address-book` | No | In place |
| Seeds, contacts, blocked and allowed nodes, joined rooms | `:local`, under `:p2p` | No | In place |
| Requests to connect | Memory | No | In place |

The desktop is one configuration of the platform's node, not the only one.
Each choice below is a setting of the underlying modules, which keep the
alternatives for other applications. Where the desktop wants something a
module does not offer, the module gains the option; nothing is removed from a
module because the desktop does not use it.

| Setting | The desktop's choice | Offered today |
|---------|----------------------|---------------|
| Regions the node holds | The P2P module's own and the standard regions, `:fs` first, to work with and test them | No: the node service fixes its regions |
| Replicating a held region | Not unless the user turns it on | No: a node publishes and merges every region it holds except `:local` |
| Store other nodes are served from | The node's own | No: the node service always uses a separate one |
| Listening | Off; this computer only when on | Yes, `port` and `bind` |
| Who may connect in | Nodes the user allows | Yes, `inbound` |
| Signing keys accepted for an identity | Direct keys and hosted identities | Yes, the node's authoriser |
| Store and node key | Kept in the user's `.convex/p2p` folder | Yes, `store` and `keypair` |

The address book moves
to another node as a private replica, with
`AddressBook.mergeReplica`. When the shared node cannot start, for example
because another copy of the desktop holds its store, there are no local names
and every view still works without them.

### Resolving

A key, and an identity hosted by a key, need no resolution. `did:web` is fetched
over HTTPS when the user asks. `did:convex` is resolved locally, from the
`State` of the context:

- A window on a peer the desktop runs reads that peer's consensus state.
- A window on a remote connection has no state of its own. It can copy the
  network's state with `Convex.acquireState`, which brings the whole consensus
  state into a local store. Until it does, a named `did:convex` identity stays
  unresolved there, and an account's key is read with a query, as the account
  bar does.

## What the user sees

- **Chip.** Identicon, label, and what they can do: sign, unlock first, watch
  only, deactivated, not resolved. It has a full form for pickers and lists, and
  a compact form, without the status, for the author of each post in a
  conversation.
- **Label.** The local name if there is one. Otherwise the claimed name, set
  apart as a claim and followed by the short identifier. Otherwise the short
  identifier alone. Names from other people have control, direction and
  invisible characters removed and are cut to a fixed length, so a name can
  neither disguise itself nor push the identifier out of view.
- **Short identifier.** A key's is the start of its public key, as keys are
  shown on the network, so a key looks the same in every window. A hosted
  identity's is the start of the hosting key followed by the hosted part, which
  always stays visible. Any other identity's is its DID.
- **Identicon.** Drawn from the key for a `did:key` and from the DID otherwise,
  so it survives a change of keys and differs between identities hosted by one
  key.
- **Acting as.** Where a view signs, the user picks an identity and the key
  follows from the binding. The picker shows each identity as the chip does,
  with the names the address book and the context know for it, so a view shows
  who is acting once.
- **Accounts.** In a window on a Convex network the identity is the account.
  The account bar shows the key that account holds, as a chip: the user can
  sign, must unlock first, or holds no key for it. Choosing a key by hand
  remains possible.
- **Drives.** The user's drives are kept by the desktop node, shared by every
  DLFS window, in two places: its `:fs` region and its `:local` slot. The
  user chooses which place the browser shows. The
  DLFS browser shows the drives of the owner the user
  picks from their keys, and signs changes with that key. It makes no key of
  its own. With no owner picked it shows every owner's drives, read-only. It
  can show the drives in a store file instead.
  Its WebDAV server shows the same drives to other programs on the computer,
  read-only. Letting those programs change the owner's drives, signed with the
  owner's key, is something the user turns on in the browser, and it ends when
  they pick another owner.
- **Entering someone.** One field accepts a DID. It rejects a DID URL, which
  names a resource of an identity and not the identity. Adding an identity one
  of the user's keys hosts needs no typed DID: the user picks the key and types
  the hosted part.
- **Naming and saving.** Any identity, the user's or another's, can be given a
  local name from its chip, or saved without one. Removing a saved identity is
  its own action.
- **A new key.** Wherever the user can act and holds no key, the same action
  makes one and saves it in the key ring.

## Nodes and connections

The desktop node connects to other nodes, and can let them connect to it. The
platform's [connection capabilities](../../../convex-peer/docs/LATTICE_NETWORKING.md#connection-capabilities)
and [discovery actions](../../../convex-p2p/docs/DISCOVERY.md) apply; the
desktop adds the user's choices.

- **A connection is between nodes.** It proves a node key and nothing about
  the people a node serves. People stay authorised by their signatures on
  what they publish, so an identity hosted by another node's key is shown and
  verified as any other author is.
- **A node is an identity too.** It is shown with the chip of its key's
  `did:key`, and named in the address book like anyone else.
- **Saving a node, connecting out to it and letting it connect in are separate
  acts.** A node the desktop dials is served on that connection, whether the
  user chose it or the node found it through discovery. Nodes that dial in
  are refused unless the user has allowed them.
- **Letting in is off until turned on.** The node listens only when the user
  says so, on this computer alone unless they choose all networks. The user
  then chooses between nodes they allow and anyone.
- **A grant names one node key.** It is kept with the node's admission state,
  beside its blocklist, and never in the address book. A blocked node stays
  out even if allowed.
- **A node that tries and is refused becomes a request.** It is shown once it
  has proved its key, for the user to allow or block. Requests are not kept.
- **What a person publishes about their nodes helps find a node.** It grants
  nothing.

A grant today covers the node's one public view. Other kinds of connection,
such as a client of the node or a peer that shares private data, are separate
grants to design; an allowed node's entry has room to say which it holds.

| Part | Responsibility | Lifetime | Owner | Class |
|------|----------------|----------|-------|-------|
| Listener | Accepts sockets, when turned on | Node run | Desktop user | `P2PNode.listen`, node settings |
| Node proof | Establishes the remote node key | Connection | Platform | Challenge and response |
| Access policy | Who may read, receive updates, push and send messages | Node run | Desktop node | `P2PNode.Inbound`, over `LatticeGroupPolicy` |
| Allowed nodes | Nodes the user lets connect in | Persistent, in the node's `:local` record | Desktop user | `P2PNode.allow`, an `AccessList` beside the blocklist |
| Blocked nodes | Nodes and addresses always refused | Persistent, in the node's `:local` record | Desktop user | `P2PNode.block`, `Blocklist` |
| Requests | Proved nodes that were refused | Node run | Desktop node | `P2PNode.requests`, `ConnectionRequests` |
| User's choices | Applies listening and who is let in to the running node, and keeps them for the next start | Persistent, in the node's settings file | Desktop user | `NodeAccess`, `NodeSettings` |
| Network view | Shows this node and one row for each node asking, connected, allowed or blocked | View | Window | `NetworkPanel` |

## Open questions

- **Names for accounts.** A local name for a `did:convex` identity has to
  record its network, as the hash of that network's genesis state, and show
  only in windows on it. An address book entry is keyed by the DID alone, so
  the same account number on two networks cannot both be named.
- **Drive owners other than keys.** `DLFSRegion` can verify an owner that is a
  DID with a rule the application supplies. The browser could then accept
  hosted identities as owners, with the same binding in its picker and its
  region.
