# Stage 4 / Task 10 — `DriveErasure`: delete and verify every Tallybook file; erasure telemetry and checkpoints

> **Superseded or reworked:** Reworked by [task24](../task24/task.md): the Drive erase marker is written first, the dataset set is frozen and persisted, the checkpoints are the named `ErasureSteps`. See [erasure-redesign.md](../erasure-redesign.md#5-the-erasing-device-online-only-drive-marker-first).

Blocks: task11. Blocked by: —.

## Goal

One component deletes every Tallybook file in the owner's `appDataFolder`, proves the listing is empty,
and reports counts only; it is the Drive half of the Google erasure.

## Context

- Scope decision: **every Tallybook file of the account, of every dataset and node**, not only the open
  dataset's. Why: (a) the product rule says "every Tallybook file of the account" and "verifies the
  listing is empty"; (b) a file of another dataset that survives (leftovers of decision P2's convergence,
  a whole-copy-choice loser kept by stage 3, a file of a newer format) would turn every other device's
  next cycle into "Choice required" or "Update required" instead of the clean D3 choice; (c) an erase that
  leaves some Tallybook data in the account cannot be called complete. Files without a `tallybookKind`
  property (Moneta's, anything else) are never listed by the remote and never touched; the Google account
  itself and other Drive data are outside the boundary.
- **Oracle**: after the erasure there must be **zero files carrying any `tallybookKind`** — base, change,
  `access-check` and unknown kinds alike. "Verifies the listing is empty" means exactly that, because
  `DriveSyncRemote` already drops files that have no `tallybookKind` (Moneta's, anything else) before the
  erasure ever sees them. A literal "zero files in `appDataFolder`" is therefore **not** claimed and would
  contradict the rule that such files are never touched. The only file with a `tallybookKind` the verification
  may tolerate is a check file created by this same flow's reauthentication (task9), and only between its
  create and its own confirmed delete; the erasure starts after `verify` returned, so in production none is in
  flight, and any other check file (a stranded one, `CleanupPending` left it behind) is deleted like the rest.
- `SyncRemote.list` already returns, across all pages, every file that has `tallybookKind` as
  `Recognized`, `Unrecognized` or `Unreadable`; `SyncRemote.delete` treats an absent file as deleted;
  `SyncRemote.metadata` returns `null` for a missing or trashed file (stage-2 review finding 9).
- `DriveWipe.deleteDatasetFiles` (debug tools) deletes one dataset's files; its loop is the primitive to
  reuse, not duplicate. `OwnerDrive.call` already refreshes a `401` once and backs off on `429`/`5xx`.
- Listing lag: a deleted file can still be listed briefly, and a device mid-upload can create a file right
  after a pass. The verification therefore needs two things: a lag-tolerant re-check and a settle gap.

## Behavior

- `core/data/sync/DriveFileDeletion.kt`: the shared primitive `OwnerDrive.deleteFiles(files, onDeleted)`
  (stop at the first failure, count deletes); `DriveWipe.deleteOwnFiles` calls it (behavior and
  `DriveWipeTest` unchanged).
- `core/data/sync/DriveErasure.kt` (internal): `suspend fun erase(extraIds: Set<String>, progress):
  DriveErasureResult` with `Erased(deleted)` and `Incomplete(reason, deleted, remaining)`. `extraIds` are file
  IDs this device may have created that no listing shows yet (task11 reads them from the dataset's
  `SyncState.staged`, whose file ID is persisted **before** the create request, so a create accepted by Drive
  after the session was cancelled is still known by ID). Algorithm:
  1. list; every file in it is the target set (all `SyncFile` variants, including `Unrecognized` files of
     kind `access-check`, which the access verifier (task9) leaves behind when its own delete is unconfirmed;
     they are **deleted like the rest and required to be gone for the verification**, but **counted apart**: `DriveErasureResult` and the telemetry counts keep
     `accessChecks` separate from `deleted`, so they never read as the account's data);
  2. delete the targets in this order: **bases first (current, then protection), then changes, then
     everything else (unrecognized, unreadable)**, so an interrupted erasure leaves other devices a dataset
     with no base (which they read as "backups missing", the D3 choice) rather than a healthy-looking base;
     progress reported as a fraction; `checkpoints.reached(ErasureStep(3))` after the first successful
     delete. Delete every `extraIds` entry directly too (`delete` already treats an absent file as done);
  3. **verify**: list again; a listed file whose `metadata` is `null` is listing lag and is ignored; a listed
     file that exists is deleted and the verification restarts; each `extraIds` entry is probed with
     `metadata` and deleted if it exists. At most 3 rounds; still existing → `Incomplete(StillListed,
     remaining = n)`;
  4. once a listing is empty (or holds only lagging files) and every extra probe answered "absent", wait
     `verificationGap` (default 5 s, injected so tests need no time), then list again **and probe the extras
     again** (a create that was in flight when the session was cancelled can land after the first probe and
     stay invisible to a lagging listing, but not to a lookup by ID); both clean → `Erased`; anything found
     returns to step 3 within the same 3-round bound;
  5. `ErasureStep(4)` is reached only when the clean result is confirmed.
  Failures map to reasons (`Offline`, `ConsentRequired`, `PermissionDenied`, `RateLimited`, `Unknown`)
  through the same classification the cycle uses (`toStatus()`); the first failure stops the pass and returns
  `Incomplete` with how many were deleted; nothing is ever created.
- Limit, stated in the class doc and task18: no distributed lock exists, so a device that uploads in the
  instant after the second empty listing can leave one file behind. That device's next cycle finds no base
  and pauses `backups_missing`, and repeating the erasure removes the stray.
- Telemetry (privacy by construction, stage-2 task19 types): `SyncEventKey.ERASE_INCOMPLETE
  ("sync.erase.incomplete")` raised once when an erasure ends `Incomplete`; new `SyncStep` values
  `ERASE_LIST`, `ERASE_DELETE`, `ERASE_VERIFY`, `ERASE_LOCAL`; reason code `STILL_LISTED` added to
  `SyncReasonCode`;
  counts use `FILES`, `DELETED`, `PENDING`. Breadcrumbs `SyncBreadcrumb.Erase(step)` (grammar
  `sync:erase:<step>`) travel with events only. No Drive file ID, subject, email, token or dataset ID
  enters any of them. `SyncCheckpoint.ErasureStep(step: Int)` is added in `SyncTypes.kt` (like
  `AssociationStep`) and is delay-armable in task11's debug controls.

## Tests (commonTest / androidHostTest with MockEngine-backed `DriveSyncRemote` and the stage-2 `FakeDrive`)

- A listing holding a stranded `access-check` file (and one of an unknown kind): both are deleted, counted
  (`accessChecks` / `deleted`), and the verification fails (`StillListed`) if either survives; a Moneta-style file
  with no `tallybookKind` is never listed, never touched and does not count against "empty". A test-only
  tolerance exists for a check file created by the reauthentication of the same run while its own delete is in
  flight.
- Order: the audit log shows every base deleted before the first change and every change before the rest.
- Staged ID: an `extraIds` entry that is not listed is deleted by ID; a create that lands **after** the pass
  (FakeDrive accepting a suspended upload after the cancel) is found by the post-gap probe and deleted,
  `Erased` only afterwards; a listing that lags behind that file never makes the result `Erased` early.
- A drive holding 2 bases, a protection base, 7 changes of two datasets, a newer-format file, an
  unreadable-properties file and a Moneta-style file with no `tallybookKind`: after erase every Tallybook
  file is gone, the Moneta file remains, `Erased(deleted = 12)`.
- Listing lag: a deleted file still listed once → ignored via `metadata == null`, no extra delete, result
  `Erased`; a file created by "another device" between the two verification listings → deleted, `Erased`
  after round two; one that keeps reappearing for 3 rounds → `Incomplete(StillListed)`.
- Failure at the k-th delete (5xx beyond backoff, 401 twice, 403 permission, offline) → `Incomplete` with
  the right reason and counts, no create call, and a second run finishes the job (idempotent).
- Pagination: more than one page lists and deletes everything; a failed page is `Incomplete`, never
  "empty".
- Request budget: n deletes plus 2 to 4 lists on a clean drive.
- Privacy: events and breadcrumbs from a fixture holding an email, subject, token and file IDs contain
  none of them and only allow-listed tag keys; `ReportScrubTest` extended with the new key;
  per-process dedupe applies.
- `DriveWipeTest` unchanged and green.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
