# Stage 3 / Task 14 — Join an existing dataset: the transition and its failure matrix

Blocks: task19, task20, task23. Blocked by: task9, task10, task11, task12.

## Goal

Linking an account whose Drive already holds a Tallybook dataset adopts that dataset: the device
creates its local copy by applying every file, moves this phone's guest data in by merge, repairs what
the merge brought, and publishes it as a change file. The inspection and transition kinds are task12; the
sheet is task20.

## Context

- [Business logic — Access](../../../../business-logic.md#access-association-and-backup) ("the device
  joins it and its guest data is moved into it by the same merge"), D2 move semantics
  ([stage-2 task22](../../stage-2/task22/task.md)), crash recovery ([task24](../../stage-2/task24/task.md)).
- Pieces: `DatasetAssociation.move/mergeGuestInto/createFromSeeds`, `AssociationStorage`
  (`withDatabase`, `withGuest`, `capture`, `prepare`, `exists`, `delete`), `copyGuestInto`/`verifyCopy`,
  `GuestEraser`, `SyncApplier` (task11, standalone), `SyncLocalStore.mergeIn/restampForSync/runRepairs`
  (task9), the inspection and `AssociationStep` ranges of task12 (the join uses 11–17).

## Behavior

- **`DatasetAssociation.join(datasetId)`**, one `TransitionKind.AssociationJoin` run through
  `DatasetTransitions.runTransition` (started only from a tap or the seeds-only auto path, never from the
  background, like `move`), each step reported to the checkpoints once done:
  1. (11) close the guest session; if `tallybook-<id>.db` already exists and no record names it, it is an
     earlier attempt of this same join: delete it (sidecars first) only if it is readable, its
     `sync_state` association is `building`, and it has no verified base and nothing staged — the same
     rule as `DatasetRecovery` (task12 relaxed it: a killed join has applied files, which only hold rows
     that are still on Drive), so a `ready` file is never deleted automatically —
     otherwise fail without touching it;
  2. (12) open the dataset privately (`AssociationStorage.withDatabase`), `state.create(subject,
     Building)`;
  3. (13) apply every file with a `SyncApplier` built over the private stores and `driveFor(owner)`:
     list → `releaseFutureStamps(StampBound.limit(serverTime))` (task1; a rejoin on a database that is new
     has nothing quarantined, but the call keeps the three entry points identical) → `analyze` with this
     database's (empty) bookkeeping → `apply`; repeat for `Relist` up to 3
     times; any other result (`Paused`, `DriveFailure`, `LocalFailure`, still unapplied) fails the join
     and, through the registered cleanup, deletes the building file; the guest is reopened by the runner.
     The applied set belongs to the database, so this device's own earlier files (a rejoin after an
     erase) are downloaded again like any other;
  4. (14) when the guest holds data: `AssociationStorage.captureGuest()`, `mergeIn`, `prepare` the clock
     above the stored maximum, `restampForSync`; **verify first** with the `copyGuestInto` rule — the
     destination's `localHash` equals the hash of the merge of the applied rows with the captured rows,
     with the restamped rows' new stamps substituted — and abort on any difference; **then**
     `runRepairs(clock, SyncRepairs::run)` in its own transaction (a duplicate presupuesto, or a cuenta
     the account deleted that guest movimientos reference, is repaired before the dataset opens; the
     repairs' keys stay in the outbox). A guest `SEED` default cash cuenta whose ID the dataset already
     holds is dropped by the merge (SEED never overwrites); one with another ID (another region currency)
     is restamped and kept — an extra empty Efectivo cuenta in that case is **accepted by the product owner**, with
     no auto-archive;
  5. `recordListing(current bases)` (so `hasBase` holds and `ConfirmBasesMissing` can work),
     `markAssociationReady(counts)`; close the private driver; (15);
  6. (16) `retain(owner, guestPendingErase = guestHeldData)` (one DataStore edit);
     every retained-record call here names its subject (`owner.subject`), per task15's per-subject API
     shape, so stage 4's per-subject store is a storage swap;
  7. (17) `datasets.open(owner)`.
  The opened session's coordinator sees the guest's keys in the outbox (the merge enqueued them; apply had
  cleared the keys of the rows it wrote), so its first cycle publishes one change file — **every key, even
  a row stamped by an old installation** (task9's capture rule); it has no base of its own and does not
  need one (`SyncState.hasBase`).
- `DatasetAssociation.mergeGuestInto` (stage 2, the guest data created after a sign-out) also runs
  `runRepairs` after its `restampForSync`, for the same reason, and keeps the flag arming as today.
- Seeds-only path: a guest with only seeds joins directly (the view model of task20 calls `join` without a
  prompt), `guestPendingErase = false`.
- **`GuestEraser.backsUp`** uses `state.hasBase` instead of `verifiedBaseFileId != null`, still requiring
  `ready`, the owner's subject, nothing staged and an empty outbox, and `guestHoldsMoreThan` false: the
  guest is erased only after the moved rows are in an acknowledged change file.
- Telemetry: breadcrumb `Join` at the start; failures go through `DataFailureReporter`
  (`DataOperation.DATASET_JOIN`, write) — registry lines for the orchestrator.

Tests (androidHostTest, file-backed, fake Drive holding a dataset written by a foreign node with a base
and changes): `join` with guest data: the dataset holds the applied rows and the guest rows, a row the
guest edited later than the account's wins and the reverse, the primary currency of the later stamp wins,
every non-system row has a real stamp, the guest file stays until the first acknowledged change file and
is then erased once; `join` with a seeds-only guest; `join` after a local erase (own earlier files
downloaded, outbox empty after apply, clock above the own earlier stamps, nothing republished);
**regression for the capture bug**: guest rows stamped by an unrelated old installation node (as after an
Auto Backup restore) are in the first change file, the guest file is **not** erased before that file is
acknowledged, and the account holds them afterwards — the same fixture through the stage-2
`mergeGuestInto`; **repairs**: a guest holding a presupuesto for a `(categoria, moneda)` the account
already budgets, and a guest movimiento on a cuenta the account tombstoned, both repaired before the
session opens (one live budget with the higher stamp; the cuenta revived archived), and the same through
`mergeGuestInto`; failure injection at each of steps 11–17 followed by a simulated restart (reopen every
store): before 16 → guest intact, no dataset file, no record; after 16 → the dataset opens and publishes; a
stale unrecorded `building` file of the same ID (killed attempt) is replaced; a stale file that is
`ready`, unreadable, has no `sync_state` row, or has a staged file or verified base is not touched (one
test each), while a `building` one with applied files is replaced; one dataset holds the data at every point; P1 is in force (task3) for the
joined dataset; the stage-2 move tests still pass.

## Checks

Full host suite, detekt, ktfmtCheck, the simulation (`-Ptallybook.simSeeds=20`),
`:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device checks wait for task20 (the sheet)
because nothing reachable calls `join` yet.
