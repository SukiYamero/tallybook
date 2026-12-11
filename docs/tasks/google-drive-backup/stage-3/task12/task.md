# Stage 3 / Task 12 — Join: inspection, recovery, the dataset-ID factory and the transition kinds

Blocks: task14, task15, task18. Blocked by: task2, task3, task6.

## Goal

Everything around the join that is not the join itself: what linking an account that has files
offers, an injectable source of dataset IDs (so tests and the simulation can fix the P2 winner), the
recovery rule that lets an abandoned join be cleaned up, and the transition kinds the three new
operations use. Behavior for the user stays "Backups found" until task20.

## Context

- [Business logic — Access](../../../../business-logic.md#access-association-and-backup),
  [stage-2 task22](../../stage-2/task22/task.md) / [task24](../../stage-2/task24/task.md).
  `AssociationInspector` (`hasBackups` → `BackupsFound`), `DatasetAssociation.newDataset` and the
  inspector's placeholder owner both call `DatasetId.random()`; `DatasetRecovery`; `TransitionKind`;
  `joinTarget` (task6).

## Behavior

- **`DatasetIdFactory`**: `fun interface DatasetIdFactory { fun next(): DatasetId }` in
  `core/model/dataset` or `core/data/dataset`, default `DatasetId.random()`, injected into
  `DatasetAssociation` (`newDataset`) and `AssociationInspector` (placeholder owner), and bound in
  `di/DatasetModule.kt` (orchestrator line). Why: the simulation (task23) supplies an ordered sequence, so
  it is byte-identical on replay and can decide which of two racing datasets has the lower ID; the P2
  tests run both directions.
- **Inspect** (`AssociationInspector`): `list()`, then `joinTarget(files, SYNC_FILE_FORMAT_VERSION)`.
  `AssociationInspection` loses `BackupsFound` and gains
  `Join(datasetId: DatasetId, email: String, guestCounts: AssociationCounts?, tooLarge: Boolean)`
  (`guestCounts == null` when the guest holds only predefined data: nothing to prompt about),
  `UpdateRequired` and `Unreadable` (both mean "cannot join now, nothing changes"). `Empty` keeps
  today's `SeedsOnly` / `Offer`. `tooLarge` is the stage-2 dry-run encode of the guest capture
  (`BaseSizeCheck`), so a guest that could not be published is not offered the join.
- Until task20, `AssociationViewModel.associateSheet()` maps `Join`, `UpdateRequired` and `Unreadable` to
  the existing `AssociationSheet.BackupsFound` (no join is offered, nothing changes), so the app behaves
  as in stage 2 and still compiles with the exhaustive `when`.
- **`DatasetRecovery`** (task2 already reports once): rule 4 of `discardIfAbandonedBuild` relaxes from
  "no verified base, nothing staged and no applied file" to "no verified base and nothing staged": a join
  applies files before the record exists, and such a building file holds nothing but a copy of Drive plus
  rows the guest still has. A `ready` file no record names is still kept (and reported once).
- **`TransitionKind`** gains `AssociationJoin`, `Converge` and `WholeCopyReplace` here (tasks 14, 19 and 18
  use them), each with its working and failure messages in `dataset_strings.xml` (es base, en, es-rAR,
  pt-BR): join "Uniendo tu teléfono con tu cuenta…" / "No pudimos unir tus datos. Siguen guardados en
  este teléfono.", and equivalents for the convergence ("Uniendo tus datos de Drive…") and the whole-copy
  replacement ("Cambiando a la copia de Drive…"); the transition host's `when` is exhaustive.
- Association-step numbers are `SyncCheckpoint.AssociationStep(n)`: the move uses 1–6; the join uses 11–17
  (task14), the convergence 21–27 (task19); documented here as constants.

Tests (androidHostTest, file-backed, fake Drive): inspect table (empty / one dataset / two datasets picks
the lowest / newer format / unreadable base / too large / listing error); the factory is used by move,
`createFromSeeds` and the inspector, and a fixed sequence gives the datasets those IDs; recovery deletes a
building file with applied files and still keeps a `ready` orphan and a building file with a verified base
or a staged file; the stage-2 move, seeds and recovery tests pass unchanged; the view model shows
`BackupsFound` for the new variants; transition-host copy exists in all four locales.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
No device-visible change.
