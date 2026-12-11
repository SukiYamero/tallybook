# Stage 2 / Task 25 — Backups disappeared: the D3 choice

Blocks: task27. Blocked by: task18, task21, task24.

## Goal

When this device's backups are no longer in Drive, it never uploads again on its own: the user chooses
to back up again, wait, or erase the data from this phone.

## Context

- Decision D3 and its wording:
  [Business logic — Access, association and backup](../../../../business-logic.md#access-association-and-backup).
  The pause `backups_missing` comes from `SyncCycle` step 4 (task16), after two consecutive
  confirmations.

## Behavior

- `feature/sync/{ui,viewmodel}`: a sheet rendered by the shell host, shown once per foreground while
  the pause holds (and from Profile, task27). Title "Tus respaldos ya no están en Drive", body "Tus
  datos siguen en este teléfono." (es base; the others per [wording](../../../../wording.md), in a new
  `composeResources/values{,-en,-es-rAR,-pt-rBR}/sync_strings.xml`), actions:
  - "Volver a respaldar" → `SyncCoordinator.backUpAgain()`: under the coordinator's mutex, one
    `SyncStateStore` write clears `last_known_bases`, `verified_base_file_id`, the missing streak and
    the pause (the applied set is kept: it records what this database holds), then a `Full` cycle;
    the listing now gives `NeedsFirstBase`, whose manifest names only files this database applied, and
    the cycle uploads a fresh base.
  - "No por ahora" → nothing changes; the pause stays; Back up now and foreground re-evaluate (if the
    backups reappear, the pause clears).
  - "Borrar de este teléfono" → second confirmation "Esto borra tus datos de este teléfono y no se
    puede deshacer" → `DatasetTransitions.runTransition`: `controller.close()`,
    `deleteDatabase(Google dataset)` (sidecars first), clear the retained record (one DataStore
    edit); the link stays, so selection opens the guest with the association offer. Cancel at the
    second step changes nothing.
- No cross-device erasure record is written.
- Tests: each action's resulting state; "Volver a respaldar" uploads exactly one base and no change
  file before it, and its manifest never names a file this database did not apply; erase deletes
  only the Google dataset's files and leaves the guest database intact; a crash between deleting the
  file and clearing the record leaves a record whose file is missing, which task24 reports as an error
  (never a silent new dataset).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
Xiaomi: delete Tallybook's hidden data from Drive settings → after two cycles the sheet appears;
"Volver a respaldar" restores a verified backup.

## As built

- `feature/sync/{viewmodel,ui}`. `BackupsMissingViewModel` (Koin `viewModel`, resolved in `App` next to
  `AssociationViewModel`) watches `BackupsMissingGateway.status`, the open Google session's
  `SyncCoordinator.status`. `BackupsMissing` means the pause holds; `BackingUp`, `Offline`,
  `ConsentRequired` and `Failed` change nothing (a foreground cycle clears the pause and lists again,
  so the status passes through them); every other status, or no Google session, clears it. The sheet
  opens once per foreground (`AppForeground`) while the pause holds; "No por ahora" holds until the
  next foreground. `BackupsMissingSheetHost` is rendered inside `DatasetTransitionHost`'s content,
  outside `key(sessionKey)`, and hides while a transition is `Working`.
- Steps: `Choice` (sheet) and `ConfirmErase` (a `TallybookConfirmationDialog` over the sheet with the
  destructive confirm button; Cancel returns to `Choice` and changes nothing).
  "Volver a respaldar" closes the sheet and calls `SyncCoordinator.backUpAgain()` of the open session;
  "Borrar" confirmed calls `GoogleDataErasure.erase()`.
- `GoogleDataErasure.erase()` runs `TransitionKind.EraseGoogleData` through `runTransition`: closes
  the session when the retained dataset is the open one, deletes the file (`deleteDatabase`, sidecars
  first), clears the record (`RetainedDatasetRepository.clear()`, one DataStore edit) and opens the
  guest; the selection that follows is `OpenGuest(offerAssociation = true)`. The link stays. It is a
  user action with no timeout, so it tolerates a close that completes only at the next foreground, and
  nothing starts it from a background path. Re-running it after a failure is safe.
- Crash window: the file goes before the record, so a kill in between leaves a record whose file is
  missing, which selection reports as `GuestWithError(RetainedDatasetFileMissing)` and never replaces
  with an empty dataset (the reverse order would leave an unrecorded `ready` file that task24's
  recovery keeps and reports on every start). Retry cannot clear that state; the guest data is intact.
- Profile (task27): read `LocalBackupsMissingEntry.current` (provided by `App`, no-op default); show
  the row while `isAvailable.collectAsStateWithLifecycle()` is true and call `onOpen()` on tap.
- Copy: `sync_strings.xml` (es base, en, es-rAR, pt-BR) holds the sheet, the second question and the
  erase transition's working and failure messages.
