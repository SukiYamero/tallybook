# Stage 3 / Task 18 — Exceptional whole-copy choice (core)

Blocks: task22, task27. Blocked by: task6, task12, task13.

## Goal

When the dataset is paused because a base cannot be read, or a file belongs to another owner, the person
can compare the complete copies and choose the one to keep, with the other protected first. Nothing is
merged additively across the unreadable boundary and no Drive file is deleted by the choice. The UI is
task22.

## Context

- [README — Drive layout (unreadable files), Dataset session (replaceWith)](../../README.md#dataset-session),
  [Business logic — Exceptional whole-copy choice](../../../../business-logic.md#access-association-and-backup).
  Pauses: `SyncPause.ChoiceRequired` with detail `UnreadableBase` or `OtherOwner` (task13); quarantine
  reasons `Declined`, `WrongOwner` (task1); `SyncLocalStore.replaceWith`;
  `ActiveDatasetController.bumpEpoch()`; `ChangeClock.prepare`; `SyncCodec`; `SyncFileFetcher` (task8);
  the `Declined` handling of the listing analysis (task6).
- **README gap; semantics decided by the product owner** (see [tasks.md](../tasks.md#decisions-recorded-here)):
  the outline says "choose the complete copy to keep, protect the other (a local artifact for this
  device's copy; Drive files of the losing dataset are kept…)". This task fixes the semantics as two
  options over one dataset:
  - **Use Drive's copy**: this phone's copy is protected, then the local rows are replaced by the fold of
    every *readable* file of the dataset (the blocking files are left out and kept on Drive).
  - **Keep this phone's copy**: the local rows stay; the blocking files are declined (kept on Drive,
    ignored from now on) and syncing resumes, merging the readable files as in normal operation and
    publishing a first base if the unreadable one was the only base.
  **Decided:** "Keep this phone's copy" is the primary, default action and "Use Drive's copy" the
  secondary one (task22); neither deletes anything on Drive. The protected copy is the **internal copy
  only**: there is no export gate (the person cannot open it, and the UI says so, task22).

## Behavior

- `core/data/sync/choice/WholeCopyChoice.kt` (dataset-scoped, `Dataset.Google`):
  ```kotlin
  class WholeCopyChoice(...) {
    suspend fun preview(): ChoicePreview                 // read-only
    suspend fun useDriveCopy(): ChoiceResult
    suspend fun keepThisPhone(): ChoiceResult
  }
  data class CopyPreview(val capturedAt: Instant?, val sourceDevice: String?, val counts: AssociationCounts, val currencies: Set<Moneda>)
  data class ChoicePreview(val account: String, val thisPhone: CopyPreview, val drive: CopyPreview?, val blocking: Int)
  sealed interface ChoiceResult { Done; CannotProtect; DriveUnreadable; Failed(retryable) }
  ```
  `account` is the linked email (display only). `thisPhone` is built from `captureBase()` (counts via
  `countsOf`, currencies = the live cuentas' monedas, `capturedAt = now`, `sourceDevice = null`); `drive`
  from the readable fold below: counts, currencies, `capturedAt` = the newest envelope `createdAt`,
  `sourceDevice` = the last four characters of that file's node ("····ab12"; a random installation ID, not
  a name) — `null` when nothing readable exists. A preview never writes.
- **Blocking files** = the `Unreadable`/`Unrecognized` bases listed by ID and the quarantined bases
  (`WrongOwner`, decode failures) of this dataset that raised the pause, re-derived from the current
  listing and quarantine. **Declining** quarantines each of them — a `Recognized` base by ID **and an
  `Unreadable` entry listed by ID** (a base with bad properties has no other handle) — as `Declined`.
- **The fold set of "Use Drive's copy", defined precisely.** After removing every `Declined` file (task6's
  step 0, applied to the listing together with the files being declined now) and every other quarantined
  file: (1) the *current* bases of what remains (bases not superseded by another remaining base; a
  declined base's `supersedes` list is ignored, so the bases it claimed stay current); (2) every remaining
  change not named by a remaining current base's manifest, learned by downloading those bases; protection
  bases are never fetched (a remaining current base contains them). Everything is fetched with
  `SyncFileFetcher`; if no remaining current base exists the fold is the changes alone, and if nothing is
  readable `drive == null`. A readable file that fails to fetch fails the action with `DriveUnreadable`
  (nothing changed).
  (3) the *absorbed* files: listed files of a former dataset this database had applied (a convergence
  left them applied, and their rows are in the local rows), each decoded against its own dataset. An
  absorbed file that cannot be read is declined with the blocking files (counted in the preview, never
  deleted), and the choice completes without it. "Use Drive's copy" then resets the applied set and the
  base manifests to exactly the folded files and what their manifests cover, in the replacing
  transaction, so no file whose rows were replaced stays applied.
- Both actions run through `DatasetTransitions.runTransition(TransitionKind.WholeCopyReplace)` and under
  the coordinator's cycle lock (new `SyncCoordinator.exclusive { }`, which takes the same mutex
  `SyncCycle.run` holds), only while the pause `choice_required` holds (otherwise `Failed`).
- **`useDriveCopy()`**:
  1. `ProtectedCopyStore.save` of this phone's copy: `captureBase()` → a base envelope encoded with
     `SyncCodec` (gzip) and decoded back once as verification, written to
     `<noBackupFilesDir>/protected-copies/<ownerTag>-<datasetId>-<yyyyMMdd'T'HHmmss>.tallybook.gz`,
     where `ownerTag` is the first 16 lowercase hex characters of `SHA-256(UTF-8 subject)` of the
     dataset's owner (so a copy stays attributable to its account after the dataset converges or its
     record is cleared; the tag is a hash, never the subject itself); names parse with
     `^([0-9a-f]{16})-(.+)-(\d{8}T\d{6})\.tallybook\.gz$`
     (`interface ProtectedCopyStore { save(owner: Dataset.Google, …); list(): List<ProtectedCopy> }`
     in commonMain, `ProtectedCopy(ownerTag, datasetId, timestamp)`; stage 4 adds `deleteFor(subject)`
     and `hasAny(subject)`; Android writes under
     `noBackupFilesDir` so Auto Backup never copies it; iOS returns a failure, it stays guest-only). A copy
     that does not encode (too large) or a failed write returns `CannotProtect` and **nothing else
     changes**. There is deliberately no bulk delete (a stray call would wipe the only copy of replaced rows); stage-4 erasure deletes per owner with `deleteFor(subject)` (the files hold the
     person's data, nothing else deletes them, and the person cannot open or remove them);
  2. fetch and fold the set above;
  3. one `SyncLocalStore.replaceWith(folded)` transaction that also records the folded files as applied
     with their bases' manifests, declines the blocking files, sets `lastKnownBases` to the remaining
     current bases and clears the pause and the outbox (`replaceWith` already clears it);
  4. `ChangeClock.prepare` above the stored maximum, then `datasets.bumpEpoch()` (a new shell: drafts and
     Undo of the old copy are gone).
- **`keepThisPhone`**: in one transaction decline every blocking file and clear the pause; nothing is
  replaced and no epoch bump; the next cycle publishes what is dirty (a first base when the declined base
  was the only one, its manifest naming only applied files).
- Drive is never written to by either action; the unreadable files stay. `Declined` files are skipped by
  listing analysis, manifests and cleanup (task6), so they never block compaction and are never deleted. A
  later unreadable base pauses again.
- Registry lines (orchestrator): `ProtectedCopyStore` binding (Android actual in `androidMain`),
  `WholeCopyChoice` in the dataset scope, `DataOperation.SYNC_CHOICE`.

Tests (androidHostTest, file-backed; Android file test for the store): preview of a dataset with one
unreadable base and readable changes (both copies' counts and currencies; `drive == null` when nothing is
readable); **a declined base `U` listing `b1` in its `supersedes`: the fold includes `b1`** (the review's
data-loss case), and the same with `U` declined as an `Unreadable` entry listed by ID; `useDriveCopy`:
the protected file decodes to
exactly the local rows, then the local rows equal the fold, the unreadable base is `Declined` and still on
Drive, the clock is above the stored maximum, the epoch changed, a later cycle neither republishes the
replaced rows nor re-pauses; an unencodable local copy returns `CannotProtect` and changes nothing; a
failing write likewise; the saved file name carries the owner tag of the dataset's subject and `list()`
parses it back (owner tag, dataset ID, timestamp), and a name that does not parse is listed as unknown, never
deleted by name; `keepThisPhone`: rows unchanged,
pause cleared, the next cycle publishes a first base (declined base only) whose manifest names only applied
files, and compaction is not blocked by the declined file; wrong-owner variant; both actions refuse without
the pause; a kill between the protected write and the replace leaves the pause and the local rows intact
(the copy file may remain: harmless); no tag, log or exception carries an email, node or file id.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
No device-visible change until task22.
