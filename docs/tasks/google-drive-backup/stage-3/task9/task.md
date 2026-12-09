# Stage 3 / Task 9 — The apply transaction, the outbox rules it changes, and `hasBase`

Blocks: task11, task13, task14. Blocked by: task1.

## Goal

One write transaction per batch of received files that observes the clock, merges the winning
aggregates, drops the outbox keys the merge made stale, optionally runs the repairs, and records the
files and base manifests as applied — all or nothing, with the screens seeing one change. Because the
merge now removes its own stale keys, `captureChanges` stops guessing from the node: every outbox key
that still has a row is published, which also fixes rows that arrive stamped by an old installation.

## Context

- [README — Merge](../../README.md#merge) ("Applying to the database") and
  [Outbox and publication](../../README.md#outbox-and-publication). `SyncLocalStore.mergeIn` already
  merges aggregates (chunked `SyncMerge.merge`, raw upserts; its triggers enqueue every written key).
- **Bug this task closes** (adversarial review, verified in code): `captureChanges` keeps only outbox keys
  whose stamp is from this installation's node. Guest rows restored by Auto Backup (`tallybook.db`
  comes back, the installation ID does not) carry an old node, so after a join, a convergence or the
  stage-2 `DatasetAssociation.mergeGuestInto` those rows were dropped from the outbox and never
  published; the guest was then erased (outbox empty, merge changes nothing) and every compaction paused
  `CouldNotVerify`. The stage-2 move is safe only because `captureBase` takes every non-`SEED` row.
- `SyncStateStore` is the only code that writes the sync tables; `sync_applied_file(file_id, kind)` and
  `sync_base_manifest(base_id, file_id)` exist (stage 2 writes them at acknowledgement).
- The repairs (task10) are passed in as a function so this task and task10 do not depend on each other.

## Behavior

- `SyncLocalStore.apply`:
  ```kotlin
  class ApplyBatch(
    val files: List<ReceivedFile>,        // decoded envelopes, bases first
    val covered: Map<String, SyncFileKind>, // ids a received base's manifest marks applied without a download
    val bound: Instant,                   // StampBound.limit(serverTime)
  )
  class ReceivedFile(val fileId: String, val kind: SyncFileKind, val envelope: SyncEnvelope)
  data class ApplyCommit(val written: Int, val repaired: Int)
  suspend fun apply(
    batch: ApplyBatch, clock: ChangeClock,
    repairs: ((TallybookDatabase, ChangeClock) -> Int)?,   // non-null only for the LAST batch of an apply step (task11)
  ): DataOutcome<ApplyCommit>
  ```
  One `inTransaction` that, in this order:
  1. `clock.observe(maxIncomingStamp, bound)`; a `false` (the fetcher already screened, so this is a
     bug or a race on `serverTime`) throws and rolls everything back; the caller reports
     `MERGE_INVARIANT`. The clock may stay advanced: it only moves forward.
  2. Merges every file's aggregates (chunks of `MERGE_CHUNK`, bases first, files by `fileId`),
     collecting the keys the merge **wrote** (`MergeResult.changed`).
  3. Deletes from the outbox the key of every aggregate written in step 2. Broader than the README's
     "row now carries another node's stamp": a written row now equals an aggregate Drive holds whichever
     node stamped it, which also covers this device's own earlier files read again after a rejoin with a
     new database (nothing to republish). A local unpublished edit that wins (stamp above the incoming
     one) is not written and keeps its key; one that loses is overwritten and its key dropped, so nothing
     stale is published.
  4. When `repairs != null`, `repairs(database, clock)` (task10); its own writes enqueue their keys
     through the triggers and are published by the next capture. Repairs run **once per apply step, in
     the transaction of its last batch** — never after an earlier batch, because a repair that sees half
     of the files can tombstone the wrong budget or revive a row a later file would have kept deleted.
     KDoc: a repair's rewrite carries a newer stamp, so it beats an older concurrent edit of the same row
     by design.
  5. Records the received files (`insertAppliedFile` with their kind) and, for every received base, its
     manifest (`insertBaseManifestEntry`), plus `batch.covered` as applied. New `SyncStateStore`
     transaction methods `recordApplied(files)` and `recordBaseManifest(baseId, manifest)` own these
     writes.
- `SyncLocalStore.runRepairs(clock, repairs): DataOutcome<Int>` — the same repairs in a transaction of
  their own, for the callers that merge outside `apply` (join, convergence and `mergeGuestInto`, tasks
  14 and 19), so a duplicate budget or a tombstoned cuenta that arrives with guest rows is repaired
  before the dataset opens.
- **`captureChanges` rule**: it keeps every outbox key whose row exists and is not `SEED` and drops only
  `SEED` writes and keys whose row vanished (the "node is ours" filter is removed). Why it is now safe:
  the keys a merge writes are removed by step 3 above, and every other key in the outbox is a local
  unpublished write — a repository write, a repair, or a row a local merge-in brought from the guest or a
  former dataset, whoever stamped it.
- **Rules for the stage-2 callers that assumed "outbox = own rows"** (each states what now holds):
  - `restampFutureStamps` / `futureStamps`: a row stamped above the limit is *unpublished* when its key is
    in the outbox and its stamp is not the staged one, whatever its node (a merged-in guest row with an
    old node ahead of Google's time is restamped like an own one), or when it carries this node and the
    dataset has no base (`!hasBase`: association emptied the outbox without publishing); every other row
    above the limit is *published or foreign* and counts toward `floor`. `hasVerifiedBase` becomes
    `hasBase` here: a joined device whose rows outside the outbox all came from Drive must not have its
    foreign rows mistaken for unpublished. **An own-node row above the limit, with a base, outside the outbox
    (or staged at that stamp) is published or may be: `restampFutureStamps` still fails with the
    non-retryable `FutureStampViolation` and rewrites nothing**, exactly as in stage 2; only outbox rows
    (any node) and, with no base, own-node rows are restamped.
  - `CyclePublisher.carriesStampAbove`: unchanged (it reads the captured keys' stamps).
  - `GuestEraser.backsUp` and `CompactionFold.compare` (`outboxSize == 0`) and `SyncSnapshot.dirty`
    (`outbox > 0`): unchanged; they are now correct because an old-node row stays in the outbox until
    its change file is acknowledged.
  - `mergeIn` KDoc: the keys it enqueues are published; callers that merge files use `apply`.
- `SyncState.hasBase = verifiedBaseFileId != null || lastKnownBases.isNotEmpty()` (property in
  `SyncState.kt`). `verifiedBaseFileId` keeps meaning "the base this device uploaded and verified": the
  cleanup authority. Tasks 13 and 14 switch the status, trigger and guest-erase checks to it.
- New `SyncStateStore` support for later tasks (no behavior change here): `clearQuarantine(ids)` (new
  query `deleteQuarantine`), `quarantineMany`.
- Batching is the caller's (task11): a batch is the files of one step up to 12 MiB of stored bytes, at
  least one file; a later batch merges on top of an earlier one, and each commit is consistent on its
  own because merge is commutative and idempotent.

Tests (androidHostTest, file-backed, real `HybridChangeClock`): a foreign row inserts, updates and
tombstones (tombstone beats an older edit, an edit beats an older tombstone); a base then a change apply
in order; a **local unpublished edit that loses** is overwritten, its key leaves the outbox and
`captureChanges` returns nothing for it; one that **wins** keeps its key and publishes; a local write
made right after `apply` is stamped above every applied row (the clock observed first); a stamp past
`bound` throws and leaves rows, outbox, applied set and manifests unchanged; a failing `repairs`
function rolls everything back; repairs run only when passed and then in the same commit; the applied set
and manifests are written in the same commit and a rejoin (new database, own earlier file applied)
leaves the outbox empty; applying the same batch twice writes nothing the second time; a SQLDelight query
over `movimiento` collected during the apply emits exactly once after the commit ("screens observe one
change"); `SEED` incoming rows and system categoría names; child sets replaced whole (a movimiento losing
a tag); **regression for the review's blocker**: rows stamped by an unrelated old node `mergeIn`-ed into
a dataset (as a guest restored by Auto Backup would be) stay in the outbox, `captureChanges` returns
them, and after acknowledgement the outbox is empty; the same rows ahead of Google's time are restamped by
`restampFutureStamps` while a foreign applied row at the same stamp is not; an own-node row ahead of the
limit with a base and no outbox key still yields `FutureStampViolation` (the stage-2 test stays); `hasBase` table; the coverage
tests (`SyncRowCoverageTest`, `SyncOutboxTriggersTest`) still pass and the stage-2 capture tests are
adapted (a merged foreign row is now dropped by `apply`, not by `captureChanges`).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
No device-visible change (nothing calls `apply` yet; the capture rule only widens what is published).
