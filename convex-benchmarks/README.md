# Convex Benchmarks

[![Maven Central](https://img.shields.io/maven-central/v/world.convex/convex-benchmarks.svg?label=Maven%20Central)](https://search.maven.org/search?q=world.convex)

Performance benchmarking suite for [Convex](https://convex.world) using the JMH (Java Microbenchmark Harness) framework.

## Available Benchmarks

| Benchmark | Description |
|-----------|-------------|
| `CVMBenchmark` | Convex Virtual Machine execution performance |
| `CVMQueryBenchmark` | CVM query evaluation throughput and thread scaling (standalone probe, not JMH) |
| `EvalBenchmark` | CVM evaluation of compiled forms |
| `OpBenchmark` | Execution of low-level CVM ops |
| `BigBlockBenchmark` | Applying a large block of signed transactions to state |
| `MapBenchmark` | Immutable map update operations |
| `HashMapMergeBenchmark` | Structural hash-map merge and per-entry insertion |
| `LatticeTransactionBenchmark` | Root CAS, path updates and representation preference |
| `LatticeCommitBenchmark` | Component transactions, fork sync and multi-path commits |
| `IndexSeekBenchmark` | Lower-bound search for exact keys, absent keys and prefixes |
| `IndexSliceBenchmark` | Structural slices and seek-based cuts against per-entry deletion |
| `IndexConcatBenchmark` | Ordered concatenation and split/rejoin against ordinary map merge |
| `IndexMergeBenchmark` | Structural ordinary merge against the original entry-insertion loop |
| `BlobBuilderBenchmark` | Immutable chunk sharing versus the original copying append path |
| `MapKeysBenchmark` | Ordered key traversal versus repeated indexed entry lookup |
| `MemorySizeBenchmark` | Memory accounting for cached cells and newly changed state paths |
| `ListDataBenchmark` | Immutable list append operations |
| `EncodingBenchmark` | Data encoding and decoding |
| `ReaderBenchmark` | Convex Lisp reader parsing performance |
| `EtchBenchmark` | Etch database read/write throughput |
| `EtchCacheBenchmark` | L1 lookup and decode-hit latency for direct and soft refs |
| `EtchConcurrentBenchmark` | Fixed-work concurrent Etch throughput and reopen verification |
| `HashBenchmark` | Cryptographic hashing operations |
| `SignatureBenchmark` | Ed25519 signature generation and verification |
| `LatencyBenchmark` | Round-trip transaction latency on a small local peer network |
| `LocalPeerBenchmark` | Transactions and queries through a local in-process peer |
| `ClientCallbackBenchmark` | Query round trips for local and remote clients: waiting callers, and callbacks that send a second query |
| `ParallelBenchmark` | Serial and parallel traversal of CVM sequences |
| `ThreadCoordinationBenchmark` | Inter-thread queue handoff overhead |

## Running Benchmarks

### Build

```bash
cd convex
./mvnw -B -T1C install -pl convex-benchmarks -am
```

### Execute

Run a specific benchmark:

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  convex.benchmarks.EtchBenchmark
```

Profile memory-accounting allocations as well as elapsed time:

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  org.openjdk.jmh.Main MemorySizeBenchmark -prof gc
```

The sizing-only cases reuse cells and reset their memory-size caches; the update
cases include constructing the changed values. Compare allocation per operation
to distinguish traversal overhead from those necessary value allocations.

Measure index lower-bound searches and allocation:

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  org.openjdk.jmh.Main IndexSeekBenchmark -prof gc
```

The benchmark compares direct radix descent with binary search using `entryAt`.
Parameters cover 1,024 and 65,536 entries, random and timestamp-plus-salt keys,
and exact, absent and prefix queries. Queries are preallocated and cycle through
a deterministic set. Nodes and prefix caches are warm; this measures resident
search cost, not cold store loading. Use multiple forks and compare confidence
intervals when evaluating changes to the traversal.

A local JDK 25.0.1 run on 2026-10-24 used two forks, three 300 ms warmup
iterations and four 300 ms measurement iterations. At 65,536 entries it measured:

| Keys / query | Radix seek (ns/op) | Binary search (ns/op) |
|---|---:|---:|
| Random / present | 99 | 1,717 |
| Random / absent | 113 | 1,695 |
| Random / prefix | 108 | 1,684 |
| Timestamp / present | 125 | 1,251 |
| Timestamp / absent | 128 | 1,320 |
| Timestamp / prefix | 57 | 1,269 |

Seek allocation was below 0.003 bytes/op (measurement noise), with no collections
reported. An isolated variant always summing preceding children measured
116–161 ns/op for the four full-key cases, versus 99–128 ns/op for counting
from the cheaper side. Small-index differences were often within the confidence
intervals. These are indicative resident-data measurements, not latency promises;
rerun on the target workload and hardware.

Measure structural slices, including the old deletion loop as a baseline:

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  org.openjdk.jmh.Main IndexSliceBenchmark -prof gc
```

Parameters cover 1,024 and 65,536 resident random keys, retaining either half,
ten middle entries, or all but the first and last entries. `seekAndSlice` includes
locating both key bounds. The source index is immutable and reused across calls.

For the initial iterative slice implementation, a local JDK 25.0.1 run on
2026-10-24 used two forks, three 300 ms warmup
iterations, four 300 ms measurement iterations, and `-Xms256m -Xmx512m`.
At 65,536 entries:

| Retained range | Structural slice (ns/op) | Deletion loop (ns/op) | Structural allocation (bytes/op) |
|---|---:|---:|---:|
| First half | 128 | 5,044,014 | 816 |
| Last half | 168 | 6,171,760 | 744 |
| Ten middle entries | 108 | 10,409,255 | 576 |
| All except first and last | 280 | 346 | 1,504 |

The ten-entry cut including both seeks measured 203 ns/op. Its deletion baseline
allocated 31.9 MB/op. Removing only two entries still favours the old loop on
allocation (1,248 bytes/op), though structural slicing was faster in this run.
These are indicative resident-data measurements; short runs have noise, and
lazy store loads have separate costs. Empty and complete slices return existing
objects without traversal or allocation.

Measure ordered concatenation and split/rejoin:

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  org.openjdk.jmh.Main IndexConcatBenchmark -prof gc
```

The benchmark joins independently sliced, ordered ranges of resident random keys.
Parameters cover 1,024 and 65,536 total entries, split equally or with a single
entry on either side. `merge` is the ordinary per-entry map merge baseline;
`splitAndRejoin` includes both slices and the concatenation. Boundary validation
is included in every concatenation measurement.

For the initial iterative concat implementation, a local JDK 25.0.1 run on
2026-10-24 used two forks, three 300 ms warmup
iterations, four 300 ms measurement iterations, and `-Xms256m -Xmx512m`.
At 65,536 total entries:

| Split | Validated concat (ns/op) | Map merge (ns/op) | Concat allocation (bytes/op) |
|---|---:|---:|---:|
| Equal halves | 573 | 7,636,518 | 1,016 |
| Single entry on right | 461 | 172 | 848 |
| Single entry on left | 441 | 17,816,496 | 856 |

Splitting into halves and rejoining measured 904 ns/op and 2,576 bytes/op.
The balanced map merge allocated 20.9 MB/op. Single-entry append remains cheaper
through ordinary insertion: map merge does not check that the new key follows
the existing range. These fixed, resident ranges measure traversal and allocation;
they do not include store loading, and short-run timings are indicative.

Slice and concat now use recursive boundary traversal, retaining the iterative
implementations as fallbacks after stack overflow. Ordinary calls allocate no
traversal frames; new Index nodes and child arrays are still required. Slice
also avoids revisiting retained interior child roots after selecting its range.

A before/after comparison on 2026-10-24 used the same JDK, heap settings and
resident inputs at both 1,024 and 65,536 entries. Slice and split/rejoin used two
forks, four 500 ms warmup iterations and five 500 ms measurement iterations.
Standalone concat used two forks, three 300 ms warmup iterations and four
300 ms measurement iterations. All runs used `-prof gc`. At 65,536 entries:

| Operation | Iterative (ns/op) | Recursive (ns/op) | Iterative (bytes/op) | Recursive (bytes/op) |
|---|---:|---:|---:|---:|
| Slice first half | 123 | 78 | 816 | 536 |
| Slice last half | 136 | 94 | 744 | 464 |
| Slice ten middle entries | 105 | 96 | 576 | 240 |
| Slice all except first and last | 269 | 164 | 1,504 | 1,112 |
| Concat equal halves | 612 | 594 | 1,016 | 736 |
| Split into halves and rejoin | 876 | 789 | 2,576 | 1,736 |

Allocation fell in every measured case. Standalone concat's timing difference
was within the measurement uncertainty; the larger slice improvements were
clearer. Maximum-depth small-stack tests separately verify recovery through
the fallback. These resident benchmarks measure the normal path: overflowing
the stack incurs a retry, so the same timing gains are not claimed for it.

Measure Etch L1 hits and allocation with both unpersisted direct refs and stored
soft refs:

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  org.openjdk.jmh.Main EtchCacheBenchmark -prof gc
```

These cases hold the value in memory and exercise `checkCache` and `decode`,
including their hit counters. They measure L1 hit overhead, not disk access or
contention between threads.

### Lattice cursors and transactions

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  org.openjdk.jmh.Main 'Lattice(Transaction|Commit)Benchmark' -prof gc
```

`LatticeTransactionBenchmark` measures individual cursor operations and prepared
edits. `LatticeCommitBenchmark` measures uncontended commits in memory. Compare
`component` with `exclusive` for a scalar edit, or `singleEdit` with `forkSync`
for a map edit. `blankCommit` measures a transaction without changes.

For two edits on a 35-entry map, compare `twoWrites` (whole map), `reuseView`
(preselected paths), `buildView` (select on every call) and `independent`
(two independent callbacks). `readView` isolates one projection. Read
`gc.alloc.rate.norm` for bytes per operation alongside time per operation.
These cases exclude signing, persistence and competing writers.

### Ordinary hash-map merge

Compare structural right-biased merge with the previous per-entry insertion loop:

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  org.openjdk.jmh.Main HashMapMergeBenchmark -prof gc
```

Both methods return the result to JMH and use the same immutable resident inputs.
Setup checks their results agree, outside the timed section. Parameters cover
8, 1,024 and 65,536 entries, with identical operands, a shared version with one
value changed to `nil`, independently built half-overlapping or disjoint maps,
a single incoming entry, and a single-entry receiver with a large incoming map.
These measure warm merge traversal and allocation, excluding construction and
store I/O. The insertion baseline retains the old algorithm in the benchmark,
so it remains available after the production implementation changes.

`MapLeaf` merges sorted entries; `MapTree` merges branches, retaining unchanged
subtrees and joining disjoint prefixes. Small incoming maps still use individual
insertions. Ordinary merge preserves explicit `nil` entries and right-hand
precedence; the callback-based `mergeWith` and `mergeDifferences` contracts are
unchanged.

A local JDK 27.0.1.0.3 run on 2026-11-19 used two forks, one worker,
`-Xms256m -Xmx512m` and `-prof gc`. The full matrix used three 300 ms warmups
and four 300 ms measurements. Single-entry cases used four 500 ms warmups
and five 500 ms measurements; a focused repeat of the large overlapping and
disjoint cases used four 500 ms warmups and five one-second measurements.

Timings varied substantially between some forks. These are **medians of the
per-iteration average times**, using the focused repeats where available, not
JMH's arithmetic means or guaranteed speedups. At 65,536 entries:

| Incoming map | Insertion loop | Structural merge |
|---|---:|---:|
| Shared version, one value changed | 12.94 ms | 0.53 microseconds |
| Independently built, half-overlapping keys | 27.87 ms | 8.56 ms |
| Independently built, disjoint keys | 21.73 ms | 10.67 ms |
| Single changed entry | 144 ns | 144 ns |

Allocation was more consistent: the large overlapping case fell from 44.49 MB
to 6.66 MB per merge, and the disjoint case from 45.24 MB to 8.78 MB. Not every
case saves allocation: an eight-entry shared version with one changed value
uses 168 bytes instead of 88, because the leaf merge builds a temporary entry
array. Single-entry merge allocation was unchanged at every measured size.
Identical operands return immediately, without traversing their entries.

Five alternating baseline/updated aggregate pairs also exercised block execution,
Etch writes, lattice path updates and local peer transactions, including a final
pair after refining the small-operand dispatch. They showed no consistent overall
slowdown; these short runs do not establish an application-wide speedup. Rerun on
the deployment JVM and workload, particularly for cold store-backed maps.

### Ordinary Index merge

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  org.openjdk.jmh.Main IndexMergeBenchmark -prof gc
```

This retains the original insertion loop as a baseline and checks equivalence
in setup. Immutable resident indexes use hash-distributed keys, with the same
size and overlap parameters as `HashMapMergeBenchmark`. Construction and store
I/O are excluded. Ordinary merge now reuses the callback merge's radix traversal
with whole-entry overwrite semantics: explicit `nil` survives, and an incoming
byte-equivalent key replaces the stored key, including its original type.
Callback merge semantics remain unchanged. Single incoming entries still use
direct insertion; the existing explicit-stack fallback handles deep indexes.

A local JDK 27.0.1.0.3 run on 2026-11-19 used two forks, three 300 ms
warmups, four 300 ms measurements, one worker, `-Xms256m -Xmx512m` and
`-prof gc`. Medians of per-iteration average times at 65,536 entries were:

| Incoming index | Insertion loop | Structural merge |
|---|---:|---:|
| Shared version, one value changed | 23.90 ms | 0.58 microseconds |
| Independent half-overlapping keys | 17.26 ms | 9.46 ms |
| Independent disjoint keys | 14.38 ms | 6.72 ms |
| Single changed entry | 132 ns | 106 ns |

Allocation for overlapping merges fell from 49.57 MB to 10.91 MB per operation;
disjoint merges fell from 50.26 MB to 5.49 MB. Single-entry allocation was
unchanged. The eight-entry shared case was faster (239 ns to 76 ns), but used
336 rather than 176 bytes because structural rebuilding allocates child arrays.
These are resident-data microbenchmarks, not application-wide speedup claims.

### BlobBuilder chunk reuse

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  org.openjdk.jmh.Main BlobBuilderBenchmark -prof gc
```

Both methods build and return a blob from the same immutable input. The baseline
retains the original copying append implementation and its private buffer helpers;
setup verifies equal results. Parameters cover small blobs, chunk and tree
boundaries, flat and canonical tree inputs, and empty, unaligned or chunk-aligned
builders. Full immutable chunks are shared; partial tails and mutable byte-array
or buffer inputs still use the builder's writable storage. The full-chunk path
also avoids loading children when accepting an entire store-backed blob tree.

A local JDK 27.0.1.0.3 run on 2026-11-19 used two forks, three 400 ms
warmups, five 400 ms measurements, one worker, `-Xms256m -Xmx512m` and
`-prof gc`. For a resident 1 MiB tree, medians of per-iteration average times were:

| Existing builder bytes | Copying | Sharing | Allocated bytes/op, copying → sharing |
|---|---:|---:|---:|
| 0 | 90.57 microseconds | 4.49 ns | 1,120,226 → 24 |
| 1 (unaligned) | 163.42 microseconds | 101.04 microseconds | 2,216,019 → 1,155,218 |
| 4,096 (chunk-aligned) | 87.68 microseconds | 17.32 microseconds | 1,124,521 → 71,548 |

The empty builder returns the existing immutable tree, so its result does not
require visiting every byte. The unaligned case still copies boundary data.
For 64-byte inputs, empty and one-byte-prefix builders measured 14.74 → 13.34 ns
and 18.54 → 18.04 ns, with unchanged allocation. The 4,096-byte-prefix small-input
case measured 306 → 359 ns with overlapping JMH confidence intervals and unchanged
allocation; no improvement is claimed for that case. Timings varied across runs
with other local workloads, so these are indicative microbenchmarks. Flat inputs
are also supported; repeated runs may reuse their cached canonical representation.

### Map key traversal

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  org.openjdk.jmh.Main MapKeysBenchmark -prof gc
```

The benchmark compares `getKeys()` with the original `entryAt(i)` loop, returning
the same ordered vector. Setup checks equivalence. It covers empty, eight-entry,
1,024-entry and 65,536-entry resident hash maps and indexes. Hash-map leaves copy
directly and tree nodes visit each child once; Index uses its existing ordered
walk and stack-overflow recovery. Neither path loads map values just to read keys.

A local JDK 27.0.1.0.3 run on 2026-11-19 used two forks, three 300 ms
warmups, four 300 ms measurements, one worker, `-Xms256m -Xmx512m` and
`-prof gc`. Medians of per-iteration average times were:

| Map / entries | Indexed lookup | Traversal |
|---|---:|---:|
| Hash map / 1,024 | 19.14 microseconds | 2.13 microseconds |
| Index / 1,024 | 19.72 microseconds | 5.70 microseconds |
| Hash map / 65,536 | 3.83 ms | 0.87 ms |
| Index / 65,536 | 3.27 ms | 0.99 ms |

Eight-entry hash maps measured 10.21 → 9.74 ns with unchanged allocation;
eight-entry indexes measured 34.89 → 28.43 ns but used 136 rather than 88 bytes.
Index's traversal state adds 48 bytes per non-empty call in these runs, allowing
the walk to resume safely after stack overflow. Output-vector allocation is
unchanged. These measurements exclude construction and cold-store I/O and do not
establish an application-wide speedup.

### With Profiling (Java Flight Recorder)

Generate profiling data for analysis:

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  -XX:+FlightRecorder \
  -XX:StartFlightRecording=duration=200s,filename=flight.jfr \
  convex.benchmarks.CVMBenchmark
```

Open `flight.jfr` in JDK Mission Control for detailed analysis.

### Comparing a change to core internals

Judge a `convex-core` internals change (equality, `Ref`, hashing) on the aggregate
benchmarks, not on microbenchmarks alone: `BigBlockBenchmark`, `EtchBenchmark`,
`LatticeTransactionBenchmark` and `LocalPeerBenchmark`. The lattice path updates are
the sensitive case for equality and hashing, since each nested cursor level compares
old and new values; a regression there can rate neutral in ref-level benchmarks and
the test suite.

1. Compile the old core in a separate worktree, never by checking old files out in
   your working tree:

   ```bash
   git worktree add <scratch>/convex-before <commit>
   (cd <scratch>/convex-before && ./mvnw -B -o -q compile -pl convex-core -am)
   ```

2. Run the current `convex-benchmarks/target/classes` twice, once with each
   `convex-core/target/classes` (old and new) on the classpath and everything else
   unchanged, alternating before and after rounds in separate JVMs, for example with
   JMH options `-f 0 -wi 3 -i 8 -w 1 -r 1 -bm avgt -tu us`.
3. Add `-prof gc` to read allocation per operation (`gc.alloc.rate.norm`, B/op); it
   works in-process with `-f 0`, and saving one object per cell shows there when
   time cannot.

`BigBlockBenchmark` draws its transactions from an unseeded `Random`, so its
allocation varies by tens of kB/op between JVMs: compare medians over four or more
alternating pairs, and read small allocation savings from the lattice and Etch
benchmarks. When a result moves, bisect per commit with further worktrees.

## Example Results

```
Benchmark                      Mode  Cnt        Score        Error  Units
EtchBenchmark.readDataRandom  thrpt    5  4848620.857 ± 110622.054  ops/s
EtchBenchmark.writeData       thrpt    5   728486.145 ± 168739.491  ops/s
```

This indicates ~4.8 million reads/sec and ~728k writes/sec for the Etch database layer. Results vary based on hardware (RAM, disk speed, CPU).

## Concurrent Etch workload

`EtchConcurrentBenchmark` is an end-to-end fixed-work utility rather than a
JMH microbenchmark. It preloads deterministic values, runs multiple readers and
writers together, flushes and closes the store, then reopens it and verifies a
sample of both preloaded and concurrently written values. Reader work mixes
random absent hashes, cache-path hits, direct store reads and reads of freshly
published writes.

The defaults perform 150 million reads and one million writes, with 50 syncs
distributed evenly through one reader's progress so they span the concurrent
phase without a contended global counter. They are intended to take roughly 20
seconds on a development machine. Work counts are fixed, so different store
configurations receive exactly the same workload:

```bash
java -cp convex-benchmarks/target/convex-benchmarks-jar-with-dependencies.jar \
  convex.benchmarks.EtchConcurrentBenchmark \
  --config v1-mapped \
  --config v2-mapped \
  --config v3-auto \
  --config v3-aes-auto \
  --config v3-chacha-auto
```

Use `--help` for workload sizes, thread counts, read-mix controls, deterministic
seed selection and file-retention options. `v2-auto` selects the runtime's
default mapper; append `-no-chains` to a configuration name to disable short
collision chains. V3 supports `v3-auto` (plaintext), `v3-aes-auto` and
`v3-chacha-auto` (encrypted data with a plaintext index), plus
`v3-aes-index-auto` and `v3-chacha-index-auto` (encrypted data and index).
The utility uses a fixed public benchmark secret for reproducibility; retained
benchmark files are therefore not confidential.

## Documentation

- [Convex Documentation](https://docs.convex.world)
- [JMH Documentation](https://openjdk.org/projects/code-tools/jmh/)
- [JDK Mission Control](https://www.oracle.com/java/technologies/jdk-mission-control.html)

## License

Copyright 2020-2025 The Convex Foundation and Contributors

Code in convex-benchmarks is provided under the [Convex Public License](../LICENSE.md).
