# Stage 4 / Task 22 — Cycle: marker check before the analysis, one post-upload re-list, stray sweep, `MarkersOnly`

Blocks: task29. Blocked by: task21. Redesign: [erasure-redesign.md](../erasure-redesign.md) sections 3 and 8.

## Goal

A sync cycle that lists a marker naming its own dataset stops before it applies, converges, publishes or compacts anything, asks for the local erase through the sink, and removes the files of erased datasets it can see. A cycle never uploads into an erased dataset without noticing it
right after. No marker exists on Drive until task25, so nothing is reachable by the person yet.

## Context

- `CycleChecks.listing(mode)` (ready state → token → reconcile → list → release future stamps → clock), `SyncCycle.execute`, `CycleApply` (the 404 re-list), `CycleMaintenance` (fresh listing, cleanup), `SyncCompactor.list`, `CompactionCleanup` (its listing is read as `(settle as? Step.Ok)?.value`,
  which turns a stop into `null`), `CyclePublisher.upload` (and `publishPrepared`, which compaction's base also goes through), `CycleContext`, `SyncTriggers` (`HELD_UNTIL_REQUESTED = {CouldNotVerify, TooLarge}` skip foreground), `SyncCoordinator`, `SyncPolicy` (`listed()`, `toStatus`), `SyncReport` (`toOutcome`), Profile's backup status text, `ListingInspector.confirmBasesMissing`
  (D3), `guestErase.cycleCompleted()`.
- Task21's hidden `Listing` and `ErasureView`; task19's `ErasedElsewhereSink` and telemetry symbols. The sink's real implementation is task23: this task binds `ErasedElsewhereSink.None` and tests with a recording fake. A cycle can never perform the erase (closing the session joins the cycle); it only signals.

## Behavior

- `SyncStatus.ErasedElsewhere` (+ `SyncOutcome.ERASED_ELSEWHERE`; its `when` branches in `SyncPolicy.listed()` (true), `toOutcome`, and Profile's status text, a short neutral line, es "Actualizando tus datos." in `sync_strings.xml`, four locales, **PROPOSED**; it is visible only for the seconds before the reaction).
- One function `CycleContext.listing(drive): Step<Listing>` used by **all five** sites (`CycleChecks.list`, the `CycleApply` 404 re-list, `CycleMaintenance`, `SyncCompactor`, `CompactionCleanup`). It calls `drive.listing()` and then, in this order: (1) **own dataset named** (`erasure.names(drive.owner.id)`): sweep the strays, call
  `sink.requested(drive.owner, erasure.erasedIds, erasure.deviceFor(drive.owner.id))`, return `Step.Stop(SyncStatus.ErasedElsewhere)`; no pause is persisted; (2) otherwise sweep and return the hidden listing. The stop is **before** `releaseFutureStamps`, the clock check, `ListingInspector.inspect`, apply, publish and
  compaction, in every `CycleMode`, and before D3's `confirmBasesMissing`.
- **Every site propagates the stop.** `CompactionCleanup` and `CycleMaintenance` stop converting a `Step.Stop` into `null` or ignoring it: the cycle's final status is `ErasedElsewhere`, and nothing is deleted by the cleanup after it. A test per site.
- **Stray sweep** (`StraySweeper`, best effort): at most 20 deletes per cycle through `drive.call { delete }`, strays ordered bases first, a 404 is done, a failure is ignored (retried next cycle) and never changes the status. The authority is a readable marker alone. It deletes **only files whose `datasetId` is named by a readable
  marker**: never a marker (of any version, readable or not), never a file with no `tallybookKind` (not in any listing), never an access-check file (`DriveErasure`'s job), never a file that names no dataset. `ERASE_STRAY_REMOVED` with `count.files` once per sweep that deleted at least one.
- **One post-upload re-list** in `CyclePublisher.upload`, after the upload is acknowledged (compaction's base is covered because it goes through `publishPrepared`): `CycleContext.listing(drive)` again. If the own dataset is now named, the just-uploaded file's ID is deleted too (by ID, ignoring a failure), the sweep runs, the sink is called and the cycle ends `ErasedElsewhere`. A listing that fails does not
  undo the acknowledged upload (the existing failure status; the next cycle checks). One extra list request per upload: the cycle's request budget test becomes list, generateIds, create, list, at most one delete.
- **`CycleMode.MarkersOnly` (review I8)**: lists through `CycleContext.listing`, and **nothing else**: when a marker matches it stops as above; when none matches it returns the **persisted pause status unchanged** (`TooLarge`/`CouldNotVerify`); it sets no `clearsPause`, skips `retryQuarantined` and the stamp repair, writes no sync state and does not call `guestErase.cycleCompleted()`. `SyncTriggers.onForegrounded` runs it,
  throttled to once per 5 minutes (`LISTING_FRESH`), for a dataset paused with `CouldNotVerify` or `TooLarge`; other triggers and pauses are unchanged; `CycleMode.rank()` places it lowest.
- `SyncCycleHarness` gets real marker behavior in its fake remote (this task owns it); every other fake keeps the task19 stub.

## Tests (failing first; real `SyncCycle` over file-backed datasets and the harness fake)

- **Marker before analysis**: own dataset X erased (marker + deleted bases) → `ErasedElsewhere`, the sink called once with the owner, the named ids and the device, zero apply, create or compaction, no pause persisted; in all four modes.
- **No resurrection**: X's marker plus a lower-ID dataset Y and a higher-ID dataset Y′ on Drive → no `ConvergeTo`, no download of Y, the same stop.
- **D3 stays for vanishing**: bases deleted with no marker → two cycles then `BackupsMissing`; the same listing plus a marker naming the dataset → `ErasedElsewhere` on the first cycle, never `BackupsMissing`; a corrupt marker plus no bases → `BackupsMissing` and the unreadable-marker event.
- **Publish race, both orders** (a suspended create): (a) B lists with no marker, the erasing side writes the marker and deletes everything, B's create is accepted, B's post-upload re-list sees the marker → B deletes its own file, Drive ends with markers only, the sink is called; (b) the marker lands after B's re-list → the stray is hidden and
  deleted by B's next cycle; (c) **the residual**: B killed right after the create: the stray stays, hidden from every consumer, and a third device's first listing deletes it (`ERASE_STRAY_REMOVED` once).
- **Sweep rules**: a Moneta-style file (no `tallybookKind`) and an access-check file of the same account both survive a sweep; a marker survives, including an `Unrecognized` newer-format marker (an older build never deletes it); an unreadable base and an unrecognized file **with a datasetId named by a marker** are swept; one that names no dataset is not; at most 20 deletes, bases first; a failing delete does not change
  the status; a device whose own dataset is another one sweeps the old strays.
- **Propagation**: `CompactionCleanup`, `CycleMaintenance` and `SyncCompactor` each return the `ErasedElsewhere` stop and delete nothing after it.
- **`MarkersOnly`**: with a dataset paused `TooLarge` and then `CouldNotVerify`, foreground runs it once per 5 minutes (fake clock): no marker → the status stays the pause, the pause is not cleared, no state row changes (assert the sync tables identical), `retryQuarantined` and the stamp repair are not called, `cycleCompleted` is not called, nothing is uploaded; a marker → the stop.
- Telemetry privacy fixture for every event and breadcrumb this task raises (no id, device name, email, subject, file id). The existing cycle, coordinator and compaction tests and the single-device simulation at 20 seeds stay green with the updated request budget.

## Checks

Full host suite, the single-device simulation at 20 seeds, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
