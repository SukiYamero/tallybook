# Stage 3 / Task 22 — Whole-copy choice UI

Blocks: stage-3 exit. Blocked by: task5, task17, task18.

## Goal

A person whose backup is paused for an unreadable base or another owner's file sees a clear choice
between the two complete copies, with a preview of each, can take this phone's copy out of the app before
it is replaced, and ends with a verified state.

## Context

- Core: `WholeCopyChoice` (task18). Pattern to follow: the D3 sheet
  ([stage-2 task25](../../stage-2/task25/task.md) "As built": `BackupsMissingViewModel`,
  `BackupsMissingSheetHost` inside `DatasetTransitionHost`'s content, once per foreground while the pause
  holds, a second confirmation for the destructive step, Profile entry through a local entry object).
  Profile's backup line for `ChoiceRequired` has no action today (task5 already edited
  `ProfileBackup.kt`).
- **The protected copy is not something the person can open.** It is a gzip file under the app's
  `no_backup` directory; there is no restore or share feature for it, and `adb` is not the person's tool.
  Saying "your copy is saved" would be false comfort. Default of this task (a **decision for the product
  owner**, recorded in [tasks.md](../tasks.md#decisions-recorded-here)): "Use Drive's copy" is available
  only after the person has opened the app's existing CSV export of this phone's data
  (`MovimientoExportSharer`, which reads every live movimiento, transfer, cuenta, categoría and tag of the
  open dataset), and the copy says so. The alternative — keep only the local file and say honestly that it
  stays inside the app and cannot be recovered by the person — is one string change and dropping the gate.
  The export sheet reports "presented", not "saved", so the gate means "the person was offered the
  export", and the text must not claim more.
- Copy is proposed for the product owner's review at the stage checkpoint (es base, then en, es-rAR,
  pt-BR per [wording](../../../../wording.md)).

## Behavior

- `feature/sync/{ui,viewmodel}`: `WholeCopyChoiceViewModel` (app-level, outside the session scope, like
  `BackupsMissingViewModel`) watches the open Google session's status; `ChoiceRequired` shows the sheet
  once per foreground (and from Profile); any other status clears it. Steps: `Loading` (preview) →
  `Compare` → `ExportFirst` → `ConfirmDrive` → progress (the transition host's `WholeCopyReplace` copy) →
  closed.
  - `Compare`: title "Tus datos no coinciden con los de Drive"; body "Una copia en Drive no se puede leer.
    Elige cuál conservar." Two cards, "Este teléfono" and "Drive": captured date (relative), counts
    (movimientos, cuentas, categorías), currencies, "Dispositivo ····ab12" for Drive; Drive's card is
    replaced by "No se puede leer ninguna copia de Drive" when `drive == null` (then only "Conservar este
    teléfono" is offered).
  - Actions: "Conservar este teléfono" is the primary, default action (filled button, first in reading
    order, the one a confirm key or the sheet's default focus triggers; `keepThisPhone`, no confirmation:
    nothing is lost or removed); "Usar la copia de Drive" is secondary (outlined/text button) → `ExportFirst`: "Esto reemplaza los datos de este teléfono por los de Drive.
    Antes, guarda una copia: exporta tus datos y elige dónde guardarla." with "Exportar mis datos"
    (calls the existing export, which presents the share sheet) and, once the sheet was presented, "Seguir"
    → `ConfirmDrive`: "Se reemplazarán los datos de este teléfono. Además de tu exportación, la app
    conserva una copia interna que no podrás abrir tú." with "Usar la copia de Drive" (calls
    `useDriveCopy(exportAcknowledged = true)`) / "Cancelar" (changes nothing); "Ahora no" on `Compare`.
  - Failures: `CannotProtect` → "No pudimos guardar la copia interna de este teléfono, así que no
    cambiamos nada."; `ExportRequired` cannot occur from the UI; `DriveUnreadable` / `Failed` → a retryable
    error with the data unchanged.
- Profile: the `ChoiceRequired` line gains `BackupAction.SHOW_CHOICE` ("Elegir copia"), opening the same
  sheet (extend `ProfileBackup.kt`; the singleton-table test walks it).
- Strings: new `composeResources/values{,-en,-es-rAR,-pt-rBR}/choice_strings.xml` (no other string file is
  edited, so the strings of earlier tasks cannot conflict).
- Shell host: `App.kt` renders the sheet host next to the D3 host, outside `key(sessionKey)` (this is the
  only stage-3 task that edits `App.kt`).
- Business logic: Access section — the exceptional choice wording of the two actions, the export step, and
  that the unreadable files stay in Drive (edits in that bullet only).
- Previews for every step, dark theme, TalkBack labels on the two cards, text scale 200% without clipping;
  destructive confirm uses the app's destructive button style.

Tests: view model with a fake gateway and a fake sharer for each step and failure; once-per-foreground and
clearing on status change; "Usar la copia de Drive" cannot reach `ConfirmDrive` before the sharer reported
the sheet presented, and a failed export keeps the person on `ExportFirst`; Cancel at `ConfirmDrive` calls
nothing; `drive == null` offers only keep; a second tap while Working is ignored; Profile action opens the
sheet; "Conservar este teléfono" is the primary (default-focused, filled) action and "Usar la copia de
Drive" the secondary one (a Compose UI test on the semantics); string parity; the singleton table test.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
Xiaomi + tablet: with the debug Sync tools (task17) upload an unreadable base → both devices pause
(`choice_required`) and show the sheet at the next foreground; on the tablet "Conservar este teléfono" →
it resumes and publishes; on the Xiaomi "Usar la copia de Drive" → export sheet → "Seguir" → confirmation →
its rows are replaced by Drive's readable copy, the internal copy exists
(`adb shell run-as com.kurobello.tallybook ls no_backup/protected-copies`), and both devices show the same
debug hash again. The unreadable file stays in Drive (inspector) until the tools' "Delete poison files".
