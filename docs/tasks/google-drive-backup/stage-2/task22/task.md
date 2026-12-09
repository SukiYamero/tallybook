# Stage 2 / Task 22 — `DatasetAssociation`: move this device's data into the account (D2)

Blocks: task23, task24, task28. Blocked by: task7, task8, task11, task18, task21.

## Goal

Linking with an account that has no Tallybook dataset produces a Google dataset holding this device's
data, without losing, duplicating or cross-assigning anything, and the guest copy disappears only
after the account holds a verified backup. Joining an existing dataset is stage 3.

## Context

- Decision D2: [Business logic — Access, association and backup](../../../../business-logic.md#access-association-and-backup).
  `SyncLocalStore` (task8), `SyncStateStore` (task7), `VerifiedDriveTokens` (task11),
  `RetainedDatasetRepository` and `DatabaseDriverFactory` (stage 1), `DatasetTransitions` (task21).

## Behavior

`core/data/dataset/DatasetAssociation.kt`, every operation run through
`DatasetTransitions.runTransition`:

- `inspect()`: `VerifiedDriveTokens` for the new owner + `list()`. Failure → Retry, nothing changes.
  Any Tallybook file → `BackupsFound` (guest data stays, link stays; joining is stage 3). Otherwise
  `SeedsOnly` (StartupSelection's user-data predicate is false) or `Offer(counts, email, tooLarge)`,
  where `tooLarge` comes from a dry-run `captureBase` + `encode` of the guest (a dataset that could not
  be backed up is not moved).
- `createFromSeeds()`: create the Google dataset directly (bootstrapped with real stamps for its
  default cash cuenta and preference, `association = ready`), retain it with
  `guestPendingErase = false`, open it.
- `move()`, after the user confirms:
  1. `controller.close()`;
  2. new `DatasetId.random()`; open its database privately through `DatabaseDriverFactory`;
     `SyncStateStore.create(owner, association = building)`;
  3. open the guest database privately; `captureBase`; `replaceWith` into the new one;
     `restampForSync`; compare `localHash` of the new one with `CanonicalContent.hash` of the capture
     restamped in memory — any difference aborts;
  4. `markAssociationReady(counts)`; close both private drivers;
  5. `retain(dataset, guestPendingErase = true)` (one device DataStore edit);
  6. `controller.open(Google dataset)`. The guest file is deleted later, by task24's check, once the
     Google dataset has a verified base.
  Each step calls `checkpoints.reached(AssociationStep(n))`. Step 1 may wait until the next foreground
  (the shell's recomposer pauses while stopped, task21); `move()` is started only from the user's tap,
  never from a background path, and imposes no timeout on that wait. The cleanup handler for a failure
  before step 5 deletes the `building` file (sidecars first) and leaves the guest untouched.
- `mergeGuestInto(open Google dataset)` (for `offerMergeGuest`): the Google session stays open; the
  guest database is opened privately, `captureBase`, `mergeIn` into the open Google dataset (its
  triggers enqueue the moved rows), `restampForSync`, then sets the flag through a new
  `RetainedDatasetRepository.markGuestPendingErase()` (stage-1 `retain` is idempotent for the same
  dataset and never re-arms the flag); the guest file is deleted after the next verified upload
  (task24).
- The opened Google session's coordinator sees no verified base, so it is dirty and its first cycle
  uploads the base.

Tests: inspect table (empty Drive + seeds-only, empty Drive + data, too large, backups found, listing
error); after `move` the Google dataset holds every guest row and the primary currency, every row
outside the system categorías has a real stamp, the guest file still exists, and the coordinator
uploads one base; `mergeGuestInto` keeps the newer of two rows and publishes the moved rows; a
failure at each step before 5 leaves the guest open and no `building` file.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
