# Stage 2 / Task 12 — Association (guest → Google dataset)

Blocks: task13. Blocked by: task3, task6, task8, task10, task11.

## Goal

Linking produces a Google dataset without losing, duplicating or cross-assigning data, on the happy
path. Crash recovery and failure injection are task13.

## Context

- Decision D2 (move; guest emptied). `DatasetSnapshotStore` (task3), `BackupStateStore` (task8),
  `VerifiedDriveTokens` (task6), `RetainedDatasetRepository` and `DatabaseDriverFactory` (stage 1).

## Behavior

`core/data/dataset/DatasetAssociation.kt`, run after `connectDrive` or from the
`OpenGuest(offerAssociation = true)` prompt; UI in `feature/association/{ui,viewmodel}` (sheet hosted by
the shell, blocking progress while it runs):

1. `VerifiedDriveTokens` for the new owner + `list()`. Failure → Retry; nothing changes.
2. Any Tallybook file → "Backups found in your Drive": guest data stays, link stays, no upload
   (restore is stage 3; sign out returns to plain guest).
3. None and the guest revision is `SEED` (only seeds; e.g. fresh install linking in onboarding) →
   create the Google dataset directly (seeded, `baseline = empty`, `association = ready`), retain it
   with `guestPendingErase = false`, open it. No prompt.
4. None and the guest has user data → confirmation sheet (counts of movimientos and cuentas, the
   account email). Cancel → nothing changes. Confirm:
   1. `controller.close()` (guest shell, jobs, drafts, Undo gone);
   2. new `DatasetId.random()`; open its database privately through `DatabaseDriverFactory`;
      `backup_state(owner, baseline = empty, association = building)`;
   3. open the guest database privately, `capture`, `replaceWith` into the new one, re-capture and
      compare counts + SHA-256;
   4. `markAssociationReady(sourceRevision, counts)`; close both private drivers;
   5. `retain(dataset, guestPendingErase = true)` (one device DataStore edit);
   6. `controller.open(Google dataset)`; on success with matching counts, `deleteDatabase(Guest)` and
      `clearGuestPendingErase()`.

The opened Google session starts its coordinator (task10), whose first cycle publishes with
`parent = none`.

Tests: association table (empty Drive + seeds-only, empty Drive + data + confirm, cancel, backups
found, listing error); after confirm the Google dataset holds every guest row and the primary currency,
the guest file is gone, and the coordinator issues one create.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi association flows as in [tasks.md](../tasks.md#exit) (the user consents by hand).
