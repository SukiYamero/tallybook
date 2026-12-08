# Stage 2 / Task 4 — Pure merge

Blocks: task17, stage 3. Blocked by: task1, task3.

## Goal

The single merge rule of the product as a pure function, proven to be commutative, associative and
idempotent, so files can be applied and folded in any order and grouping.

## Files

- `core/model/sync/SyncMerge.kt` (pure, commonMain):
  ```kotlin
  object SyncMerge {
    fun winner(local: SyncAggregate?, incoming: SyncAggregate): SyncAggregate
    fun merge(local: Map<AggregateKey, SyncAggregate>, incoming: Sequence<SyncAggregate>): MergeResult
  }
  data class MergeResult(val aggregates: Map<AggregateKey, SyncAggregate>, val changed: Set<AggregateKey>)
  ```
  Rules ([README — Merge](../../README.md#merge)): higher root stamp wins the whole aggregate (root
  and child set), tombstones included; equal stamps are the same write; an incoming `SEED` aggregate
  never replaces a local one (insert if absent); a system categoría keeps `local`'s `nombre` whatever
  wins. Domain repairs are stage 3; this function stays rule-free.
- Tests (commonTest, seeded generator in test code, no new dependency), every law compared through
  `CanonicalContent.hash` (SEED and system names make structural equality the wrong yardstick): for
  generated aggregate sets (several nodes, edits, tombstones, revivals, child-set changes, SEED rows)
  — commutative, associative, idempotent, and folding files split at random boundaries equals folding
  them whole; plus named fixtures for edit vs. delete each way, revive after delete, child set
  replaced by the winner, SEED insert-if-absent, system categoría name kept.

## Checks

detekt, ktfmtCheck, targeted tests, `:shared:compileKotlinIosArm64`.
