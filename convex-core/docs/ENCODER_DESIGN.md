# Encoder Design

How `convex-core` turns cells into CAD3 encodings and back. The byte format itself is
specified by [CAD003](https://docs.convex.world/docs/cad/encoding); this document
explains the shape of the Java implementation: why encoding is cell-driven and decoding
is encoder-driven, how encoding lengths and embedding are computed without rendering
bytes, how multi-cell messages are assembled and decoded, and where the store comes
in. Read it before touching `ACell`, `Ref`, `Format`, the encoder hierarchy or
`Message`.

## Key points

- **Encoding is cell-driven, decoding is encoder-driven.** Every `ACell` writes its own
  bytes; an `AEncoder` bound to a store reads them back, so decoded refs are bound to
  the right store with no thread-local state.
- **Encoding length is arithmetic, never rendered.** For every cell,
  `encoding length == calcHeaderLength() + Σ getRef(i).getEncodingLength()`. Cells
  never encode themselves just to measure; `createEncoding()` allocates the exact size
  and panics if the invariant fails.
- **Embedding is a property of the child alone.** A cell whose encoding is at most
  `Format.MAX_EMBEDDED_LENGTH` (140 bytes) is written inline; anything larger is a
  branch written as a 33-byte hash ref. The judgement is always against 140, never
  against the parent's remaining budget.
- **Canonical means CAD3 form, not Java class.** A canonical cell is one whose encoding
  is its CAD3 representation (`Hash` and `AccountKey` are canonical); non-canonical
  Java representations (`VectorArray`, `StringSlice`, derived blobs) delegate every
  encoding question to `getCanonical()`.
- **Length calculation has useful side effects.** Computing a length settles whether
  the cell is embedded (cached on the ref flags) and, for fully embedded trees, its
  memory size (zero), so later persistence and message sizing pay nothing.
- **Bounded recursion.** `getEncodingLength(limit)` passes the remaining budget down
  through each child ref and returns zero as soon as it is exceeded, so deep structures
  cost only as much work as the limit allows.
- **The encoder knows nothing about message limits.** `Format.encodeMultiCell` builds
  an encoding of whatever size the value needs; the `maxSize` overload throws when a
  caller's own limit is exceeded. Choosing limits is the message layer's job.
- **Storeless decode is allocation-free for the common case.** A single-cell message
  with no branches decodes with no map, no temporary store and no extra encoder.
- **Decoders accept only canonical encodings.** Bytes that decode as a cell re-encode
  to exactly those bytes, so decoding never re-encodes to check what it received.

## Encoding path

### Cell responsibilities

Each `ACell` subclass implements `encode(byte[] bs, int pos)` (tag plus fields) and
usually `encodeRaw` (fields only). `getEncoding()` caches the result: the first call
runs `createEncoding()`, every later call returns the same `Blob`. Data structures write
their children through `Ref.encode`, which inlines an embedded child and writes a hash
ref for a branch.

### Encoding length and headers

`ACell.calcHeaderLength()` returns the number of bytes a cell contributes beyond its
child refs: the tag, VLQ counts, inline primitive fields and any structural bytes.
`getEncodingLength()` then sums the header with each child's `Ref.getEncodingLength()`,
which is the child's own encoding length when embedded and 33 otherwise. This is the
one invariant every cell must satisfy, and `ObjectsTest` checks it for every sample
value.

Composite cases follow the same rule. A `Syntax` header includes its inline metadata
map; a `List`, closure or record encodes a vector body under its own tag, so its header
is the vector's header plus the tag difference. A cell whose canonical form differs from
its Java representation returns the canonical cell's answer.

`getEncodingLength(int limit)` is the bounded variant. It threads the remaining budget
through each `Ref.getEncodingLength(limit)` and exits with zero the moment the running
total passes the limit. The embedding check uses it with `MAX_EMBEDDED_LENGTH`, so
deciding whether a 10 MB map is embedded looks at a handful of bytes, never the whole
structure.

### Embedding and refs

A ref's embedded status is cached in its flags (`KNOWN_EMBEDDED_MASK` and
`NON_EMBEDDED_MASK`), so the question is answered at most once per ref. When a full
length calculation finds that a cell and every descendant are embedded, the cell's
memory size is set to zero as well: a fully embedded tree occupies no storage of its
own because it always travels inside its parent.

### Canonical and non-canonical cells

`isCanonical()` answers whether this Java object's encoding is the CAD3 encoding of
the value. Non-canonical cells exist for performance (`VectorArray` for cheap appends,
`StringSlice` and `ADerivedBlob` for zero-copy views) and must delegate encoding
length, ref counts and refs to `getCanonical()`. Typed blobs such as `Hash` and
`AccountKey` are canonical: they are already in CAD3 form, and `toCanonical()`
returns the same object.

