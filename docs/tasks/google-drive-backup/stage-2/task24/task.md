# Stage 2 / Task 24 — Association crash recovery

Blocks: task25. Blocked by: task21, task22.

## Goal

A crash or failure at any association step ends, after the next start, in exactly one consistent
state with no data loss and no second dataset.

## Behavior

Startup recovery, run by `DatasetTransitions.start()` (task21) before `StartupSelection` opens
anything, and again after each verified upload while `guestPendingErase` is set:

- `guestPendingErase` with a record → open the Google dataset; delete the guest database and clear
  the flag only when it bootstraps, its `sync_state.association` is `ready` and it has a verified
  base; otherwise keep the guest file (hidden: the Google dataset is the open one). Never delete the
  guest on a failed read.
- A `tallybook-<id>.db` that no record names: deleted only if its `sync_state.association` is
  `building`; with `ready` (or unreadable) it is kept and reported. Sidecars are deleted before the
  main file (stage-1/task7).
- A record whose file is missing → `GuestWithError` (task20), never a silent new dataset.

Tests: failure injection after each association step 1–6 (task22), using its `SyncCheckpoints`, followed by a simulated restart
(reopen every store and driver), asserting the resulting state, the row counts and that exactly one
dataset holds the user's data; the orphan-file table (`building`, `ready`, unreadable); a missing
file for an existing record.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi: kill the app during the move (after the progress UI appears) and reopen → one dataset with the
data.

## As built

- `DatasetRecovery` (the bound `StartupRecovery`) runs inside the startup transition. It deletes an
  unrecorded Google file, sidecars first, only when ALL of these hold (`discardIfAbandonedBuild`):
  1. the retained-record read succeeded and no record names the file (a record naming it, with or
     without `guestPendingErase`, is never touched);
  2. the guest database still exists;
  3. the file is readable and its `sync_state.association` is `building`;
  4. it has no verified base, nothing staged and no applied file.
  Everything else is kept and reported (`DATASET_RECOVER_ORPHAN`): a `ready` marker even with no
  base (a kill between steps 4 and 5), no `sync_state` row, an unreadable file, a building file with
  a base, a staged file or an applied file, and any file while the guest database is missing. A
  failed record read deletes nothing. Recovery then runs `GuestEraser`, and never throws, so a
  leftover it cannot delete never blocks startup.
- `GuestEraser.eraseIfBackedUp()` deletes the guest file and then clears `guestPendingErase` only when
  the record's Google database is readable, `ready`, owned by the record's account, has a verified
  base, no staged file and an empty outbox (stricter than "verified base": a merge into a dataset
  that already had a base leaves moved rows only in the outbox). An open guest, a closing session, a
  missing file or any failed read keeps the guest.
- A record whose file is missing: `select()` returns `GuestWithError(RetainedDatasetFileMissing)`
  through `StartupSources.googleFileExists` (so a Retry or a record change never opens a new, empty
  dataset), and `DatasetAssociation.openRetained` throws the same error instead of resuming.
- Post-upload hook: `SyncCoordinator` calls `GuestEraseCheck.cycleCompleted()` after a cycle that
  ended `UpToDate` or `Pending`. `GuestEraseTrigger` launches the check on the app scope under
  `DatasetTransitions.exclusively` (the transition lock, no published state), so the coordinator
  never closes or switches a dataset and never waits for the lock. Once the flag is cleared later
  calls are no-ops, so a verified upload erases the guest exactly once.
- Platform seam: `DatabaseDriverFactory.exists(Dataset)` and `googleDatasetIds()` (Android
  lists `noBackupFilesDir`; iOS reports none, so recovery does nothing there).
- Kept on purpose: a `ready` Google file that no record names (a kill after step 4) stays on disk and
  is reported on every start; the guest keeps all data and a new move builds a fresh dataset.
