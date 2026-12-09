# Stage 3 / Task 22 — Whole-copy choice UI

Blocks: stage-3 exit. Blocked by: task5, task17, task18.

## Goal

A person whose backup is paused for an unreadable base or another owner's file sees a clear choice
between the two complete copies, with a preview of each, is told honestly what happens to the copy that is
replaced, and ends with a verified state.

## Context

- Core: `WholeCopyChoice` (task18). Pattern to follow: the D3 sheet
  ([stage-2 task25](../../stage-2/task25/task.md) "As built": `BackupsMissingViewModel`,
  `BackupsMissingSheetHost` inside `DatasetTransitionHost`'s content, once per foreground while the pause
  holds, a second confirmation for the destructive step, Profile entry through a local entry object).
  Profile's backup line for `ChoiceRequired` has no action today (task5 already edited
  `ProfileBackup.kt`).
- **The protected copy is not something the person can open** — **decided by the product owner**: keep
  only the internal copy and say so honestly. It is a gzip file under the app's `no_backup` directory; there
  is no restore, share or export feature for it. There is **no export gate**: the app's CSV export is not
  used here, so no step claims that the person "saved" anything. The confirmation states plainly that the
  previous copy stays inside the app and the person cannot open it. Stage-4 erasure deletes per owner with
  `ProtectedCopyStore.deleteFor(subject)` (task18).
- Copy is proposed for the product owner's review at the stage checkpoint (es base, then en, es-rAR,
  pt-BR per [wording](../../../../wording.md)).

## Behavior

- `feature/sync/{ui,viewmodel}`: `WholeCopyChoiceViewModel` (app-level, outside the session scope, like
  `BackupsMissingViewModel`) watches the open Google session's status; `ChoiceRequired` shows the sheet
  once per foreground (and from Profile); any other status clears it. Steps: `Loading` (preview) →
  `Compare` → `ConfirmDrive` → progress (the transition host's `WholeCopyReplace` copy) →
  closed.
  - `Compare`: title "No pudimos leer una copia en Drive"; body "Una copia en Drive no se puede leer.
    Elige cuál conservar." Two cards, "Este teléfono" and "Drive": captured date (relative), counts
    (movimientos, cuentas, categorías), currencies, "Dispositivo ····ab12" for Drive; Drive's card is
    replaced by "No se puede leer ninguna copia de Drive" when `drive == null` (then only "Conservar este
    teléfono" is offered).
  - Actions: "Conservar este teléfono" is the primary, default action (filled button, first in reading
    order, the one a confirm key or the sheet's default focus triggers; `keepThisPhone`, no confirmation:
    nothing is lost or removed); "Usar la copia de Drive" is secondary (outlined/text button) → `ConfirmDrive`: "Se reemplazarán los
    datos de este teléfono por los de Drive. Tu copia actual se queda guardada dentro de la app, pero no
    podrás abrirla ni recuperarla tú." with "Usar la copia de Drive" (calls `useDriveCopy()`) / "Cancelar"
    (changes nothing); "Ahora no" on `Compare`. (Wording proposed for review; en, es-rAR and pt-BR follow it
    and keep the same two facts: replaced, kept inside the app and not openable by the person.)
  - Failures: `CannotProtect` → "No pudimos guardar la copia interna de este teléfono, así que no
    cambiamos nada."; `DriveUnreadable` / `Failed` → a retryable
    error with the data unchanged.
- Profile: the `ChoiceRequired` line gains `BackupAction.SHOW_CHOICE` ("Elegir copia"), opening the same
  sheet (extend `ProfileBackup.kt`; the singleton-table test walks it).
- Strings: new `composeResources/values{,-en,-es-rAR,-pt-rBR}/choice_strings.xml` (no other string file is
  edited, so the strings of earlier tasks cannot conflict).
- Shell host: `App.kt` renders the sheet host next to the D3 host, outside `key(sessionKey)` (this is the
  only stage-3 task that edits `App.kt`).
- Business logic: Access section — the exceptional choice wording of the two actions (keep is the default), the honest note
  about the internal copy, and that the unreadable files stay in Drive (edits in that bullet only).
- Previews for every step, dark theme, TalkBack labels on the two cards, text scale 200% without clipping;
  destructive confirm uses the app's destructive button style.

Tests: view model with a fake gateway for each step and failure; once-per-foreground and
clearing on status change; "Usar la copia de Drive" goes through `ConfirmDrive` and its text contains
the "stays inside the app / you cannot open it" statement in every locale; Cancel at `ConfirmDrive` calls
nothing; `drive == null` offers only keep; a second tap while Working is ignored; Profile action opens the
sheet; "Conservar este teléfono" is the primary (default-focused, filled) action and "Usar la copia de
Drive" the secondary one (a Compose UI test on the semantics); string parity; the singleton table test.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
Xiaomi + tablet: with the debug Sync tools (task17) upload an unreadable base → both devices pause
(`choice_required`) and show the sheet at the next foreground; on the tablet "Conservar este teléfono" →
it resumes and publishes; on the Xiaomi "Usar la copia de Drive" → the confirmation with the honest note →
its rows are replaced by Drive's readable copy, the internal copy exists
(`adb shell run-as com.kurobello.tallybook ls no_backup/protected-copies`), and both devices show the same
debug hash again. The unreadable file stays in Drive (inspector) until the tools' "Delete poison files".
