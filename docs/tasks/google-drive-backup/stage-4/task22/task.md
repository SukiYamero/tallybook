# Stage 4 / Task 22 — Cycle: marker check before the analysis, post-upload re-list, stray sweep, `MarkersOnly`

Blocks: task29. Blocked by: task21. Redesign: [erasure-redesign.md](../erasure-redesign.md#3-where-every-device-checks), [section 8](../erasure-redesign.md#8-the-publish-race-what-can-and-cannot-be-guaranteed).

## Goal

A sync cycle that lists a marker naming its own dataset stops before it applies, converges, publishes or compacts anything,
asks for the local erase, and removes the files of erased datasets it can see. A cycle never uploads into an erased dataset
without noticing it right after. No marker exists on Drive until task24, so nothing is reachable by the person yet.

## Context

- `CycleChecks.listing(mode)` (ready state → token → reconcile → list → release future stamps → clock), `SyncCycle.execute`,
  `CycleApply` (the 404 re-list), `CycleMaintenance` (fresh listing, cleanup), `SyncCompactor.list`,
  `CompactionCleanup`, `CyclePublisher`, `CompactionUpload`, `CycleContext`, `SyncTriggers` (`HELD_UNTIL_REQUESTED = {CouldNotVerify,
  TooLarge}` skip foreground), `SyncCoordinator`, `SyncPolicy` (`listed()`, `toStatus`), `SyncReport` (`toOutcome`), Profile's
  backup status text, `ListingInspector.confirmBasesMissing` (D3).
- Task21's hidden `Listing` and `ErasureView`; task19's `ErasedElsewhereSink` and telemetry symbols. The sink has no real
  implementation until task23: this task binds `ErasedElsewhereSink.None` and tests with a recording fake.
- Closing the session joins the cycle, so a cycle can never perform the erase; it only signals.

## Behavior

- `SyncStatus.ErasedElsewhere` (+ `SyncOutcome.ERASED_ELSEWHERE`, its `when` branches in `SyncPolicy.listed()` (true),
  `toOutcome`, and Profile's status text: a short neutral "Actualizando tus datos." string, es proposed, all four locales; it is
  shown only for the seconds before the reaction's progress screen).
- One function `CycleContext.listing(drive): Step<Listing>` used by **all five** listing sites (`CycleChecks.list`, the
  `CycleApply` 404 re-list, `CycleMaintenance`, `SyncCompactor`, `CompactionCleanup`). It calls `drive.listing()`, then, in this order:
  1. **Own dataset named** (`erasure.names(drive.owner.id)`): sweep the strays (below), call
     `sink.requested(drive.owner, erasure.deviceFor(drive.owner.id))` and return `Step.Stop(SyncStatus.ErasedElsewhere)`. The cycle
     persists no pause (a pause would survive the reaction); the next cycle lists the marker again.
  2. Otherwise **sweep** the strays and return the hidden listing.
  The stop happens **before** `releaseFutureStamps`, the clock check, `ListingInspector.inspect`, apply, publish and compaction, in
  every `CycleMode` (`Full`, `PublishOnly`, `CheckOnly`, `MarkersOnly`). It is also before D3's `confirmBasesMissing`, which is the
  whole distinction between "erased" and "vanished": D3 is reached only on a listing with no marker naming the dataset.
- **Stray sweep** (`StraySweeper`, best effort): at most 20 deletes per cycle through `drive.call { delete }`, strays ordered
  bases first, a 404 counts as done, a failure is ignored (the next cycle retries) and never changes the cycle's status. The
  authority is the marker alone (readable, from the owner-verified listing); nothing is recorded locally. Raises
  `ERASE_STRAY_REMOVED` with `count.files` = deleted, once per sweep that deleted at least one. A sweep never runs for a dataset
  the marker does not name, and never deletes a marker or a file that names no dataset.
- **Post-upload re-list**, in `CyclePublisher` after the upload is acknowledged and in `CompactionUpload` after its base is
  acknowledged: `CycleContext.listing(drive)` again. If the own dataset is now named, the just-uploaded file's ID is deleted too
  (by ID, ignoring a failure), the sweep runs, the sink is called and the cycle ends `ErasedElsewhere`. A listing that fails
  here does not undo the acknowledged upload: the status is the existing failure status, the next cycle checks. One extra list
  request per upload and per compaction base; the normal budget of the cycle test is updated (list, generateIds, create, list,
  at most one delete).
- `CycleMode.MarkersOnly`: list through `CycleContext.listing`, stop (or return the status the listing gives) and do nothing
  else: no reconcile of a staged upload beyond what `CycleChecks` does before the list, no apply, no publish, no compaction,
  no clock repair. `SyncTriggers.onForegrounded` runs it, throttled to once per 5 minutes (`LISTING_FRESH`), for a dataset
  paused with `CouldNotVerify` or `TooLarge`; their other triggers are unchanged. `CycleMode.rank()` places it lowest.
- `ListingInspector.confirmBasesMissing` is unchanged, but a test pins the order: a listing that names the dataset never reaches it.

## Tests (failing first; real `SyncCycle` over file-backed datasets and `MockEngine`/`FakeDrive`)

- **Marker before analysis**: own dataset X erased (marker + deleted bases) → status `ErasedElsewhere`, the sink called once with
  `(owner, device)`, zero apply, zero create, zero compaction, no pause persisted; in all four modes.
- **No resurrection**: X's marker plus a lower-ID dataset Y and a higher-ID dataset Y' on Drive → no `ConvergeTo`, no download of
  Y, the same stop.
- **D3 stays for a vanishing**: bases deleted with **no** marker → two cycles then `BackupsMissing`, as before; the same listing
  plus a marker for the dataset → `ErasedElsewhere` on the first cycle, never `BackupsMissing`; a corrupt marker plus no bases →
  `BackupsMissing` (the fallback) and the unreadable-marker event.
- **Publish race, both orders** (a suspended create): (a) B lists with no marker, E writes the marker and deletes everything, B's
  create is accepted, then B's post-upload re-list sees the marker → B deletes its own file, Drive ends with markers only, the
  sink is called; (b) the marker is written after B's re-list: B's file stays until B's next cycle, whose listing hides and
  deletes it; (c) **the residual**: B killed right after its create (`KillPlan` + restart is not run): the stray stays, hidden
  from every consumer, and a third device's first listing deletes it (`ERASE_STRAY_REMOVED` once).
- Stray sweep: strays of a marked id are deleted bases first, at most 20 per cycle, a failing delete does not change the
  status, a 404 is done; a device whose own dataset is another one sweeps the old strays; the sweep never touches a file of an
  unmarked id, a file naming no dataset, or a marker.
- Compaction: a marker appearing between the compactor's fresh listing and its base upload → the base is deleted after the re-list
  and the cleanup set is not run; before the upload → the compaction stops at the listing.
- `MarkersOnly`: foreground on a dataset paused `TooLarge` or `CouldNotVerify` runs it once per 5 minutes (a fake clock); other
  triggers and pauses unchanged; it publishes nothing.
- Telemetry privacy fixture for every event and breadcrumb this task raises (no id, device name, email, subject, file id).
- The existing cycle, coordinator and compaction tests and the single-device simulation at 20 seeds stay green with the
  updated request budget.

## Checks

Full host suite, the single-device simulation at 20 seeds, detekt, ktfmtCheck, `:androidApp:assembleDebug`,
`:shared:compileKotlinIosArm64`.
