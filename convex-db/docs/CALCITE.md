# ConvexConvention — Calcite Adapter Architecture

## Overview

Convex-DB uses a custom Calcite convention (`CONVEX`) to keep CVM types (`ACell[]`) throughout the query execution pipeline, converting to Java types only at the JDBC boundary. This follows Calcite's standard adapter pattern used by the JDBC, MongoDB, and Cassandra adapters.

## Architecture

```
SQL "SELECT name FROM t WHERE id = 1"
         ↓
    Calcite Parser / Validator
         ↓
    Logical Plan (LogicalFilter, LogicalProject, etc.)
         ↓
    ConvexTable.toRel() → ConvexTableScan (CONVEX convention)
         ↓
    ConvexRules convert logical operators → ConvexFilter, ConvexSort, etc.
         ↓
    ConvexToEnumerableConverter (boundary to Enumerable convention)
         ↓
    ConvexResultConverter.execute() runs the ConvexRel tree, converting ACell[] → Object[]
         ↓
    Calcite Avatica JDBC ResultSet
```

`INSERT`, `UPDATE` and `DELETE` plan to `ConvexTableModify` in the Enumerable convention. Its generated code passes the input plan to the executing schema for evaluation within the [statement transaction](JDBC.md#transaction-support). Scans of the target database use the same draft as the write. A custom view and writer retain their application-owned scope. Dynamic values stay in CVM form inside write plans. Operators with no CONVEX implementation, such as `UNION`, `INTERSECT` and `EXCEPT`, run in the Enumerable convention on rows converted at the boundary.

### Key Design Points

- **TranslatableTable**: `ConvexTable.toRel()` returns `ConvexTableScan` directly — Calcite never creates `EnumerableTableScan`. This ensures all queries go through our pipeline.
- **No EnumerableTableScan**: We don't implement `ScannableTable` or `FilterableTable`. The ConvexConvention pipeline handles everything.
- **DataContext threading**: `ConvexRel.execute(DataContext)` passes context through the operator tree so `ConvexFilter` can resolve PreparedStatement `?` parameters at runtime.
- **Plan reuse**: PreparedStatements reuse the plan across executions — no re-planning overhead. The plan carries its `ConvexRel` tree, stashed with `implementor.stash()`, so there is no registry. A plan is valid only for the binding of each table it reads or writes, its schema and format version (CAD039): `ConvexTableScan` and `ConvexTableModify` capture it when planned, and `ConvexTable.boundTable()` checks it before any row is read or written. Once a table is dropped or changed, execution fails with `StalePlanException` and the statement must be prepared again.
- **Type-correct output**: `ConvexToEnumerableConverter` selects SCALAR format (single column) or ARRAY format (multi-column) matching Calcite's `JavaRowFormat` contract, calling `ConvexResultConverter.executeScalar()` or `execute()` respectively.

## Components

### Convention & Interface

| Class | Purpose |
|-------|---------|
| `ConvexConvention` | Singleton convention enum (`CONVEX`) |
| `ConvexRel` | Interface: `execute(DataContext) → ConvexEnumerable` |
| `ConvexEnumerable` | `Iterable<ACell[]>` — row iterator in CVM types |

### Physical Operators

| Operator | SQL | Notes |
|----------|-----|-------|
| `ConvexTableScan` | `FROM table` | Full scan in primary key order, in one `forEach` pass over the rows |
| `ConvexFilter` | `WHERE ...` | PK pushdown for `WHERE pk = literal/param` → O(log n) `selectByKey()` |
| `ConvexProject` | `SELECT expr, ...` | Expression evaluation via `ConvexExpressionEvaluator` |
| `ConvexSort` | `ORDER BY ... LIMIT N OFFSET M` | Type-specific comparators from `SqlTypeName` at plan time |
| `ConvexAggregate` | `GROUP BY ... COUNT/SUM/AVG/MIN/MAX` | CVM-native arithmetic via `RT.plus()`, `RT.min()`, etc.; `FILTER (WHERE ...)` on each aggregate, which is also how Calcite plans `MAX(CASE WHEN ... END)`; the one value of a scalar subquery, SQLSTATE 21000 for more; the constant that marks a match for `NOT IN` |
| `ConvexIndexJoin` | `JOIN ... ON a = b` | Probes a primary or secondary index for each driving row and checks the full join condition. See [indexed joins](LATTICE-DB-ARCHITECTURE.md#indexed-joins). |
| `ConvexHashJoin` | `JOIN ... ON a = b` | Builds a query-local hash table on one input and probes it with the other. Look for `build` in the plan. |
| `ConvexOrderedMergeJoin` | `JOIN ... ON a = b` | Reads both indexes in compatible order without sorting. Look for `leftAccess` and `rightAccess`. |
| `ConvexMergeJoin` | `JOIN ... ON a = b` | Sorts both inputs by the SQL type of each key column before merging. |
| `ConvexJoin` | `JOIN ... ON` | Nested-loop join for any condition (INNER, LEFT, RIGHT, FULL OUTER, SEMI, ANTI); SEMI and ANTI are what Calcite plans for `IN` and `EXISTS` subqueries and for a join whose right side only filters |

### Boundary

| Class | Purpose |
|-------|---------|
| `ConvexToEnumerableConverter` | Stashes the `ConvexRel` tree in the plan and generates a call to `ConvexResultConverter` |
| `ConvexResultConverter` | Runs the `ConvexRel` tree, converting each value to the Java value for its result column's type |

### Stopping a Statement

Operators call `Cancellation.check(context)` for each row they read and each pair of rows they compare, so that a [cancelled or timed-out statement](JDBC.md#stopping-a-statement) ends promptly. A new operator with a loop of its own must do the same.

### Data Modification

| Class | Purpose |
|-------|---------|
| `ConvexLogicalTableModify` | Logical `INSERT`/`UPDATE`/`DELETE` on a `ConvexTable`, from `ConvexTable.toModificationRel()` |
| `ConvexTableModify` | Enumerable implementation; generated code resolves the table, checks its binding and writes through it |

### Rules

`ConvexPrepare.createPlanner` installs the rules on each Convex planner.
Other Calcite drivers in the same JVM retain their own rules. For tests that
need to remove a Convex rule, use a thread-local `Hook.CONVERTED` callback
to access the configured planner via `rel.getCluster().getPlanner()`.
`ConvexRules` provides the following query rules.

- `ConvexFilterRule` — LogicalFilter → ConvexFilter
- `ConvexSplitFilterRule` lets Calcite cost a native filter or index scan for
  independent `AND` terms directly over a table. For example, `id = 5 AND
  CHAR_LENGTH(label) = 3` can use the key lookup and leave the length test
  to Calcite. An `OR` stays together. The rule skips volatile expressions,
  windows, correlations and subqueries.
- `ConvexProjectRule` — LogicalProject → ConvexProject
- `ConvexSortRule` — LogicalSort → ConvexSort
- `ConvexAggregateRule` — LogicalAggregate → ConvexAggregate
- `ConvexJoinRule` — LogicalJoin → ConvexJoin
- `ConvexMergeJoinRule` offers a merge join for a LogicalJoin with an equality
- `HASH_JOIN` costs both hash build directions for equality joins
- Ordered merge rules match two scans with compatible [ordered traversals](LATTICE-DB-ARCHITECTURE.md#hash-and-ordered-merge-joins), including column projections
- `INDEX_JOINS` offers indexed nested loops when a table exposes a suitable lookup
- `ConvexToEnumerableConverterRule` — ConvexConvention → EnumerableConvention

No `ConvexTableScanRule` needed — `TranslatableTable.toRel()` creates `ConvexTableScan` directly.

`ConvexEnumerableJoinRule` replaces Calcite's `ENUMERABLE_JOIN_RULE`, which still serves joins whose inputs run in the Enumerable convention and is often cheapest for `EXISTS`. It hashes `DECIMAL` keys as doubles and then compares the exact values, because `BigDecimal.equals` tells 5 from 5.00.

`RowMembership` runs before Calcite's standard program. For a top-level filter such as
`WHERE NOT EXISTS (SELECT 1 FROM items i WHERE i.id = o.itemid)`, `AntiJoins`
can express the test as one anti-join. Calcite can then choose an index probe,
hash join or merge join for an equality condition. An uncorrelated composite
`NOT IN` filter can also use an anti-join. A candidate blocks the outer row
unless at least one column definitely differs. With nullable columns this
comparison can require a nested loop. Nullable scalar `NOT IN` keeps Calcite's
counts and equality join.

Where a query needs all three answers, such as a projected `(a, b) IN (SELECT x, y ...)`,
`RowMembership` uses a correlated subquery to distinguish false from unknown.
A plain `WHERE ... IN` needs only exact matches and keeps Calcite's join.
For a `LIMIT` or `OFFSET` inside a correlation, `SubqueryJoins` preserves the
per-row limit by running the subquery for each outer row. An outer query's own
limit does not trigger this fallback.

`SubqueryJoins` then turns correlated subqueries into joins, in place of Calcite's own step. Calcite 1.42 loses rows for some of them, such as two `EXISTS` tests on a nullable column. A query that Calcite cannot rewrite safely, such as one with a subquery that uses a row two levels out, runs its subqueries once for each outer row. Look for `EnumerableCorrelate` in the plan. `SemiJoinRules` limits Calcite's semi join rules to aggregates with a `GROUP BY`. Both classes say when to remove them.

For data modification, the Convex planner replaces Calcite's `ENUMERABLE_TABLE_MODIFICATION_RULE` with two rules.

- `ConvexTableModifyRule` — ConvexLogicalTableModify → ConvexTableModify
- `ConvexLogicalTableModifyRule` — a LogicalTableModify on a `ConvexTable`, as Calcite creates for `UPDATE` and `DELETE` → ConvexTableModify

### Expression Evaluator

`ConvexExpressionEvaluator` evaluates `RexNode` expressions against `ACell[]` rows:

- **Arithmetic**: +, -, *, /, MOD, negation
- **Comparison**: =, <>, <, <=, >, >=, BETWEEN, IN, IS [NOT] DISTINCT FROM
- **Logical**: AND, OR, NOT, IS NULL, IS NOT NULL
- **SEARCH**: Calcite's optimised range/equality operator (Sarg)
- **CASE WHEN**, **COALESCE**, and **CAST** where the value need not be rounded, shortened or padded
- **Math**: ABS, ROUND, SQRT, POWER, EXP, SIGN
- **String**: UPPER, LOWER, SUBSTRING, REPLACE, LIKE

`ConvexExpressionEvaluator.supports` holds the exact list. Calcite evaluates unsupported filter terms, projections and joins. Add a function there only when its results match Calcite's, `NULL` included. `ConvexAggregate` likewise leaves `ROLLUP`, `CUBE` and `GROUPING SETS` to Calcite.

### PK Index Pushdown

For a keyed provider with a single first-column primary key, `ConvexFilter`
recognises an equality against a literal or parameter, including inside
an `AND`. Calcite can cost a `ConvexIndexScan` for that probe alongside
the full scan. Execution rechecks the native conditions on the row from
`selectByKey()` before passing it to any remaining Calcite filter.

## File Structure

```
convex-db/src/main/java/convex/db/
├── calcite/
│   ├── ConvexTable.java                  # TranslatableTable + ModifiableTable, plan bindings
│   ├── ConvexSchema.java                 # Schema providing table map
│   ├── ConvexSchemaFactory.java          # Schema factory; resolves tables for DML code
│   ├── ConvexTableFactory.java           # Table factory for model config
│   ├── ConvexType.java                   # SQL ↔ CVM type mapping
│   ├── ConvexColumnType.java             # Column type with precision and scale
│   ├── ConvexTypeSystem.java             # Calcite type system for every connection
│   ├── ConvexDdlExecutor.java            # CREATE TABLE / DROP TABLE
│   ├── ConvexLogicalTableModify.java     # DML, logical
│   ├── ConvexTableModify.java            # DML, generated code
│   ├── ConvexLogicalTableModifyRule.java
│   ├── ConvexTableModifyRule.java
│   ├── StalePlanException.java           # Table changed since the plan was built
│   ├── convention/
│   │   ├── ConvexConvention.java         # Convention enum
│   │   ├── ConvexRel.java                # execute(DataContext) interface
│   │   └── ConvexEnumerable.java         # Iterable<ACell[]>
│   ├── rel/
│   │   ├── ConvexTableScan.java          # Full table scan
│   │   ├── ConvexFilter.java             # WHERE with PK pushdown
│   │   ├── ConvexProject.java            # SELECT expressions
│   │   ├── ConvexSort.java               # ORDER BY / LIMIT / OFFSET
│   │   ├── ConvexAggregate.java          # GROUP BY / aggregates
│   │   ├── ConvexIndexJoin.java          # JOIN on equality (index probes)
│   │   ├── ConvexHashJoin.java           # JOIN on equality (hash)
│   │   ├── ConvexOrderedMergeJoin.java   # JOIN over ordered snapshots
│   │   ├── EquiJoinCursor.java           # Match handling for hash and merge joins
│   │   ├── ConvexMergeJoin.java          # JOIN on equality (merge)
│   │   ├── ConvexJoin.java               # JOIN on any condition (nested loop)
│   │   ├── ConvexToEnumerableConverter.java  # Convention boundary
│   │   └── ConvexResultConverter.java    # Runs the tree, ACell → Java conversion
│   ├── rules/
│   │   ├── ConvexRules.java              # Query converter rules
│   │   ├── ConvexEnumerableJoinRule.java # Calcite's hash join, with DECIMAL keys by value
│   │   ├── ConvexToEnumerableConverterRule.java
│   │   ├── AntiJoins.java                # Direct NOT EXISTS and NOT IN filters
│   │   ├── RowMembership.java            # Multi-column IN over nullable columns
│   │   ├── SemiJoinRules.java            # Guard on Calcite's semi join rules
│   │   └── SubqueryJoins.java            # Correlated subqueries to joins
│   ├── eval/
│   │   └── ConvexExpressionEvaluator.java  # RexNode → ACell evaluation
│   └── pgcatalog/                        # pg_catalog tables for PostgreSQL clients
└── jdbc/
    └── ConvexDriver.java                 # JDBC driver
```

## Performance

At 10,000 rows:

| Operation | Lattice API | JDBC |
|-----------|------------|------|
| PK lookup | 0.4 us/op | 5 us/op |
| Update | 1.4 us/op | 23 us/op |
| Insert | 0.9 us/op | 8 us/op |

JDBC PK lookups are O(log n) index lookups, so their cost barely grows with table size.

Planned work is tracked in GitHub issues labelled `convex-db`.
