# Google access, Drive backup and multi-device sync

Linking a Google account gives the person their own dataset. Every local change is published to the hidden Drive
`appDataFolder` as a small immutable change file on top of a compressed base, and every device linked to the account
merges the others' files row by row, with no primary device. The same delivery covers moving guest data into the
account, joining an existing dataset from a second device, several accounts per phone, sign-out to the welcome
screen, and erasure of guest and account data across the phone and Drive. Product rules live in business logic:
[Access, association and backup](../business-logic.md#access-association-and-backup) and
[Change stamps and tombstones](../business-logic.md#change-stamps-and-tombstones). Increment A (sign-in, Drive consent,
onboarding, the Profile account card) shipped earlier.

## Scope

- Guest and Google datasets as separate SQLite files; row model, canonical hash and a pure row-level merge.
- Outbox, change files, compressed bases, verified compaction, Drive client, throttled sync coordinator.
- Association, join, convergence of racing datasets, "backups disappeared" choice (D3), several accounts per device,
  sign-out, guest erasure, Google erasure with a Drive marker and the other devices' reaction.
- Not included: a profile switcher, iOS runtime (iOS stays guest-only and compiles), background scheduling,
  end-to-end encryption, per-year archives, tombstone compaction, resumable upload and Play readiness (backlog).

## Architecture

**Datasets.** `DatasetId` plus a sealed `Dataset`: `Guest` (file `tallybook.db`, unchanged location) or
`Google(id, subject)` (file `tallybook-<id>.db`, opened with `noBackupDirectory(true)` so OS backup never
resurrects it). The owner is the Google subject, never an email. The device DataStore holds one versioned
document with one retained record per account (dataset, `convergedFrom`, guest claim `None | Moved`, erase plan,
`ErasedElsewhere` intent), so one edit changes any of them atomically; a failed read is a failure, never "no
record". `moneda_principal` lives in the dataset (`dataset_preference`); sync bookkeeping tables are unstamped and
written only by `SyncStateStore`. Protected copies and the app's own CSV copies are named or foldered per owner.

**Dataset session.** `DatasetSession` owns everything bound to one open dataset (database, repositories, sync store,
coordinator) as a Koin scope; screens resolve ViewModels through `LocalDatasetScope`. `ActiveDatasetController`
alone opens and closes sessions in two phases (the shell leaves composition, jobs are joined, then the driver
closes). `DatasetTransitions` runs every switch (startup, sign-out, link, association, erasure) on an app-level
scope above the shell, with a blocking screen that screen readers, Back and keyboard focus cannot get behind.

**Onboarding.** `AccountLinkRepository` keeps the account declined at the Drive screen under its own device keys, apart
from the link; only Profile's entry into the flow reads it. `DriveConnectedNotice` holds, in memory, the confirmation
owed to the account connected from onboarding and releases it once that dataset is open with no transition running; it
is queued as shell feedback, which also waits under app-level sheets and dialogs.

**Merge.** Per `(table, id)` the root with the higher `ChangeStamp` wins whole, child rows included; tombstones are
aggregates, so a later edit revives and a later delete removes. `SEED` rows never travel and are excluded from the
canonical hash (system categorias contribute everything but `nombre`). The merge is commutative, associative and
idempotent, and independent of file grouping (property-tested). A cuenta's currency and type are locked once it
exists in a Google dataset. After an apply, repairs restore local invariants with content fully determined by the
merged rows (a referenced deleted cuenta or custom categoria is revived archived or hidden, links to a deleted
etiqueta are removed, duplicate presupuestos keep the higher stamp, the last cuenta is unarchived or revived). The
same name created on two devices stays as two rows by design.

**Publication.** `AFTER INSERT/UPDATE` triggers on every stamped table feed `sync_outbox` inside the writing
transaction. A change file holds the current aggregate of every outbox key; acknowledgement removes a key only if the
row still has the staged stamp. Files are immutable gzip JSON created with pre-generated IDs. `appProperties` carry
`tallybookKind` (`base`, `change` or `erase-marker`), `format`, `formatVersion` (the file contract), `datasetId`,
`node` and `sha256`; a base adds `contentHash`, `manifestSha256` and `sup0`..`sup7` and carries its manifest in the
payload. `formatVersion` versions the file contract; files written by a newer schema or format, or an unknown kind,
pause the device as Update required (no publish, compaction or delete). Uploads are verified by `md5Checksum` plus
size. A stored file is capped just under Drive's 5 MB multipart limit (about 54k movimientos); over it, the status is
Too large and data stays local.

**Compaction.** Triggered after a publish by 50 uncovered changes or their size. It runs only when caught up with an
empty outbox, folds Drive's own bytes into a new base, and requires `canonicalHash(folded)` to equal the local hash
before anything is deleted (one re-list on mismatch, then "Couldn't verify the backup"). It deletes only files named
in the manifest of a base this device uploaded and verified; the previous base survives until the next is verified.
The plan is persisted so a kill resumes or abandons safely.

**Sync cycle and coordinator.** One cycle at a time: owner token check, reconcile a staged upload, list and classify,
erase marker check, apply unapplied files in merge transactions, publish, compact, clean up. The coordinator debounces
table changes 5 s, uploads at most every 5 minutes (Profile's Retry and the ON_STOP flush bypass that), runs on foreground
and on connectivity only when dirty or stale, and never compacts on ON_STOP. Foreground and ON_STOP come from the
process lifecycle through `SessionForegroundRelay`, so a rotation triggers nothing. Persisted pauses block automatic
triggers: Update required, Choice required, Backups missing, Too large, Couldn't verify, Check the date, Drive full.
Clock bounds: a device more than 10 minutes off Google's `Date` header does not publish, own future-stamped rows are
restamped once the clock is right, and a received stamp more than 15 minutes ahead is quarantined and released by a
later listing.
A session opened in the foreground runs a cycle at once, so a new dataset uploads its first base with no edit. A guest
merge into an open dataset keeps the session, so it requests that cycle itself, unless the dataset is paused (a request
clears the pause).

**Association, join, convergence.** Linking moves the guest data into the Google dataset after confirmation; the
guest file stays until a base is verified (`Moved` claim, which blocks sign-out and another account's sign-in).
Datasets created by a race converge into the lower `DatasetId`: the loser merges into the winner and its files are
deleted only through the winner's verified manifest. A lower dataset written by a newer app is held at once: the loser
keeps publishing to its own files and the status is Update required, from an in-memory hold that clears when a
held file disappears or a new base appears (a new change file alone keeps it). A join into a newer-app dataset ends
on "update Tallybook", and a per-account ledger in the device DataStore (dataset, file IDs, schema, build) stops the
offer from looping across launches until the build, the files or the dataset change; opening the offer bypasses it
once, and it is swept to the linked account on every link change and forgotten on sign-out.

**Erasure.** Erasing is online-only and writes the Drive marker first: a persisted local plan (frozen dataset IDs and
the marker ID), the moved guest copy deleted early, the marker created and read back, then deletes (bases first) and
a verified clean listing, local files and the owed sign-out. Nine named checkpoints (`ErasureSteps`) resume from the
plan without a second marker. A pending erase resumes by itself through a serialized `PendingErasureResumer`: visible
("Estamos borrando...") online, silent on the guest while offline, with the completion notice on the account's next
sign-in. Holds on an account's erasure are owned tokens, so a second party cannot lift another's hold. Markers are
never deleted and hide every file of the datasets they name from all listings; stray files of a marked dataset are
swept by whichever device lists next. Another device's marker is recorded by the cycle as the persisted
`ErasedElsewhere` intent and finished by one shared finisher (startup recovery or the transitions): close the
session, open the guest, erase locally, clear the record with the sign-out and notice owed. An unreadable marker
never erases. The migration lock refuses sign-out and another account's sign-in while moved guest data has no
verified backup.

**Debug Sync tools.** Debug builds only: inspector, canonical hash and counts, threshold and delay-at-checkpoint
overrides, poison and marker planting, "Delete poison files" and "Wipe all Drive files". They live in
`core/data/sync/debug`, `feature/synctools` and `di/SyncDebugModule.kt`, and production code reaches them only
through `TallybookDevelopmentTools`, which the platform entry passes or not. The Android release source set passes
none, so shrinking can drop them; iOS compiles them into every build and passes none in release.
`DebugOnlyReferencesTest` and a binding test guard this.

## Observability and privacy

Sync events and breadcrumbs go through the consent-aware error reporting (full list in
[Error reporting](error-reporting.md#backup-and-erasure-signals)); there is no sync backend or local sync log.
Payloads are built only from enums, buckets and small integers: never row content, amounts, names, emails, subjects,
tokens, dataset or file IDs, or the erasing device's name, and the `toString` of every erasure type omits them.
`AndroidGoogleAccessClient` also writes one `Log.i` line under `TallybookAuth` per interactive auth failure
(`op`, `error`, lifecycle `state`, `finishing`, `destroyed` and the `ApiException` `status`); it has no account,
subject, email, display name, token or message text, and it stays in release builds.
Play services reports a lost connection as a cancellation, so a cancelled interactive call while offline is
`Network`, except when `signOut()` cancelled it.

## Verification boundaries

- Host gate on the merged tree: `:shared:testAndroidHostTest` with `-Ptallybook.simSeeds=200
  -Ptallybook.simWorldSeeds=200` ran 4214 tests with 0 failures (sims 200/200), plus detekt, ktfmtCheck,
  `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`, `:shared:compileTestKotlinIosSimulatorArm64` and
  `:shared:assembleAndroidDeviceTest`.
- Device exit on the Xiaomi (POCO F3) and the tablet (NP05J), 2026-12-10: upgrade of a schema-13 guest install, Google
  erase with kills at several checkpoints and the offline resume, the migration lock, the tablet's reaction and its
  notice, the offline return, a new dataset joined with edits flowing both ways, and a corrupt marker. All 25 device
  Compose tests passed. A re-check on the Xiaomi after the final review fixes covered sign-in, sign-out, two erases and
  Back during a held erase.
- Host-tested only: Back on the bare "Estamos borrando..." screen of a resumed erase. A user-started erase keeps its
  busy final dialog on top, which ignores Back, so the overlay handler's real OS path was not reached. If Back
  reached the activity, the persisted plan would resume on the next open and no data is at stake. TalkBack on that
  screen was not checked by hand, by decision; host and device Compose tests cover it.
- Deferred: the iOS physical end-to-end (see the backlog item "iOS physical end-to-end").

## Known limits

- A modal or dialog window already open when a transition starts in the background (a convergence, a resumed
  erase, a whole-copy replace) is outside the blocking overlay and stays up.
- A Retry tap can wait with no visible progress behind a silent resume, then runs.
- Sign-out stays allowed during an offline erase wait (user decision): the erase then waits for that account to sign
  in on this phone again, and until then its Drive backups stay.
- A bad file that appears after the recorded listing of an update-required join is not in the ledger's file set, so the
  entry stands until the next compaction replaces the base.
- The erase's publish-race residual: a file accepted after the last check can stay, hidden from every device, until a
  device of the account lists again.
- Hidden accounts' datasets and unsent edits stay on the phone until that account signs in again or the app's data is
  cleared.

## References

- [Access, association and backup](../business-logic.md#access-association-and-backup) for the product rules.
- [Backlog](../backlog.md): "Sync follow-ups" (tombstones, per-year bases, resumable upload, WorkManager, sync log,
  marker housekeeping) and "iOS physical end-to-end".
- Full historical spec, in git: `git show bf16bdb9:docs/tasks/google-drive-backup/README.md`, with the `stage-1` to
  `stage-4` folders at that commit.