Use `Blob` for a contiguous encoding buffer, even when it holds a large multi-cell
message. Use `ABlob` for a binary value read from a cell or store. CAD3 writes up
to 4,096 bytes directly in the blob's cell. Above that size the canonical form is
a `BlobTree`. Full multi-cell encoding and persistence traverse its children even
when given a flat input. Check the logical length against the application's limit
before calling `toFlatBlob()` on a received value.

At a generic persistence call, give the input the type of the value. For example,
`Cells.persist` can return a tree for a large flat buffer. With a `Blob` argument
and a `var` result, Java can insert a cast back to `Blob` that fails at runtime.

```java
ABlob value = Blob.wrap(bytes);
var stored = Cells.persist(value, store); // inferred as ABlob
```

## Decoding path

### Encoder hierarchy

```
AEncoder<T>                         Format-independent base; owns DecodeState
  └── CAD3Encoder                   CAD3 types: data structures, signed data, numerics
        └── CVMEncoder              CVM types: ops, transactions, consensus records
```

`AEncoder.DecodeState` is a mutable cursor over the backing `byte[]` (position, limit
and a count of branch refs met so far). Reads advance it, so there is no manual
position arithmetic in the decoders. Tag dispatch happens in `read(DecodeState)`, with
`CVMEncoder` overriding the coded-data, dense-record and extension branches to produce
CVM-specific cells.

### Canonical decoding

CAD003 makes a byte sequence a valid encoding only if some cell encodes to exactly
those bytes, and requires a decoder to reject every other sequence. Each reader
therefore accepts only the canonical encoding of the cell it returns. Doubles fit the
rule: every 64-bit pattern, each NaN included, is the encoding of a distinct value.

Decoding relies on this rather than checking it. A child cell decoded from a
multi-cell message takes its received bytes, and their hash, as its encoding and value
ID; an inline cell's encoding length is the number of bytes it consumed, which settles
whether it was entitled to be inline without measuring it. A reader that accepted a
second form of some value would give that value two IDs, and peers holding different
forms would disagree about it. `CanonicalDecodeTest` checks the property over every cell
of the committed genesis, Belief and DLFS snapshots, mutations of a spread of them by
class and length, and every one- and two-byte sequence; a new cell type needs seeds
there.

### Store binding

Every `AStore` constructs its own `CVMEncoder`, and `readRef` builds hash refs against
that store. The store is a field on the encoder, set at construction; nothing in the
decode chain consults a thread-local. The static `CVMEncoder.INSTANCE`, which has no
store, is the entry point for decoding complete values outside any store.

### Cached representations and typed access

A value's encoding and hash identify it; its Java class does not. A generic
`ExtensionValue` with the address tag and an `Address` represent the same value.
Likewise, generic CAD3 records and coded values may represent CVM transactions,
functions and operations. Raw refs and collections can contain either form,
including inside a cached parent. A Java generic parameter such as `Ref<Address>`
does not prove which representation is present.

`CVMEncoder.specialise(value)` provides a shallow CVM view using the same tag
dispatch as decoding. It returns existing CVM representations unchanged, preserves
child references, and does not serialise or recursively rebuild the tree. Unknown
tags remain generic. Specialisation is not full validation of executable code or
state: typed consumers must still apply their normal validity checks.

At typed access points, use `RT.ensureAddress`, `RT.ensureTransaction`,
`RT.ensureFunction`, `Ops.ensureOp`, or `RT.ensureCVM(value, ExpectedClass.class)`.
These return null for a mismatched type. Address coercion accepts the equivalent
address-tagged extension, but does not implicitly convert numbers or blobs.
Typed getters handle children as they are accessed. Schema-specific blob types
such as `AccountKey` still need their own coercion (`RT.ensureAccountKey`).

CVM predicates, casts and printing use the interpreted value. For example, an
address-tagged extension prints as `#17` and supports the same `long` conversion
as an `Address`. A generic dense record is not a map just because its Java base
class is `AMap`: it must specialise to a known CVM maplike record. Operations and
functions are not maps, and unrecognised CAD3 records remain opaque to CVM map
operations. Their raw encodings and generic Java access remain available.

Compiling precompiled operations remains a shallow pass-through (CAD008).
Execution checks operand types when they are accessed and reports malformed
operands as CVM errors. Conversion and compilation do not validate an entire
subtree or resolve unselected branches. Generic, specialised and cached forms
must produce the same result, state, error and Juice usage.

