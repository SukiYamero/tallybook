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
