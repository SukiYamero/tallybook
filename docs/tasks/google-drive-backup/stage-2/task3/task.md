# Stage 2 / Task 3 — Canonical form and content hash

Blocks: task4, task5, task8, task17. Blocked by: task1, task2.

## Goal

One deterministic digest of a dataset's synced content, equal on every device that holds the same
data, used to verify compaction and association before anything is deleted.

## Files

- `core/model/sync/CanonicalContent.kt` (pure, commonMain):
  ```kotlin
  object CanonicalContent {
    fun hash(sortedAggregates: Sequence<SyncAggregate>): String // SHA-256 hex; input must be sorted by AggregateKey
  }
  ```
  The caller supplies sorted input (SQL `ORDER BY` per table in table order, or a sorted map); the
  function checks the order while streaming and fails on a violation instead of sorting (so 50k
  aggregates never need a second copy). Children by key, fields in declaration order, one fixed JSON
  encoding (no pretty printing, explicit nulls), streamed into `sha256Digest()`. Exclusions
  ([README](../../README.md#rows-aggregates-and-canonical-form)): an aggregate whose root is stamped
  `ChangeStamp.SEED` contributes nothing; a categoría with `origen = 'sistema'` contributes every
  field but `nombre`.
- Tests (commonTest): any field change changes the hash (one case per table); SEED aggregates do not
  affect it; system categoría names in two languages hash equal, custom categoría names do not; an
  out-of-order input fails; a fixed golden fixture hash, so an accidental encoding change fails
  (changing the encoding is a `formatVersion` change).

## Checks

detekt, ktfmtCheck, targeted tests, `:shared:compileKotlinIosArm64`.
