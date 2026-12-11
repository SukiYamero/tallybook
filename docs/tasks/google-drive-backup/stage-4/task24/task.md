# Stage 4 / Task 24 — `DriveErasure` rework: marker first, persisted plan, verification; `ErasureSteps` and every literal-step test site

Blocks: task25. Blocked by: task19, task21. Reworks task10. Redesign: [erasure-redesign.md](../erasure-redesign.md) section 5.

## Goal

The Drive half of an account erasure creates its marker, read back by ID, before the first delete; deletes the datasets named by a **persisted plan** (bases first); never deletes a marker of any version; and reports a clean result only when the listing holds no file of a planned dataset and none that names no dataset, other than markers, with
the marker still naming every planned id. A run that is killed anywhere and run again completes without a second marker. The checkpoint renumbering lands here, with every test site that used a literal step, so the host suite stays green after the wave.

## Context

- `DriveErasure` (`core/data/sync`: `erase(extraIds, progress)`, `ErasureLedger`, `inErasureOrder`, `verify`, `verifyRound`, `settleRound`, `probe`, `MAX_ROUNDS = 3`, `verificationGap = 5 s`), `DriveFileDeletion`, `SyncCheckpoint.ErasureStep`, `SyncDebugControls.DelayableCheckpoints` (`erasure_step_<n>`), `SyncReport`
  (`ERASE_INCOMPLETE`), `GoogleAccountErasure.kt` (the checkpoint constants `AFTER_MARKER`…`AFTER_SIGN_OUT` and the call to `DriveErasure.erase`).
- Task19 (`createEraseMarker`, `EraseMarkerData`, symbols), task21 (`OwnerDrive.listingRaw()`, `ErasureView`, lenient `datasetId`). Task25 persists the plan with the local marker and calls this class.

## Behavior

- **`ErasureSteps`** in its **own new file** `core/model/sync/ErasureSteps.kt`: `Persisted = 1, SessionClosed = 2, GuestCopyErased = 3, DriveMarker = 4, FirstDelete = 5, DriveClean = 6, LocalFiles = 7, RecordCleared = 8, SignedOut = 9` (named constants plus `fun checkpoint(step) = SyncCheckpoint.ErasureStep(step)`); `SyncDebugControls.DelayableCheckpoints` lists 1..9 through them.
  `DriveErasure` reaches `DriveMarker`, `FirstDelete` and `DriveClean`.
- **Ownership exception (review I2)**: this task alone edits the numbering and **every** literal-step site, although they belong to other tasks' files: `GoogleAccountErasure.kt` (constants only), `GoogleAccountErasureSimTest.kt:71,101`, `ErasureInterruptionTest.kt:41,213`, `GoogleAccountErasureTest.kt:433` and `ALL_STEPS`, `ErasureCrashMatrixTest`, `ErasureMatrixSupport.kt:40`, `DriveErasureTest`,
  `SyncDebugControlsTest`, `SyncToolsBindingsTest`. Mapping of the merged numbers: old 1 → `Persisted`, old 2 → `SessionClosed`, old 3 (first delete) → `FirstDelete`, old 4 (clean) → `DriveClean`, old 5 (after files) → `LocalFiles`, old 6 (record cleared) → `RecordCleared`, old 7 (signed out) → `SignedOut`; `GuestCopyErased` and `DriveMarker` are new (reached by task25 and by this class).
  After this task the full suite is green with the merged flow still using its old order (`GoogleAccountErasure` reaches only the constants it reaches today).
- `ErasePlan(frozenIds: Set<DatasetId>, markerFileId: String)` and `ErasePlan.from(listing: Listing, ownIds: Set<DatasetId>, markerFileId: String): ErasePlan | TooManyDatasets`: frozen ids = `ownIds` ∪ the `datasetId` of every file in the raw listing (`Recognized`, and the lenient id of `Unreadable`/`Unrecognized`) ∪ the ids named by listed readable markers; refuses above 60 ids or when the ids do not pack into 20
  properties (a pure function; task25 persists the plan and maps the refusal).
