# Stage 4 / Task 24 — `DriveErasure` rework: marker first, frozen id set, verification, renumbered steps

Blocks: task25. Blocked by: task19, task21. Reworks task10. Redesign: [erasure-redesign.md](../erasure-redesign.md#5-the-erasing-device).

## Goal

The Drive half of an account erasure writes its marker before the first delete, deletes the datasets that existed when the marker
was written (bases first), never deletes a marker, and reports a clean result only when the listing holds no Tallybook file of a
marked dataset and none that names no dataset, with marker(s) still naming every deleted id. A run that is killed anywhere and
run again completes without a second marker.

## Context

- `DriveErasure` (`core/data/sync`: `erase(extraIds, progress)`, `ErasureLedger`, `inErasureOrder`, `verify`, `verifyRound`,
  `settleRound`, `probe`, `MAX_ROUNDS = 3`, `verificationGap = 5 s`), `DriveFileDeletion` (`deleteFiles`), `SyncCheckpoint.ErasureStep`,
  `SyncDebugControls.DelayableCheckpoints` (`erasure_step_<n>`), `SyncReport` (`ERASE_INCOMPLETE`, `ERASE_*` steps).
- Task19 (`createEraseMarker`, `EraseMarkerData`, `MARKER_MISSING`), task21 (`OwnerDrive.listingRaw`, `ErasureView`).
- `GoogleAccountErasure` (task25) calls this class; the old call `erase(extraIds, progress)` is replaced, and this task updates
  the `GoogleAccountErasure` **call site only to keep it compiling** by passing a stamp built with the current clock and no
  device name; task25 supplies the real name.

## Behavior

- `erase(extraIds: Set<String>, stamp: EraseStamp, ownDatasetIds: Set<DatasetId>, progress)` where
  `EraseStamp(device: String?, erasedAt: Instant)`; `ownDatasetIds` are the record's dataset and `convergedFrom`.
- **Steps checkpoints are renumbered** and named: `object ErasureSteps { const val LocalMarker = 1; SessionClosed = 2; DriveMarker
  = 3; FirstDelete = 4; DriveClean = 5; LocalFiles = 6; RecordCleared = 7; SignedOut = 8 }`; `DriveErasure` reaches `DriveMarker`,
  `FirstDelete` and `DriveClean`; `GoogleAccountErasure` (task25) reaches the others; every literal in production code and tests
  moves to the constants, and `SyncDebugControls.DelayableCheckpoints` lists 1..8. This task updates the literals in `DriveErasure`
  and its tests; the other files are task25's and task28's.
- **Marker first.** `execute()`:
  1. `listingRaw()`; keep `ErasureView` of it (all markers, readable and not).
  2. **Which mode.** If the listed readable markers already name the record's own dataset (`ownDatasetIds`), a marker of this
     erasure (or of the same dataset's erasure by another device) exists: this is a **resume**, the frozen set is exactly the ids
     the listed markers name (plus `ownDatasetIds`), and no id is added from the files. Otherwise this is the **first marker**:
     the id set = `ownDatasetIds` ∪ the `datasetId` of every `Recognized` file ∪ the ids of every listed readable marker.
  3. `unnamed` = the id set minus the ids the listed readable markers name (always empty on a resume). If `unnamed` is not
     empty: write markers of at most 20 ids each with `createEraseMarker` (pre-generated IDs from `generateIds`; `Conflict` on a
     retried ID is the existing file), `erasedAt` = the listing's server time else `stamp.erasedAt`, `device` = `stamp.device`;
     **read each back by `metadata`** and check it parses to at least those ids. A create or read-back failure returns
     `Incomplete` with nothing deleted. **The marker naming `ownDatasetIds` is written last** (the commit marker): until it is
     listed the run is in the first mode, so a kill between the markers of a split set (more than 20 ids) is repaired by the next
     run, which recomputes the whole set, finds the partial markers already naming some ids and writes only the rest; nothing is
     deleted before the commit marker is read back. Checkpoint `DriveMarker` after it is confirmed (also reached on a resume that
     finds it already there).
  4. The **frozen set** is the set of step 2. **A file whose dataset is not in it is never deleted by this run.**
- **Deletion order**: current bases, protection bases, changes, files that name no dataset (`Unrecognized`, `Unreadable`), then
  every other `Recognized` file of the frozen set; `extraIds` (the staged file) by ID; never a marker (readable or not); access
  checks are deleted and counted apart, as today. `inErasureOrder` gains the "no dataset" tier and drops markers.
- **Verification**: `findExisting` = the raw listing minus markers, minus files of ids outside the frozen set, plus the ID probes
  of `extraIds`; "empty" is two empty finds `verificationGap` apart; at most `MAX_ROUNDS` rounds, each deleting what it found
  (same order). A clean result additionally re-reads the listing's readable markers: their union must contain the whole frozen
  set; if not (a marker deleted from Google's settings meanwhile) write the missing marker(s) again and repeat the round once,
  else `Incomplete(MarkerMissing)` with `SyncReasonCode.MARKER_MISSING`. `Erased(deleted, accessChecks)` unchanged in shape;
  it adds `markers: Int` (count only).
- **The race is not claimed away**: the KDoc states the guarantee and residual of the redesign (section 8), replacing the old
  "Limit" paragraph. A stray that appears after the last empty find is removed by the next device that lists (task22).
- Telemetry: `ERASE_INCOMPLETE` as today (`count.files`, `count.deleted`, `count.pending`) plus `count.markers`; no ID, name or
  email anywhere, including `toString` of the result types.

## Tests (failing first; `FakeDrive` with its audit log, `wait` injected)

- **Marker-first ordering**: for a Drive with a base, protection base, three changes, a P2 loser's files and an access-check
  file, the audit shows the marker `Created` and read back (`metadata`) **before the first `Deleted`**; the marker's ids are exactly
  the datasets present; no `Deleted` targets a marker, at any point or in any failure case.
- Deletion order: current bases, protection bases, changes, no-dataset files, the rest; a stray of the staged ID by ID.
- Final state: only the marker(s) remain; `Erased.markers` ≥ 1; a rerun on that state is a no-op that returns `Erased` (no second
  marker: the existing marker names the ids).
- **Frozen set**: after the marker is written, a file of a new dataset Z (created by another device) appears; the run deletes
  nothing of Z and still verifies clean (a Z file is outside the verified set); a resumed run (marker listed, Z present) leaves Z.
- A file of a marked id appearing mid-verification (a late upload) is deleted by the next round; one appearing after the final
  empty listing (suspended create accepted late) is **not** deleted by this run and `Erased` is returned: the test documents the
  residual and asserts the file is hidden from `listing()` (task21) and swept by it (task22).
- Kill: the marker create sent and accepted but killed before the read-back; killed after `DriveMarker`; killed between deletes;
  each resume (a new `DriveErasure` over the same fake) completes with exactly the first marker or one marker per id group, never
  two markers naming the same id.
- More than 20 ids: two markers, each at most 20 ids, the one naming the record's dataset written last; a kill between them
  deletes nothing and the next run writes only the ids not yet named; no marker is ever written twice for the same id.
- A marker create failing (401 twice, 403, 5xx beyond backoff, offline) → `Incomplete`, zero deletes, `ERASE_INCOMPLETE` once with
  no content; a read-back that does not parse → `Incomplete`, zero deletes.
- Marker removed mid-run (the fake deletes it): rewritten and re-verified once; a second removal → `Incomplete(MarkerMissing)`.
- `DriveFileDeletion` unchanged (a 404 counts as done); telemetry privacy fixture for every event.
- The step constants: a test asserts the eight names and values and that no production file uses a numeric literal for a step.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
