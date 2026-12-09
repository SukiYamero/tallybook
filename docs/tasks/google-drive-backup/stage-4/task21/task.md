# Stage 4 / Task 21 — `OwnerDrive.listing()`: datasets a marker names are absent everywhere

Blocks: task22, task24. Blocked by: task19. Redesign: [erasure-redesign.md](../erasure-redesign.md) section 2.

## Goal

Every consumer of a Drive listing except the erasure and the debug tools sees a listing from which the erase markers and every file of a dataset a marker names have been removed (by dataset id, for every file class), so a marked dataset is never joined, offered, converged
into, compacted or reported as another dataset's files. The hidden part stays available to the callers that act on it (task22, task24). No marker is written yet, so nothing changes for the person.

## Context

- Raw list call sites: `CycleChecks`, `CycleApply`, `CycleMaintenance`, `SyncCompactor`, `CompactionCleanup`, `PrivateDriveApply` (`OwnerDrive.listOrThrow()`, shared with `DatasetJoin.requireTarget` and `DatasetConvergence.lowerDataset`), `AssociationInspector.joinTargetOf`,
  `DriveCopyReader`, `GoogleAccountErasure.refusalBeforeAnything`, `DriveErasure`, `debug/PoisonFiles`, `debug/DriveWipe`, `debug/SyncToolsBackend`. `Listing(files, serverTime)` in `SyncRemote.kt`; `OwnerDrive(owner, tokens, remote, pause)` in `CycleSupport.kt`, built in `SyncModule.kt` (scoped) and `DatasetModule.ownerDrives()`
  (the single source of every `driveFor`: association inspector and `DatasetAssociation`, `DatasetJoin`, `DatasetConvergence`, `GoogleAccountErasure`).
- Task19's variants and the lenient `datasetId` on `Unreadable`/`Unrecognized`. The hazard: `analyze` can answer `ConvergeTo(lowerDataset)`, which would merge erased data into a new lower-ID dataset.

## Behavior

- `core/data/sync/ErasureView.kt` (**policy, not model**): `ErasureView(markers, strays, unreadableMarkers)` with `erasedIds`, `names(id)`, `deviceFor(id)` (the device of the readable marker naming `id` with the highest `erasedAt`, ties by smallest file ID) and `ErasureView.Empty`;
  `fun Listing.hidingErased(): Listing`: `files` loses every marker variant and every file whose `datasetId` (from `Recognized`, or from the lenient id of `Unreadable`/`Unrecognized`) is named by a **readable** marker; those go to `erasure.strays`. A file that names no dataset is never hidden; with no marker the listing is unchanged.
  `Listing` gains `erasure: ErasureView = ErasureView.Empty`; `toString` omits ids and names.
- `SyncRemote.list` keeps its name. `OwnerDrive` gains `telemetry: SyncTelemetry = SyncTelemetry.None` (bound in `SyncModule` and `ownerDrives()`; the orchestrator applies the DI lines), `suspend fun listing(): DriveCall<Listing>` (raw list through `hidingErased`) and `suspend fun listingRaw(): DriveCall<Listing>`. Every call site above except
  `DriveErasure`, `GoogleAccountErasure.refusalBeforeAnything` (raw: task25 reads the markers), the debug tools and the new functions switches to `listing()`, **including `PrivateDriveApply.listOrThrow`** so `DatasetJoin.requireTarget` and `DatasetConvergence.lowerDataset` are covered.
  A source-scan test allows only `OwnerDrive`, `DriveErasure`, `GoogleAccountErasure` and the debug package to reference the raw list.
- **`TargetErased` (review I10)**: `PrivateDriveApply` fails with a typed `TargetErased` when the winner's files are all hidden during a convergence or join build (no readable file of its id remains after hiding). It is a permanent failure of that run: no record switch, the local loser (or the guest) untouched, counted as a permanent reason by the existing convergence block.
- **Unreadable markers**: whenever a `listing()` result contains unreadable markers, `OwnerDrive` reports `ERASE_MARKER_UNREADABLE` (reason code `MARKER_INVALID`, `count.markers`), at most once per process per owner (the reporter's dedupe). Nothing is paused or hidden because of it.
- `joinTarget` receives the hidden listing, so a listing of only markers and strays is `JoinTarget.Empty`; `AssociationInspector`, `DatasetJoin.requireTarget` (`TargetChanged` when the target became marked) and `DriveCopyReader` need no further logic.
- Debug tools (`PoisonFiles`, `SyncToolsBackend`): "Plant erase marker", **valid** (names a dataset ID typed or picked from the listing) and **corrupt** (`idCount` of `99`), tagged `tallybookDebugPoison` so "remove planted files" deletes them; `DriveWipe` uses the raw listing and deletes markers too (the one place that does).
  `PoisonFilesTest` and `DriveWipeTest` get real marker behavior in their fakes (they keep the task19 stub elsewhere).

## Tests (failing first)

- `hidingErased`: no marker → identical; a marker hides exactly its ids' files of every class (base, change, protection base, superseded base, an **unreadable base with a valid datasetId**, an **unrecognized newer-format file with a datasetId**) and itself; other ids, files naming no dataset and access-checks stay; two markers; a corrupt marker hides nothing and is counted; strays returned.
- **Join and association**: marker for X plus X's files → `JoinTarget.Empty`, the inspector offers the seeds-only or new-dataset path, never `Join(X)`; marker for X plus a new dataset Y → the target is Y, **both** orders (Y lower and higher than X); a target that becomes marked between the inspection and `requireTarget` gives `TargetChanged`.
- **Choice-required**: a leftover unreadable base of X with a marker for X does not raise `ChoiceRequired` on the new dataset Y's cycle.
- **Convergence**: `DatasetConvergence.lowerDataset` never sees a marked lower dataset; a marker that appears between the revalidation and the build makes `PrivateDriveApply` fail with `TargetErased` and leaves the loser and the record unchanged.
- A corrupt marker: the event is raised once for two listings, carries only the reason code and a count (privacy fixture), and nothing is paused or hidden.
- The source scan; the debug plant (both variants) and "remove planted files"; `DriveWipe` deletes markers.
- The existing stage-2 and stage-3 tests and the single-device simulation at 20 seeds stay green (no marker exists, so nothing is hidden).

## Checks

Full host suite, the single-device simulation at 20 seeds, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
