# Stage 4 / Task 4 — Retained-data protection

Blocks: task8, task16. Blocked by: stage 3.

## Goal

One pure rule says whether the retained Google dataset's data is protected by a verified backup, with the
reason when it is not, so account replacement and the removal warnings never guess.

## Context

- Account replacement is "allowed only when A's data is protected by a verified backup". At that moment
  the person is signed in as B or signed out, so **no Drive call as A is possible** (B's token cannot read
  A's `appDataFolder`, and A's silent token is gone after sign-out). Protection therefore is evidence
  persisted in the dataset's own `sync_state` and outbox at its last contact with Drive, not a live check.
  It never needs the network, so offline changes nothing about the decision (B's sign-in and association
  inspection need it separately).
- Every acknowledged upload already passed the integrity chain (stage-2 task15: `md5Checksum` + size, or
  `sha256Checksum` + size, or download + SHA-256). The canonical hash is compared only inside a compaction
  (stage-2 task17) and is not persisted, so "matching captured hash" is **not** part of the rule: equality
  of local and remote content is exactly what an empty outbox plus acknowledged uploads asserts.
- `SyncState` (`association`, `verifiedBaseFileId`, `lastKnownBases`, `missingStreak`, `staged`, `pause`,
  `lastPublishAt`) and stage 3's `SyncState.hasBase` (a base is listed or this device uploaded one; it is
  the property the cycle uses for "dirty"), `SyncStateStore.snapshot()`/`readTransaction`,
  `GuestEraser.backsUp` and `readGoogle` (the same shape of check and the rule for a closing session).

## Behavior

- `core/data/dataset/RetainedProtection.kt`:
  ```kotlin
  sealed interface Protection {
    data class Protected(val lastBackupAt: Instant?) : Protection  // the dataset's lastPublishAt, null when unknown
    data class Unprotected(val reason: UnprotectedReason, val pause: SyncPause? = null) : Protection
    data object Absent : Protection  // the record's file is gone: nothing local to lose
    data class Unreadable(val error: DataError) : Protection  // never treated as protected
  }
  enum class UnprotectedReason { NotAssociated, OtherOwner, NoBase, UnsentChanges, UploadInProgress, BackupsMissing, Paused }
  ```
  `pause` is set only for `Paused` (an enum, reportable); task7 adds the `ErasePending` reason when the marker
  exists.
- Pure core `assess(state: SyncState?, outboxSize: Int, owner: Dataset.Google): Protection`, protected only
  when **all** hold, evaluated on one consistent read (`readTransaction { current() to outboxSize() }`):
  1. `state != null` and `state.ownerSubject == owner.subject` (else `OtherOwner`, or `NotAssociated` for a
     missing row);
  2. `state.association == Ready` (`Building` → `NotAssociated`);
  3. `state.hasBase` — **reuse stage 3's property**, do not re-derive it (a joined device that never
     uploaded a base passes through `lastKnownBases`); otherwise `NoBase`;
  4. `state.missingStreak == 0`: a first confirmation that the known bases are gone (the D3 detector's
     streak, before it becomes a pause) already means Drive no longer demonstrably holds the data →
     `Unprotected(BackupsMissing)`;
  5. `staged == null` (an upload in flight or unreconciled → `UploadInProgress`);
  6. `outboxSize == 0` (every local write acknowledged → `UnsentChanges`);
  7. `pause == null` (any pause, including `BackupsMissing`, `CouldNotVerify`, `ChoiceRequired`,
     `UpdateRequired`, `TooLarge`, `CheckDate`, `DriveFull`, means Drive does not demonstrably hold the data
     → `Unprotected(Paused, pause)`; a `BackupsMissing` pause maps to the `BackupsMissing` reason).
  A recorded `failure` streak does not matter: acknowledged data stays acknowledged.
- Reader `RetainedProtectionReader.protectionOf(record)` (internal, in `core/data/dataset`): reads from the
  open session's database when the record's dataset is the open one, else through
  `AssociationStorage.withDatabase` (a private short-lived driver); a missing file is `Absent` (checked
  through `storage.exists`, never creating it); **a Closing session is `Unreadable`** (never read a dataset
  that is being closed; the caller's Retry reads again), as `GuestEraser.readGoogle` answers `null` there;
  any exception other than cancellation is `Unreadable`. Binding line for the orchestrator.
- The presented date is `lastPublishAt`. Copy (tasks 15 and 17) says "se respaldaron el {fecha}", never
  "siguen respaldados": Drive may have changed after that contact (for example the person deleted
  Tallybook's hidden data from Drive settings while signed out), and an offline phone cannot know. When
  `lastBackupAt` is null the copy omits the date ("se respaldaron en el Drive de esa cuenta") and still
  never claims they remain there. This residual risk is accepted and documented in task19, because the
  alternative (never allowing replacement) contradicts the product rule.

## Tests

- `assess` table: one case per condition above failing alone, plus fully clean → `Protected(lastBackupAt)`;
  `building` with a base; `ready` with a base but outbox 1; `missingStreak == 1` with no pause →
  `Unprotected(BackupsMissing)`; a staged file; each `SyncPause` (with the `pause` field); owner mismatch;
  absent state row; `lastKnownBases` non-empty with `verifiedBaseFileId == null` (joined device) is
  protected; both empty is `NoBase`; null `lastPublishAt` → `Protected(null)`.
- Reader (real file-backed dataset): open-session path and private-driver path agree; missing file →
  `Absent` and the file is not created; a corrupt file → `Unreadable`; a Closing session → `Unreadable`; a
  write racing the read is either fully before or fully after (one transaction).
- No network seam is touched: the reader is constructed without a remote or a network monitor.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
