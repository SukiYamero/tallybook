# Stage 2 / Task 10 — Startup selection and association

Blocks: stage 3. Blocked by: task9.

## Goal

Linking produces a Google dataset without ever losing, duplicating or cross-assigning data: startup
opens the right dataset, a second account is refused before anything is stored, and the guest → Google
move is crash-safe at every step.

## Context

- Decision D2 (move; guest emptied). Increment A: `feature/onboarding` (Welcome → native account →
  Drive explanation → consent → `AccountLinkRepository.connectDrive` verifies and stores the link).
- `RetainedDatasetRepository` (stage-1/task3), `ActiveDatasetController` (stage-1/task5),
  `BackupStateStore` (task8), `DatasetSnapshotStore` (task3).

## Behavior

- Startup selection, a pure table-tested function of (link outcome, retained record outcome):
  Google(s) + record of s → open it · Google(s) + record of another subject → `Blocked` state (sign
  out is the only action until stage 4) · Google(s) + no record → guest + association prompt ·
  Guest/Undecided → guest · any read **failure** → guest, backup off, error state; never treated as
  "no record", never followed by cleanup.
- Startup recovery, before opening: `guestPendingErase` with a record → open the Google dataset;
  only if it bootstraps and its counts match the journal, delete the guest database and clear the flag;
  otherwise keep the guest and show the error. A `tallybook-<id>.db` that no record names is deleted
  only if its `backup_state.association` is `building`; with `ready` it is kept and reported.
- Mismatch guard where the link is written: `connectDrive` rejects a subject different from the
  retained owner before storing the link (`GoogleAccessError.AnotherAccountRetained`).
- Association (after `connectDrive`, or from the prompt), in `core/data/dataset/DatasetAssociation.kt`:
  1. `VerifiedDriveTokens` for the new owner + `list()`. Failure → Retry; nothing changes.
  2. Any Tallybook file → "Backups found in your Drive": guest data stays, link stays, no upload
     (restore is stage 3; sign out returns to plain guest).
  3. None and the guest revision is `SEED` (only seeds; e.g. fresh install linking in onboarding) →
     create the Google dataset directly (seeded, `baseline = empty`, `association = ready`), retain it
     with `guestPendingErase = false`, open it. No prompt.
  4. None and the guest has user data → confirmation sheet (counts of movimientos and cuentas, the
     account email). Cancel → nothing changes. Confirm:
     1. `controller.close()` (guest shell, jobs, drafts, Undo gone; blocking progress UI);
     2. new `DatasetId.random()`; open its database privately through `DatabaseDriverFactory`;
        `backup_state(owner, baseline = empty, association = building)`;
     3. open the guest database privately, `capture`, `replaceWith` into the new one, re-capture and
        compare counts + SHA-256;
     4. `markAssociationReady(sourceRevision, counts)`; close both private drivers;
     5. `retain(dataset, guestPendingErase = true)` (one device DataStore edit);
     6. `controller.open(Google dataset)`; on success with matching counts, `deleteDatabase(Guest)` and
        `clearGuestPendingErase()`.
- Tests: startup table; association table (empty Drive + seeds-only, empty Drive + data + confirm,
  cancel, backups found, listing error); failure injection after each step 1–6 followed by a
  simulated restart (reopen everything) reaching a consistent state with no data loss and no second
  dataset; a mismatched `connectDrive` stores nothing.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi association flows as in [tasks.md](../tasks.md#exit).
