# Stage 3 / Task 13 — Apply other devices' files in the sync cycle

Blocks: task16, task17, task18, task19, task23. Blocked by: task6, task9, task11.

## Goal

Replace stage 2's `NotYetMergeable` pause with the real step: after the listing is analyzed, the cycle
applies every unapplied file of the dataset, then publishes and compacts on top of what it holds. A
joined or second device now converges with the others; a single device behaves exactly as before.

## Context

- [README — Sync cycle](../../README.md#sync-cycle) step 4, and
  [tasks.md — Multi-writer rules](../tasks.md#multi-writer-rules).
- Pieces: `SyncApplier` (task11), `analyze`/`Ready.toApply` (task6), `SyncState.hasBase` (task9),
  `SyncCycle`, `CycleChecks`, `ListingInspector`, `PublicationPreparer`, `CycleMaintenance`,
  `SyncTriggers`, `SyncCoordinator`.

## Behavior

- `core/data/sync/CycleApply.kt` runs the applier inside the cycle (`context.step = APPLY`):
  `SyncCycle.execute` becomes listing → inspect → **apply** → publish → maintain. Loop of at most 3
  rounds: nothing to apply → continue; no server time on the listing → skip (no bound can be computed;
  see the publisher rule below); `Applied`/`NothingToApply` → re-decide from the same listing
  (`inspector.decide`) so the publisher and compaction see the new applied set; `Relist` → a short delay
  (the compactor's re-list delay), list again, inspect again; on the third `Relist` for files that
  `metadata(id)` still finds missing, treat those as vanished for this cycle (`withoutVanished`, as stage
  2's lag fix) and continue; anything still unapplied ends the cycle as `Pending` (retried by the next
  trigger). `Paused` → `context.pause(...)` and the matching status (`UpdateRequired` /
  `ChoiceRequired`); `DriveFailure` → `context.settle`; `LocalFailure` →
  `Failed("local_storage", retryable = true)`.
- **A first base is never published while files are unapplied.** `PublicationPreparer.prepare` returns
  `NothingToPublish` for `NeedsFirstBase` whenever its `toApply` is not empty, in every mode (not only
  `PublishOnly`): with a missing `Date` the apply is skipped, and a first base built then would not claim
  the unapplied files (task6 keeps the manifest applied-only) but its content would still be missing them,
  so other devices could mark them covered, and a later compaction could delete them. Changes (`Ready`)
  publish regardless of unapplied foreign files: merge is commutative.
- Modes: `Full` and `CheckOnly` (foreground and throttled triggers) apply; `PublishOnly` (ON_STOP)
  does not. Update `CycleMode` and `SyncCycle` KDoc ("CheckOnly: lists, analyzes and applies; it
  publishes nothing").
- `ListingInspector`: remove task6's `NotYetMergeable` shim and the `withoutVanished` call that fed it
  (its probe moves into `CycleApply`). `ConvergeTo(winner)` → `ConvergenceCheck.requested(winner)` (new
  `fun interface ConvergenceCheck { fun requested(winner: DatasetId); companion object { val None } }` in
  `core/data/sync/`, bound to `None` until task19) and the cycle ends as `Converging` with **no pause
  persisted** (the dataset stays eligible; each cycle asks again and the consumer conflates). A
  convergence that keeps failing is not silent: task19 surfaces its failure through the transition host
  and a repeated-failure event, so `Converging` here only means "a convergence is requested" and Profile says so.
- **`hasBase` in the stage-2 checks** (task9 defined it): `SyncSnapshot.dirty`, `SyncCycle.finalStatus`
  and `initialStatus` use `!hasBase` where they used `verifiedBaseFileId == null`;
  `SyncTriggers.onBackgrounded`'s 60-second flush hold uses `state.hasBase` instead of
  `verifiedBaseFileId != null` (a joined device that has published its change file is in the same
  situation as one that published a base). `verifiedBaseFileId` stays for `CompactionCleanup`.
- **Future-stamp release lives in `CycleChecks.listing`**: right after `list()` and before the analysis, when
  the listing has a server time, call `stateStore.releaseFutureStamps(StampBound.limit(serverTime).
  toEpochMilliseconds())` (no server time: skip). Placing it there, not in the applier, is what makes the
  retry work for a lone quarantined change (nothing would be left to apply) and for a quarantined base
  (task6 treats it as pending, but it would otherwise keep being excluded). The released files are then in
  `toApply` of the same cycle's analysis.
- Back up now (`SyncCoordinator.request`, the `clearPause` path) also clears every quarantine entry
  except `Declined` (`SyncStateStore.clearQuarantine`), so an unreadable file is fetched once more;
  foreground does not clear them, but every cycle, foreground included, releases the expired `FutureStamp`
  entries as above.
- **A pending convergence has its own status.** `SyncStatus.Converging` (in `SyncTypes.kt`), outcome code
  `SyncOutcome.CONVERGING("converging")` and its `toOutcome()` branch (`SyncReport.kt`; task1 owns these
  files only until this task, which adds the entry), returned instead of plain `Pending` when the cycle
  ended on `ConvergeTo`. It is not persisted (the next cycle re-derives it), `SyncStatus.listed()` counts it
  as a successful listing, and it does not trigger the guest-erase check. Profile: `BackupMessage.CONVERGING`
  (no attention, no actions) with the string `profile_backup_converging` in `onboarding_strings.xml`, four
  locales (es base "Uniendo tus datos con los de tu cuenta…"), and the singleton table and its test walk it.
  Task19 ends the status by closing the session.
- Registry/DI (orchestrator applies): `SyncModule.kt` binds `SyncFileFetcher`, `SyncApplier`, `CycleApply`
  (with `SyncRepairs::run`) and passes `ConvergenceCheck.None`; `DataOperation.SYNC_APPLY` (write).
- New `SyncCheckpoint`s need no work here (task1 added them; task11 reaches them).

Tests (androidHostTest, file-backed DB, fake remote with the `ForeignWriter` fixture): a foreign change
applied once and never downloaded again; a foreign base with covered changes (right request counts and
`uncoveredChanges` afterwards); a 404 → re-list → the file's content arrives through the new base; a ghost
that stays listed → vanished after the third round, `Pending` only if something remains; an unreadable
change is quarantined, the rest applies, no compaction is planned, Back up now retries it; an unreadable or
wrong-owner current base → `ChoiceRequired` pause with the detail; a newer-format file → `UpdateRequired`;
**the future-stamp release, two cycle-level cases** — (1) a lone `FutureStamp`-quarantined *change* (nothing
else to apply): a foreground cycle before `stamp − tolerance` leaves it quarantined, one after virtual time
has passed it releases it in `CycleChecks.listing` and applies it in the same cycle; (2) a
`FutureStamp`-quarantined *base*: the cycle does **not** pause (`ChoiceRequired` never appears), the other
files apply, compaction is blocked, and the next foreground after the time passes applies the base; a
change above the bound is quarantined with its maximum stamp and the clock does not move; the release is
skipped when the listing has no server time; `CheckOnly` applies and publishes nothing, `PublishOnly` neither applies nor uploads
a first base; **a missing `Date` with foreign changes and no base: the apply is skipped, no first base is
uploaded (zero creates), changes of the device itself still publish when a base exists**; a local
unpublished edit that loses publishes nothing; a repair (cuenta revived) is published by the same cycle
and the following compaction's fresh listing contains it; a local write during a suspended download stays
dirty and publishes next; a joined-style database (no own base, bases listed) reports `UpToDate` after its
change is acknowledged and its ON_STOP flush hold applies after a publish; D3 "back up again" after
foreign files were applied uploads a first base whose manifest names only applied files and whose content
hash equals the local hash; `ConvergeTo` asks the check once per cycle, ends `Converging`, no publish, no pause, and Profile shows the
"Uniendo tus datos" line (string present in all four locales, singleton table walks it); a normal
single-device cycle still costs list, generateIds, create (≤ 3 calls); the stage-2 cycle, compactor and
simulation tests still pass with the shim gone.

## Checks

Full host suite, detekt, ktfmtCheck, the simulation (`-Ptallybook.simSeeds=20`),
`:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Xiaomi (single device) smoke: cold launch
runs one cycle ending `up_to_date`; an edit publishes; nothing is downloaded (request count in the Sync
tools log) because no foreign file exists.
