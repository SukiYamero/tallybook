# Stage 4 / Task 21 — `OwnerDrive.listing()`: datasets a marker names are absent everywhere

Blocks: task22, task24. Blocked by: task19. Redesign: [erasure-redesign.md](../erasure-redesign.md#2-one-listing-function-hidden-ids).

## Goal

Every consumer of a Drive listing except the erasure and the debug tools sees a listing from which the erase markers and every
file of a dataset a marker names have been removed, so a marked dataset is never joined, offered, converged into, compacted or
reported as another dataset's files. The hidden part stays available to the callers that act on it (task22, task24). No marker
is written yet, so no behavior changes for the person.

## Context

- Call sites of `drive.call { list(it) }` / `listOrThrow`: `CycleChecks`, `CycleApply`, `CycleMaintenance`, `SyncCompactor`,
  `CompactionCleanup`, `PrivateDriveApply`, `AssociationInspector.joinTargetOf`, `DatasetJoin.requireTarget`, `DriveCopyReader`,
  `GoogleAccountErasure.refusalBeforeAnything`, `DriveErasure`, `debug/PoisonFiles`, `debug/DriveWipe`,
  `debug/SyncToolsBackend`. `Listing(files, serverTime)` in `SyncRemote.kt`.
- Task19's `SyncFile.EraseMarker`, `UnreadableMarker`, `ERASE_MARKER_UNREADABLE`.
- The hazard this prevents: `analyze` can answer `ConvergeTo(lowerDataset)`; a device with an erased dataset and a newer
  dataset of lower ID on Drive would merge its erased data into it.

## Behavior

- `Listing` gains `erasure: ErasureView = ErasureView.Empty`:
  `ErasureView(markers: List<SyncFile.EraseMarker>, strays: List<SyncFile.Recognized>, unreadableMarkers: List<SyncFile.UnreadableMarker>)`
  with `erasedIds: Set<DatasetId>` (the union of the readable markers' ids) and `fun names(id: DatasetId): Boolean`,
  `fun deviceFor(id): String?` (the device of the marker naming `id` with the highest `erasedAt`, ties by smallest file ID).
  `toString` omits ids and device names.
- A pure `fun Listing.hidingErased(): Listing` in `core/model/sync`: `files` loses every marker variant and every `Recognized`
  file whose `datasetId` is in `erasedIds`; those go to `erasure.strays`. A file that names no dataset is never hidden. With no
  marker it returns the same listing.
- `SyncRemote.list` is renamed `listRaw` (still returning markers inside `files`). `OwnerDrive` gains
  `suspend fun listing(): DriveCall<Listing>` = `call { listRaw(it) }` mapped through `hidingErased`, and
  `suspend fun listingRaw(): DriveCall<Listing>`. Every call site listed above except `DriveErasure`, the debug tools and the
  new function switches to `listing()`. `GoogleAccountErasure.refusalBeforeAnything` keeps using a raw listing (task25
  reads it). The three callers of `listRaw` are `OwnerDrive`, `DriveErasure` and the debug tools; a source-scan test pins it.
- **Unreadable markers**: whenever a `listing()` result contains unreadable markers, `OwnerDrive` reports
  `ERASE_MARKER_UNREADABLE` through `SyncTelemetry` (reason code `MARKER_INVALID`, `count.markers` = how many), at most once per
  process per owner (the existing per-process dedupe of the reporter). The listing is otherwise unaffected: no pause, no
  hiding.
- `joinTarget` receives the hidden listing, so a listing of only markers and strays is `JoinTarget.Empty`.
  `AssociationInspector`, `DatasetJoin.requireTarget` (`TargetChanged` when the target became marked), `PrivateDriveApply` and
  `DriveCopyReader` need no further logic.
- Debug tools (`PoisonFiles`, `SyncToolsBackend`): a new action "Plant erase marker" with two variants, **valid** (names a
  dataset ID typed or picked from the listing) and **corrupt** (a marker with `idCount` of `99`), both created through
  `createEraseMarker`/raw properties and tagged `tallybookDebugPoison` so "remove planted files" deletes them. `DriveWipe`
  uses the raw listing and deletes markers too (the one place that does).

## Tests (failing first)

- `hidingErased`: no marker → identical; a marker hides exactly its ids' files (every kind: base, change, a protection base,
  a superseded base) and itself; files of other ids, files naming no dataset and access-checks stay; two markers; a corrupt
  marker hides nothing and is counted; strays are returned in `erasure`.
- **Join and association**: Drive holds a marker for X and X's files → `joinTarget` is `Empty`, `AssociationInspector` offers
  the seeds-only/new-dataset path, never `Join(X)`; Drive holds the marker for X and the files of a new dataset Y → the target
  is Y (**both** orders, Y lower and higher than X); a target that becomes marked between the inspection and `requireTarget`
  gives `TargetChanged`.
- Convergence: a device whose own dataset is X and whose listing holds X's marker and a lower-ID dataset Y never gets
  `ConvergeTo(Y)` from `ListingInspector` (the cycle-level stop is task22; this test is at the inspector with the hidden
  listing: Y is the only dataset, so there is nothing to converge to).
- A corrupt marker: the event is raised once for two listings, carries only the reason code and a count (privacy fixture), and
  nothing is paused or hidden.
- The source scan: no production file other than `OwnerDrive`, `DriveErasure` and the debug package references `listRaw`.
- Debug plant: both variants create the properties task19 defines; "remove planted files" deletes them; `DriveWipe` deletes
  markers.
- Existing stage-2 and stage-3 tests and the simulation at 20 seeds stay green (no marker exists, so nothing is hidden).

## Checks

Full host suite, the single-device simulation at 20 seeds, detekt, ktfmtCheck, `:androidApp:assembleDebug`,
`:shared:compileKotlinIosArm64`.