Default store decoding uses `CVMEncoder`, including specialisation of a cached
top-level value. Embedded encodings probe the cache only when their content hash
is already available; decoding never computes that hash merely for lookup, and
never automatically admits embedded values. A non-embedded branch ref whose hash
the store's cache holds takes the cached ref, and its value, as it is decoded; other
branch refs resolve through the store when first used. Explicit
persistence of an embedded root is separate: it remains legal and produces a
store-owned ref. Raw store/ref lookup remains value-oriented and does not promise
a particular Java representation. Use the typed access helpers at that boundary.

Record fields required to be small scalar values are checked for embedding before
dereferencing. A branch in such a field is a different generic CAD3 shape, not a
reason to fetch data while interpreting the record. Legitimate compound fields
remain lazy, so multi-cell decoding can resolve their branches before access.

### Storeless decode

A storeless encoder cannot create a store-backed ref, so each encoder class keeps a
singleton bound to `NullStore`. Refs decoded through it are placeholders that are either
replaced by child cells carried in the same message or reported as missing with
`PartialMessageException`. That exception means the bytes are well formed but the
message is partial: a store is required to decode it. Store-bound decode never throws
it; unresolved branches simply remain lazy refs into the store.

## Multi-cell encoding

Network messages carry a top-level cell followed by VLQ-prefixed encodings of its
branches, so a receiver can rebuild a complete value without a store. This format is
shared with the lattice node protocol described in
[CAD036](https://docs.convex.world/docs/cad/lattice_node).

### Encoding

`Format.encodeMultiCell(cell, everything)` writes the top cell and then either every
reachable branch (`everything` true) or only the novelty the caller has chosen. It has
no size limit of its own. `encodeMultiCell(cell, everything, maxSize)` throws
`IllegalArgumentException` before allocating if the result would exceed `maxSize`
(zero or negative means unlimited). `encodeDataResult` wraps the same logic for
`Result` payloads.

Limits belong to callers. `Message.getMessageData()` applies
`CPoSConstants.MAX_MESSAGE_LENGTH`; transports refuse a message whose encoding fails
that check rather than sending a truncated one. Anything that must reply within a
smaller bound decides what to include from `getMemorySize()` first, then encodes once;
speculatively encoding a large value to see whether it fits is a denial-of-service
risk, and `Message.createDataMessages` exists to split the remainder into bounded
follow-up messages.

### Decoding

`AEncoder.decodeMultiCell(Blob)`:

1. Choose the reader: the encoder itself when store-bound, the `NullStore` singleton
   when storeless.
2. Read the top cell.
3. If the data is consumed and no branch refs were met, return it. A store-bound
   decoder also returns here when branches were met, because they resolve lazily.
4. Otherwise read the child cells into a map keyed by hash and replace branch refs
   with the decoded children. Each child's hash is taken from its received bytes
   first: a cell the store's cache holds under that hash is reused, specialised like a
   decoded one, instead of being decoded again. Storeless decode throws
   `PartialMessageException` for any branch not in the map.

Decoded keys, signatures, blobs, strings and branch hashes are views of the bytes they
were read from. So that a cell kept after a message holds only its own bytes, never the
whole message, the top cell is read again from a copy of its own bytes when children
follow it, and each child that is decoded is decoded from a copy of its own, which
becomes its encoding.

`Message` exposes two accessors: `getPayload()` returns the cached payload or null and
never decodes; `getPayload(store)` decodes on demand, storelessly when `store` is null
(complete messages, client side) or against the store when given (partial messages,
peer side).

## Where the code lives

| Concern | Location |
|---|---|
| Length invariant, embedding, caching | `convex.core.data.ACell`, `convex.core.data.Ref`, `convex.core.data.Format` |
| Encoder hierarchy | `convex.core.data.AEncoder`, `convex.core.data.CAD3Encoder`, `convex.core.cvm.CVMEncoder` |
| Storeless decode | `convex.core.store.NullStore`, `convex.core.exceptions.PartialMessageException` |
| Multi-cell encode | `Format.encodeMultiCell`, `Format.encodeDataResult` |
| Message limits | `convex.core.message.Message`, `convex.core.cpos.CPoSConstants` |
| Tests | `EncodingTest`, `ObjectsTest`, `MessageTest`, `FormatFuzzTest`, `AdversarialDataTest`, `CanonicalDecodeTest` |

## Related

- [CAD003 Encoding Format](https://docs.convex.world/docs/cad/encoding) — the normative byte format.
- [CAD036 Lattice Node](https://docs.convex.world/docs/cad/lattice_node) — message framing and value encoding on the lattice protocol.
- `cad3-encoding` skill under `.claude/skills/` — conventions when changing encoding code.
- `convex-peer/docs/MESSAGING.md` — how messages move between peers and clients.
