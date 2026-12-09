# Stage 3 / Task 15 — Convergence record: `convergedFrom`, `convergeTo` and its recovery

Blocks: task19. Blocked by: task12.

## Goal

The device-level state a convergence (decision P2) needs to survive a crash: the retained record can
move from the loser's dataset to the winner's in one write while remembering the former dataset, and
startup recovery finishes the cleanup of its local file. The transition itself is task19.

## Context

- [README — Dataset identity and storage](../../README.md#dataset-identity-and-storage) (the device
  DataStore holds the single retained record) and [decision P2](../../README.md#sync-cycle).
  `RetainedDatasetRepository(Impl)`, `RetainedDatasetRecord`, `DatasetRecovery` (task2's report-once
  ledger, task12's relaxed building rule).

## Behavior

- `RetainedDatasetRecord` gains `convergedFrom: DatasetId? = null`, stored under a new optional key
  (`retained_dataset_converged_from`). A stored value that is not a valid non-guest `DatasetId`, or one
  equal to the record's own dataset, reads as an invalid record like the other malformed cases
  (`DataOutcome.Failure`, never "no record"). `clear()` removes it too.
- `RetainedDatasetRepository.convergeTo(from: Dataset.Google, to: Dataset.Google): DataOutcome<Unit>`: one
  DataStore edit that, when the record names `from`, replaces the dataset with `to`, keeps
  `guestPendingErase` as it was and sets `convergedFrom = from.id`; when the record already names `to`
  with `convergedFrom == from.id` it is a no-op success (a retry after a crash is safe); any other record,
  a different subject, or no record fails with `RetainedDatasetConflict` / `InvalidInput` and writes
  nothing. `clearConvergedFrom(subject)` clears only that key.

- **Per-subject API shape (stage 4 forward-compatibility).** Stage 4 replaces the single retained record
  with one record per Google subject (see stage-4 task2). So that stage 4 only swaps the storage, every
  record method this task adds or touches names the subject it acts on: `convergeTo(from, to)` (the
  subject is `from.subject`, which must equal `to.subject`), `clearConvergedFrom(subject: String)`; and
  any `markGuestPendingErase` / `clearGuestPendingErase` call this task makes passes the subject too.
  Over today's single record, a subject that does not match the stored record fails with
  `RetainedDatasetConflict` and writes nothing. Do not add a multi-record store here.
- `DatasetRecovery`: a record with `convergedFrom` set and a file `tallybook-<that>.db` present → delete
  the file (sidecars first), then clear the flag; if the file is already gone just clear it; never when
  the ID equals the record's own dataset; a failed read of the record deletes nothing; never throws (the
  other rules and the report-once ledger are unchanged). The flag is checked before `googleDatasetIds()`
  is used for orphans, so this file is deleted rather than reported.
- `StartupSelection` and `DatasetTransitions` need no change (the record change is observed as today and
  the transition of task19 opens the winner itself).
- Registry: none beyond `DataOperation` names already used by the retained repository.

Tests (androidHostTest, real DataStore on a temp file, like `RetainedDatasetRepositoryTest`;
`DatasetRecoveryTest`): `convergeTo` replaces the dataset, keeps the pending-erase flag true and false,
sets `convergedFrom`; a repeated call is a no-op; a record naming another dataset, another subject, or
nothing fails and leaves the record as it was; an invalid stored `convergedFrom` is an invalid record;
`clearConvergedFrom` leaves the rest; `clear()` removes everything; recovery with `convergedFrom` and the
former file present deletes it (sidecars first) and clears the flag, with the file absent only clears, and
never touches a file equal to the record's dataset; a failing record read deletes nothing; the former file
is not reported as an orphan; the stage-2 recovery and association-recovery tests pass unchanged.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
No device-visible change.
