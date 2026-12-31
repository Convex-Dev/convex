# Convex Core

[![Maven Central](https://img.shields.io/maven-central/v/world.convex/convex-core.svg?label=Maven%20Central)](https://search.maven.org/search?q=world.convex)
[![javadoc](https://javadoc.io/badge2/world.convex/convex-core/javadoc.svg)](https://javadoc.io/doc/world.convex/convex-core)

The foundational library for the [Convex](https://convex.world) decentralised network, providing the virtual machine, consensus algorithm, and core data structures.

## Features

- **Convex Virtual Machine (CVM)** - Lambda calculus-based execution environment for smart contracts
- **Convergent Proof of Stake (CPoS)** - Energy-efficient consensus algorithm
- **Immutable Data Structures** - Lattice-based structures optimised for decentralised systems
- **Etch Database** - High-performance persistent storage layer
- **Cryptography** - Ed25519 signatures and secure hashing utilities

## Installation

### Maven

```xml
<dependency>
    <groupId>world.convex</groupId>
    <artifactId>convex-core</artifactId>
    <version>0.8.21</version>
</dependency>
```

### Gradle

```groovy
implementation 'world.convex:convex-core:0.8.21'
```

## Usage

Use `convex-core` directly when you need to work with Convex data structures locally without network connectivity:

```java
import convex.core.data.*;
import convex.core.lang.*;

// Work with immutable data structures
AVector<CVMLong> vec = Vectors.of(1L, 2L, 3L);
AMap<Keyword, ACell> map = Maps.of(Keyword.create("name"), Strings.create("Alice"));

// Execute CVM code locally
Context ctx = Context.create(state, address);
ctx = ctx.eval(Reader.read("(+ 1 2 3)"));
ACell result = ctx.getResult();  // Returns 6
```

### Looking up matches

`IIndex<K,V>` looks up zero or more values by a complete key or a supported
prefix. Key components and values are CVM cells. Maps (including `Index` and records),
sequences and sets already implement it through `IAssociative`.

```java
IIndex<AString,CVMLong> scores = Maps.create(Strings.create("Ada"), CVMLong.ONE);
scores.forEachMatch(Strings.create("Ada"), System.out::println);

// A single key can also match several values.
AMap<AString,AVector<CVMLong>> teams = Maps.create(Strings.create("blue"), Vectors.of(1L, 3L));
ISingleIndex<AString,CVMLong> members = team -> teams.getOrDefault(team, Vectors.empty());
for (CVMLong id : members.getMatches(Strings.create("blue"))) {
    System.out.println(id);
}
```

Use `ISingleIndex` for one key component. For composite keys, implement
`IIndex.getArity()` and `getMatchesForKeys(ASequence<? extends K> keys)`.
Both `getMatchesForKeys` and `forEachMatchKeys` accept a CVM vector, list
or Java array. `getMatches(vector)` treats the vector as one key, while
`getMatchesForKeys(vector)` uses its elements as key components.

You can reuse a key array after the call, even when iteration is lazy.
The default array lookup copies the components into a vector. Single-key
and segmented indexes read arrays and sequences directly.

`getArity()` counts the components of a complete key. By default
`hasArity(n)` accepts only that count. For a shorter key, check
`hasArity(n)` before passing the first `n` components. A function can
also support more arguments than the index has keys. For example, a map
function accepts a default as a second argument and its index takes one key.

`ISegmentedIndex` supports all leading prefixes. For an index on
`[country city surname]`, an empty array selects every match, `[country]`
selects one country and `[country city]` selects one city within it.
`getSubIndex(country)` returns the index on `[city surname]` for that
country or Java `null` for a missing segment. Prefix lookups preserve
repeated values. A nil component can select a nil key where the underlying
index supports one.

`SegmentedIndex` gives a read-only view of an existing `Index` whose keys
concatenate fixed-width byte strings. For example, given 72-byte keys
containing two hashes and an eight-byte position, use

```java
var view = SegmentedIndex.create(data, 32, 32, 8);
view.forEachMatch(firstHash, visitor);
var group = view.getMatchesForKeys(Vectors.of(firstHash, secondHash));
var exact = view.getMatchesForKeys(Vectors.of(firstHash, secondHash, positionBlob));
```

Matches follow byte order. Only keys of the configured total length participate.
Nil and wrong-width components yield no matches. Each width must be positive
and the total must fit the [255-byte Index key limit](https://docs.convex.world/docs/cad/encoding).
For longer logical keys, an outer `ISegmentedIndex` can store child indexes
as values and return a view of the selected child from `getSubIndex`.
Each physical index has its own byte limit.

### Uniqueness and ordering

`IUniqueIndex` is a marker for at most one match per complete key. A prefix
may match many values, and different keys may share a value. The marker
doesn't prescribe what happens on a conflicting write. Associative structures,
their data functions and `SegmentedIndex` provide this guarantee.

`IOrderedIndex` exposes a `comparator()` and visits a half-open range with
`forEachRange(lower, upper, visitor)`. The comparator determines which keys
are equivalent and which bound comes first. The visitor receives a key and
value for each match. Numeric positions such as `Index.seek` are optional.

- `AHashMap` is unique. Its traversal follows hashes.
- `Index` is unique and ordered by its effective key bytes.
- `SegmentedIndex` orders the current component by bytes. Call
  `getSubIndex(first)` to range over the next component for a fixed prefix.
  The visitor receives the current component as a blob.

### Experimental persistent ordered trees

`AOrderedTree<K,V>` adds immutable updates, lower-bound search and positional
access to a unique, ordered single-key index. `BTree` implements it as a
persistent B+ tree. `OrderedIndex.create` retains the read-only snapshot API
and uses the same tree.

```java
AMap<CVMLong,AString> names = Maps.of(1L, "Ada", 2L, "Grace", 3L, "Lin");
var byId = java.util.Comparator.comparingLong(CVMLong::longValue);
var order = byId.reversed();
var descending = BTree.create(names, order);
// Visits 3 and 2, in that order.
descending.forEachRange(CVMLong.create(3), CVMLong.ONE, (id, name) -> System.out.println(name));
var edited = descending.assoc(CVMLong.create(4), Strings.create("Sam")).dissoc(CVMLong.ONE);
long rank = edited.seek(CVMLong.create(3));  // 1
var entry = edited.entryAt(rank);           // [3 "Lin"]
var page = edited.slice(0, 2);               // first two entries in this order

// Retain this root in application state. Reopen with the same ordering.
AVector<ACell> root = edited.getData();
BTree<CVMLong,AString> reopened = BTree.wrap(root, order);
```

Start from `BTree.empty(order)` or build from a map. Construction rejects
source keys that compare equal. Updating such a key keeps the original key
and replaces its value. `getEntry` distinguishes a stored nil from a missing
key. `seek` returns the insertion position for a missing key, including
`count()` beyond the last key. Slices use an exclusive end.

Use `BTree.fromSorted(entries, order)` with an `Iterable` or an `Iterator`.
For example, `BTree.fromSorted(tree.listIterator(start), order)` packs the
remaining entries from position `start`. Both overloads use one linear
pass and a buffer proportional to the height of the tree. Each
entry must follow the previous one strictly under the supplied comparator.
`BTree.create(map, order)` sorts before packing. For a stream of callbacks
use a single-use builder. For example, a difference from empty supplies
every entry of the later tree in its original key order.

```java
var packed = new BTree.Builder<CVMLong,AString>(order);
var empty = BTree.<CVMLong,AString>empty(order);
empty.visitDifferences(edited, (oldEntry, newEntry) -> packed.add(newEntry));
var copy = packed.build();
```

For an ordinary copy, reuse the immutable tree. Repacking can change its
shape while preserving all entries. Join adjacent runs with `left.concat(right)`
when both use the same comparator and the last left key strictly precedes
the first right key. The join reuses subtrees away from the boundary.

For a table scan, use a Java enhanced `for` loop over the tree or call
`tree.forEach(start, end, visitor)` for a half-open range of positions.
For a resumable scan, capture a tree once and keep its read-only
`ListIterator<MapEntry<K,V>>`. The cursor starts just before the given
position. Use `tree.listIterator(tree.count())` to start at the end.

Use `before.visitDifferences(after, (oldEntry, newEntry) -> ...)` to visit
each changed key once in comparator order. A missing entry is Java null.
A present entry can hold nil. Changing the stored key within a comparator
equivalence class counts as one change. Pass a third tree as the middle
argument to select keys by membership. All trees must use the same order.
B-trees skip shared branches even when splits have shifted their positions.

```java
var scan = edited.listIterator(edited.seek(CVMLong.create(3)));
if (scan.hasNext()) {
    var key = scan.next().getKey(); // 3, without requiring the value
    var same = scan.previous();     // back over the same entry
}
```

A B-tree scan of `m` consecutive entries in either direction takes
`O(log n + m)` time and keeps a single path in memory. Positions are
`long`. Java's `nextIndex()` and `previousIndex()` return `int` and
reject positions outside that range, as they do for Convex vectors.

When several edits belong to one transaction, apply them in memory and
persist the final root once at commit. Etch can then skip intermediate
versions of nodes that changed several times. Nearby keys often share more
of the same path, so the savings depend on the workload. Choose batch sizes
to meet your application's durability and latency requirements.

`BTree` is a Java view over an ordinary [CAD3 vector](https://docs.convex.world/docs/cad/encoding).
Use `getData()` wherever an `ACell` is required, including as the value in
an outer index. Compare roots with `Cells.equals(a.getData(), b.getData())`
for CAD3 equality. Keep each comparator with the application or schema and
reopen each level with `BTree.wrap` after decoding.

For tests or incoming roots, call `AOrderedTree.validate()` after wrapping.
It walks the tree in key order and throws the checked `InvalidDataException` for
invalid structure or ordering. Wrapping, lookups and edits skip this scan.
Validation leaves stored values unread. Use `root.validate()` to check the
underlying cells and enforce application key and value types separately.

An individual leaf is a sorted vector of up to 16 `[key value]` pairs.
You can wrap such a vector directly, including the empty vector.
Inserting a seventeenth key promotes the leaf to a tree with two children.
The experimental layout has changed. Rebuild any snapshots that used
parallel key and value vectors before opening them with this implementation.
Trees with identical entries can have different root hashes depending on
edit history.

For atomic writes over shared storage, bind a [`BTreeComponent`](docs/LATTICE_APPLICATIONS.md#index-components)
to a cursor holding the root. Use `tree()` to capture one immutable version
for a series of reads.

#### Composite keys

Use `VectorComparator.of` to order each position independently. It works
with Java's `List.sort` and other APIs that accept a `Comparator`. Calling
`order.comparePrefix(vector, prefix)` returns zero for a matching prefix,
even when the vector has more elements.

`OrderedTrees` uses that comparison to search an ordered tree. For example,
an index on `[name row-id]` can hold several rows per name. The row ID makes
each complete key unique and the value can be nil.

```java
var names = Comparator.comparing(AString::toString, String.CASE_INSENSITIVE_ORDER);
var ids = Comparator.comparingLong(CVMLong::longValue).reversed();
var order = VectorComparator.of(names, ids);
var byName = new BTreeComponent<AVector<ACell>,ACell>(new Root<>(), order);
byName.put(Vectors.of("Ada", 12), null);
byName.put(Vectors.of("ADA", 37), null);
var tree = byName.tree();
var prefix = Vectors.of("ada");
long position = OrderedTrees.seekPrefix(tree, prefix); // 0
long matches = OrderedTrees.seekAfterPrefix(tree, prefix) - position; // 2
var first = OrderedTrees.firstEntryWithPrefix(tree, prefix); // [["ADA" 37] nil]
OrderedTrees.forEachPrefix(tree, prefix,
    (key, value) -> System.out.println(key.get(1))); // 37, then 12
```

Use `seekPrefix` for the zero-based insertion position, which can equal
`tree.count()`. For a vector prefix, `tree.seek(prefix)` gives the same
position. Use `firstEntryWithPrefix` for the first matching key and value,
or `null` on a miss. Both take logarithmic time in a BTree and skip the
search for the end of the range. Positions refer to the captured snapshot.
To count matches, subtract the starting position from `seekAfterPrefix`.
The two searches take logarithmic time without enumerating the entries.

An exact lookup treats the whole vector as one key. A shorter key sorts
before its extensions. A prefix visit includes the shorter key if present,
then its extensions in order. An empty prefix visits everything. Supply a
comparator for each position, including its nil policy, and enforce any
fixed key length in the application. Pass an immutable `BTree` directly or
capture one with `tree()`. Two boundary searches and a traversal visit
`m` matches among `n` entries in `O(log n + m)` for fixed-width keys.

### Key semantics and data functions

Each structure keeps its own key semantics, including [Index key aliases](https://docs.convex.world/docs/cad/encoding).
A missing key yields no matches. A stored nil yields one Java `null`.
For sets, membership yields one `true` and absence yields no matches.

The Java view of a raw [CAD3 dense record](https://docs.convex.world/docs/cad/encoding)
uses zero-based `CVMLong` field positions as keys, including positions holding
nil. `getKeys()` and `forEach` follow field order. The CVM still requires
a [recognised record schema](https://docs.convex.world/docs/cad/cvmtypes)
to interpret the record as a CVM value.

The data functions returned by `RT.castFunction` for maps, sequences, sets
and keywords also implement `ISingleIndex`. A keyword fixes the field and
takes the collection as its key. For example, the index for `:name` matches
`"Ada"` on `{:name "Ada"}`. These lookups need no CVM context. A missing
or invalid key yields no matches. Invoking the function in the CVM retains
its usual defaults and errors, as in [CAD005](https://docs.convex.world/docs/cad/cvmex).

Calling a set in Convex Lisp follows `get`. The result is `true` for a
member. For a missing member, `(#{1} 2)` returns `false` and
`(#{1} 2 :missing)` returns `:missing`. The optional second argument is
a fallback value. The set index still takes one key.

### Visiting map differences

`AMap.visitDifferences` compares two hash maps or two indexes. Supply a third
map of the same kind to restrict the visit to its keys. The selection's values
are ignored, so the same selection can be reused across many snapshots.

```java
var before = Maps.of("a", 1L, "b", 2L);
var after = Maps.of("a", 3L, "c", 4L);
var selected = Maps.of("a", true, "b", true);

before.visitDifferences(after, selected, (oldEntry, newEntry) -> {
    // Reports the update to "a" and removal of "b" in unspecified order.
    System.out.println(oldEntry + " -> " + newEntry);
});
```

Omit `selected` to include the addition of `"c"`. A null entry means the key
is absent. An entry holding nil is present. Each changed slot is reported once,
including a change of stored Index key to an [alias](https://docs.convex.world/docs/cad/encoding)
with the same value. Nested values are compared as a whole. The visitor runs
synchronously and exceptions propagate without retry.

## Documentation

- [Javadoc API Reference](https://javadoc.io/doc/world.convex/convex-core)
- [JWT](docs/JWT.md) — signing under the caller's header, verification, and strict time bounds
- Design documents under [`docs/`](docs/), each an implementation companion to a
  CAD:
  - [Encoder design](docs/ENCODER_DESIGN.md) — encoding lengths, embedding, encoder hierarchy, multi-cell messages
  - [Equality](docs/EQUALITY.md) — where comparisons check identity, hashes, embedding and content
  - [Consensus](docs/CONSENSUS.md) — determinism boundary, time handling, attack surfaces
  - [Network upgrades](docs/UPGRADE.md) — protocol versions, migrations, test state policy
  - [CNS implementation notes](docs/CNS.md) — registry layout and the planned v1 registry migration
  - [Etch v3](docs/ETCHv3.md) — header, durability and encryption overlay
  - [Etch configuration](docs/ETCH_CONFIG.md) — file and cache options, defaults and configuration maps
  - [Etch garbage collection](docs/ETCH_GC.md) — online collection, backup snapshots, cutover and recovery
  - [Lattice regions](docs/LATTICE_REGIONS.md) — the root lattice catalogue
  - [Lattice cursors](docs/LATTICE_CURSOR_DESIGN.md) — fork/sync, navigation, write boundaries
  - [Lattice applications](docs/LATTICE_APPLICATIONS.md) — component patterns over cursors, including [working with child components](docs/LATTICE_APPLICATIONS.md#working-with-child-components)
  - [CellExplorer](docs/CELL_EXPLORER_DESIGN.md) — budget-bounded JSON5 rendering
  - [JSON Schema](docs/JSON_SCHEMA.md) — ACell-native schema validation
- [Java Examples](https://github.com/Convex-Dev/convex/tree/develop/convex-core/src/test/java/convex/core/examples) (see `RawCVM.java` for running CVM code directly)
- [Convex Lisp Examples](https://github.com/Convex-Dev/convex/tree/develop/convex-core/src/test/resources/examples)
- [Convex Documentation](https://docs.convex.world)

## Building from Source

```bash
git clone https://github.com/Convex-Dev/convex.git
cd convex
./mvnw -B -T1C install -pl convex-core -am
```

**Note:** ANTLR4 generates parser code during the build. If your IDE shows errors, add `target/generated-sources/antlr4` as a source directory.

## License

Copyright 2018-2026 The Convex Foundation and Contributors

Code in convex-core is provided under the [Convex Public License](../LICENSE.md).

Contributors are encouraged to sign the Convex Contributor's Agreement, which may make contributors eligible for awards of Convex Coins.
