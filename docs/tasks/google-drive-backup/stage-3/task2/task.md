# Stage 3 / Task 2 — Report a kept orphan dataset once, not at every start

Blocks: task12. Blocked by: stage 2.

## Goal

`DatasetRecovery` keeps, and reports through error reporting, a Google dataset file that no record
names unless it is an abandoned `building` file. A `ready` orphan (a kill between marking the
dataset ready and retaining it) is therefore reported on every app start. Report each orphan once,
without ever sending its ID, and mark it reported only when the report was really handed on.

## Context

- Stage-2 task24 "As built" and `DatasetRecovery.discardIfAbandonedBuild`: the keep branches call
  `failures.onFailure(DataOperation.DATASET_RECOVER_ORPHAN, KeptOrphanException(...))`.
- `ErrorReporting` dedupes per process by `(operation, exception type)`, holds events until the
  consent choice resolves, and drops them when the switch is off. It therefore cannot dedupe across
  starts, and the ledger must not mark an orphan reported when the report was deduped or dropped
  ([Error reporting](../../../../features/error-reporting.md); privacy of
  [stage-2 task19](../../stage-2/task19/task.md): no row content, names, emails, tokens, Drive file
  IDs).
- Device-scoped state lives in `PreferencesFile.DEVICE` (`RetainedDatasetRepositoryImpl` is the model
  for a DataStore edit that fails as a value).

## Behavior

- `core/data/dataset/OrphanReportLedger.kt`:
  ```kotlin
  internal interface OrphanReportLedger {
    /** `true` the first time this orphan is seen for this reason; also `true` when the ledger cannot be read. */
    suspend fun shouldReport(id: DatasetId, reason: OrphanKeepReason): Boolean
    suspend fun markReported(id: DatasetId, reason: OrphanKeepReason)
    /** Forgets the given entries (their dataset file is confirmed gone). */
    suspend fun forget(entries: Set<Pair<DatasetId, OrphanKeepReason>>)
    suspend fun entries(): Set<Pair<DatasetId, OrphanKeepReason>>
  }
  enum class OrphanKeepReason { NoGuest, NoSyncState, NotBuilding, BuildHasProgress, Unreadable }
  ```
  `DeviceOrphanReportLedger` stores one string-set preference (`reported_orphans`, entries
  `"<id>#<reason>"`) in the device DataStore. The set stays on the device; IDs never reach a report. A
  failed read or write never throws and never blocks recovery: an unreadable ledger reports (fail open:
  a lost report is worse than a repeated one) and writes nothing.
- **Marked only when sent.** New `fun interface OrphanReporter { fun report(reason: OrphanKeepReason,
  cause: Throwable): Boolean }` in `core/reporting`, implemented by `ErrorReporting` over the same
  dispatch as `onFailure`: it returns `true` when the event was delivered to the sink or queued while
  the consent choice is unresolved, and `false` when the switch is off or the per-process dedupe
  swallowed it. `DatasetRecovery` asks the ledger, calls the reporter, and marks reported only on `true`;
  a `false` caused by dedupe repeats on a later start, so with several orphans of the same reason the
  first is reported and marked and the others follow one start at a time (accepted: orphans are rare,
  and flooding is the thing to avoid). `KeptOrphanException` becomes a sealed family with one class per
  reason so the dedupe cannot swallow a different reason; messages stay fixed strings without the ID.
- **Pruning** never trusts one directory listing: for each ledger entry, `forget` it only when
  `storage.exists(Dataset.Google(id, …))` says the file is gone, and skip pruning altogether when that
  check throws. A listing that fails, or returns empty for a moment, therefore cannot wipe the ledger.
- The delete rule, the guest erase and the "never throws" guarantee are unchanged.
- Registry: `DeviceOrphanReportLedger` and the `OrphanReporter` binding in `di/DatasetModule.kt`, and
  `DataOperation.DATASET_ORPHAN_LEDGER` (write) — lines for the orchestrator.

Tests (androidHostTest, real DataStore on a temp file like `RetainedDatasetRepositoryTest`; a fake
`OrphanReporter`): a `ready` orphan reported on the first recovery and not on 5 further starts (a new
`DatasetRecovery` over the same file each time); a second orphan with another ID reported once; the
same ID with another reason reported once more; a reporter returning `false` (dedupe or switch off)
leaves the orphan unmarked and it is offered again next start; two orphans with the same reason: one
reported per start; the entry disappears when the file is deleted and a file recreated with the same ID
is reported again; a failing `exists` or listing prunes nothing; a failing ledger reports and does not
throw; every reported throwable's message is one of the fixed strings and contains no dataset ID (assert
against the real IDs used); the building-orphan delete rule and the guest erase still behave as in
`DatasetRecoveryTest` / `AssociationRecoveryTest`; `ErrorReporting` returns `true`/`false` for
resolved-on, unresolved, off and deduped.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
No device-visible change.