- `DriveErasure.erase(plan: ErasePlan, extraIds: Set<String>, stamp: EraseStamp, progress)` with `EraseStamp(device: String?, erasedAt: Instant)`:
  1. **Marker first**: `listingRaw()`; **probe `plan.markerFileId` by `metadata`**: found → it must name every `frozenIds` (read back, else `Incomplete(MarkerMissing)`); missing → `createEraseMarker` with that ID (`Conflict` is the existing file), `erasedAt` = the listing's server time else `stamp.erasedAt`, `device` = `stamp.device`, then read it back. A create or read-back failure returns
     `Incomplete` with nothing deleted. **Drive full (review I4)**: on `StorageFull` at the create, one bounded pre-marker delete is allowed: one **change file of the plan's own dataset** (never a base; skip if none), then the create is retried once; a second failure is `Incomplete(DriveFull)` (`SyncReasonCode.DRIVE_FULL`). Checkpoint `DriveMarker` after the read-back.
  2. **Deletion order**: current bases, protection bases, changes, then **files that name no dataset** (`Unrecognized`/`Unreadable` without a `datasetId`), then every other file of a frozen id; `extraIds` (the staged file) by ID; **never a marker of any kind or version** (`kindValue == erase-marker` is exempt even when unrecognized); files whose `datasetId` is not in `frozenIds` are skipped (they are another
     device's new dataset); access-checks are deleted and counted apart, as today. `inErasureOrder` gains the "no dataset" tier and drops markers.
  3. **Verification**: the rounds of today; `findExisting` = the raw listing minus markers, minus files of ids outside `frozenIds`, plus the ID probes of `extraIds`; "empty" is two empty finds `verificationGap` apart; at most `MAX_ROUNDS` rounds, each deleting what it found. A clean result also re-reads the markers: the readable markers' union must contain `frozenIds`; if not (the marker was deleted from Google's settings meanwhile) the marker
     is created again once with a new Drive ID and the round repeated, else `Incomplete(MarkerMissing)`. `Erased(deleted, accessChecks, markers)` (counts only).
- **Compile patch of the merged caller**: until task25 persists the plan with the local marker, `GoogleAccountErasure.eraseDriveThenPhone` builds the plan inline (a raw listing, one `generateIds(1)`, `ErasePlan.from`, a refusal mapped to `Incomplete`) and passes a stamp with the current clock and no device name; task25 replaces it. This is the only edit to that file besides the constants.
- The race is not claimed away: the KDoc replaces the old "Limit" paragraph with the guarantee and residual of redesign section 8.
- Telemetry: `ERASE_INCOMPLETE` as today plus `count.markers`; no id, name or email anywhere, including `toString` of the result types. `DriveErasureRig` (this task owns it) gets real marker behavior; every other fake keeps the task19 stub.

## Tests (failing first; `DriveErasureRig`/`FakeDrive` with its audit log, `wait` injected)

- **Marker-first ordering**: for a Drive with a base, a protection base, three changes, a P2 loser's files and an access-check file, the audit shows the marker `Created` and read back **before the first `Deleted`**; its ids are exactly the plan's; **no `Deleted` ever targets a marker**, in any failure case.
- Deletion order: current bases, protection bases, changes, no-dataset files, the rest; the staged ID by ID.
- Final state: only the marker remains; a rerun on that state is a no-op that returns `Erased` with no second marker (the persisted ID is probed and found); a kill after the create was accepted but before the read-back: the resume probes by ID and completes without a duplicate. **No duplicate when the earlier marker is visible or probed**; with listing lag hiding an *older* marker a duplicate is allowed and asserted benign.
- **Frozen set**: a file of a dataset created after the plan (a new ID) is neither deleted by the run nor by its resume, and verification still ends clean; a resumed run (marker found) never adds ids from the files.
- **Unreadable files (review I3)**: an unreadable file **of a new dataset** (valid `datasetId` outside the plan) survives a resumed erasure; an unreadable base of a planned dataset is deleted; an **older build never deletes a newer-format marker** (`Unrecognized`, `erase-marker`): a marker of `formatVersion` 2 survives the run and the sweep.
- Late uploads: a file of a planned id appearing mid-verification is deleted by the next round; one accepted after the final empty listing (a suspended create) is not deleted by this run, `Erased` is returned, and the test documents the residual (task21 hides it, task22 sweeps it).
- **Drive full**: a `StorageFull` on the marker create deletes exactly one own change file (never a base; none present → no delete), retries once and succeeds; a second `StorageFull` → `Incomplete(DriveFull)` with the marker absent and the base untouched.
- Failures: a marker create failing (401 twice, 403, offline, 5xx beyond backoff) → `Incomplete`, zero deletes, `ERASE_INCOMPLETE` once with no content; a read-back that does not parse → `Incomplete`, zero deletes; the marker removed mid-run is rewritten once, a second removal → `Incomplete(MarkerMissing)`.
- `ErasePlan.from`: own ids included even if absent from the listing; ids from every file class; an exactly-60-id listing passes, 61 → `TooManyDatasets`; ids that do not pack → `TooManyDatasets`.
- `ErasureSteps`: a test asserts the nine names and values and that no production file or test uses a numeric literal for a step (a source scan over `ErasureStep(`); every migrated test site passes with the merged flow.
- Telemetry privacy fixture for every event.

## Checks

Full host suite (this is where it must stay green across the renumbering), detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64` and the iOS test-source compile.
